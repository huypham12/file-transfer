package com.filetransfer.app.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.filetransfer.app.R
import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.platform.network.INetworkMonitor
import com.filetransfer.app.core.platform.service.ITransferForegroundServiceLauncher
import com.filetransfer.app.core.platform.service.ITransferServiceController
import com.filetransfer.app.core.platform.service.TransferServiceController
import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.core.transfer.TransferProgressCallback
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.usecase.device.GetDeviceIdentityUseCase
import com.filetransfer.app.domain.usecase.transfer.CheckReceiverStorageUseCase
import com.filetransfer.app.domain.usecase.transfer.RequestConnectionUseCase
import com.filetransfer.app.domain.usecase.transfer.ScanQrTokenUseCase
import com.filetransfer.app.presentation.ui.mapper.UiErrorMapper
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ViewModel quản lý quét mã QR, đối chiếu bộ nhớ và kết nối tải tệp phía Người nhận (FR-RCV-01..03).
 * Tuân thủ SDD Mục 4.2.3 (ReceiverViewModel).
 */
class ReceiverViewModel(
    private val scanQrTokenUseCase: ScanQrTokenUseCase,
    private val checkReceiverStorageUseCase: CheckReceiverStorageUseCase,
    private val requestConnectionUseCase: RequestConnectionUseCase? = null,
    private val getDeviceIdentityUseCase: GetDeviceIdentityUseCase? = null,
    private val lanEngine: LanTransferEngine? = null,
    private val relayEngine: RelayClientEngine? = null,
    private val customScope: CoroutineScope? = null,
    private val networkMonitor: INetworkMonitor? = null,
    private val networkRecoveryDebounceMs: Long = AppConstants.Timeout.NETWORK_RECOVERY_DEBOUNCE_MS,
    private val serviceLauncher: ITransferForegroundServiceLauncher? = null,
    private val serviceController: ITransferServiceController? = TransferServiceController
) : ViewModel() {

    private val scope: CoroutineScope get() = customScope ?: viewModelScope

    private val _uiState = MutableStateFlow(ReceiverUiState())
    val uiState: StateFlow<ReceiverUiState> = _uiState.asStateFlow()

    private data class ConnectionRequestParams(
        val targetDir: File,
        val callback: TransferProgressCallback?,
        val onManifestRiskCheck: (suspend (List<String>) -> Boolean)?,
        val onConnected: ((File) -> Unit)?,
        val tempDir: File?
    )

    private var lastConnectionParams: ConnectionRequestParams? = null
    @Volatile
    private var canRetryLast: Boolean = false
    @Volatile
    private var hasJoinedTransferSession: Boolean = false
    @Volatile
    private var lastObservedEngineState: TransferEngineState = TransferEngineState.IDLE
    @Volatile
    private var wasNetworkLostDuringSession: Boolean = false
    @Volatile
    private var userStoppedWaiting: Boolean = false
    @Volatile
    private var lastAttemptChannel: TransferChannel = TransferChannel.DIRECT_LAN
    private var networkMonitorJob: Job? = null
    private var autoRetryJob: Job? = null
    private var activeConnectionJob: Job? = null
    @Volatile
    private var lastOfflineTapAtMs: Long = 0L

    private val nonRetryableCodes = setOf(
        ErrorCode.ERR_INVALID_CREDENTIAL,
        ErrorCode.ERR_DEVICE_REJECTED,
        ErrorCode.ERR_SESSION_EXPIRED,
        ErrorCode.ERR_SESSION_FULL,
        ErrorCode.ERR_SESSION_REVOKED,
        ErrorCode.ERR_PROTOCOL_VERSION_MISMATCH,
        ErrorCode.ERR_INSUFFICIENT_STORAGE,
        ErrorCode.ERR_CHECKSUM_MISMATCH,
        ErrorCode.ERR_CRYPTO_TAMPERED,
        ErrorCode.ERR_MANIFEST_MISMATCH
    )

    init {
        networkMonitor?.let { monitor ->
            networkMonitorJob = scope.launch {
                var previousConnected = monitor.getCurrentNetworkState().isConnected
                var previousType = monitor.getCurrentNetworkState().type
                monitor.networkState.collect { net ->
                    val inRetryableLifecycle = canRetryLastConnection() ||
                        lastObservedEngineState in setOf(
                            TransferEngineState.CONNECTING,
                            TransferEngineState.HANDSHAKING,
                            TransferEngineState.RECONNECTING,
                            TransferEngineState.TRANSFERRING,
                            TransferEngineState.FAILED
                        )
                    if (!net.isConnected) {
                        if (inRetryableLifecycle && !userStoppedWaiting) {
                            wasNetworkLostDuringSession = true
                        }
                        autoRetryJob?.cancel()
                        if (activeConnectionJob?.isActive == true) {
                            relayEngine?.interruptActiveAttemptForNetworkLoss()
                            lanEngine?.abortReceiverAttemptKeepingTemp()
                        }
                    } else {
                        val switchedActiveNetwork = previousConnected &&
                            net.type != previousType &&
                            lastObservedEngineState == TransferEngineState.FAILED &&
                            canRetryLastConnection()
                        if (!userStoppedWaiting &&
                            activeConnectionJob?.isActive != true &&
                            (wasNetworkLostDuringSession || (!previousConnected && net.isConnected) || switchedActiveNetwork) &&
                            lastObservedEngineState == TransferEngineState.FAILED &&
                            canRetryLastConnection()
                        ) {
                            wasNetworkLostDuringSession = false
                            scheduleAutoRetryAfterNetworkRecovery()
                        }
                    }
                    previousConnected = net.isConnected
                    previousType = net.type
                }
            }
        }
    }

    private fun scheduleAutoRetryAfterNetworkRecovery() {
        if (userStoppedWaiting || activeConnectionJob?.isActive == true) return
        autoRetryJob?.cancel()
        autoRetryJob = scope.launch {
            if (networkRecoveryDebounceMs > 0L) {
                delay(networkRecoveryDebounceMs)
            }
            val currentNet = networkMonitor?.getCurrentNetworkState()
            if (!userStoppedWaiting &&
                (currentNet == null || currentNet.isConnected) &&
                activeConnectionJob?.isActive != true &&
                lastObservedEngineState == TransferEngineState.FAILED &&
                canRetryLastConnection()
            ) {
                retryLastConnection()
            }
        }
    }

    private suspend fun awaitNetworkReadyForSession(
        payload: SessionQrPayload,
        callback: TransferProgressCallback?,
        preferValidated: Boolean
    ): Boolean {
        val monitor = networkMonitor ?: return true
        val deadlineMs = if (hasJoinedTransferSession) {
            System.currentTimeMillis() + AppConstants.Timeout.SESSION_INACTIVITY_TIMEOUT_MS
        } else {
            payload.expiresAt
        }

        while (currentCoroutineContext().isActive && !userStoppedWaiting) {
            val now = System.currentTimeMillis()
            if (now >= deadlineMs) {
                val expiredCode = if (!hasJoinedTransferSession && payload.isExpired) {
                    ErrorCode.ERR_SESSION_EXPIRED
                } else {
                    ErrorCode.ERR_SERVER_TIMEOUT
                }
                val expiredMsg = if (expiredCode == ErrorCode.ERR_SESSION_EXPIRED) {
                    "Mã chia sẻ đã hết thời hạn hiệu lực. Nhờ người gửi tạo mã mới."
                } else {
                    "Hết thời gian chờ kết nối mạng (15 phút). Bật mạng rồi bấm «Tiếp tục nhận»."
                }
                callback?.onStateChanged(TransferEngineState.FAILED)
                callback?.onError(expiredCode, expiredMsg)
                throw if (expiredCode == ErrorCode.ERR_SESSION_EXPIRED) {
                    DomainError.SessionExpired
                } else {
                    DomainError.ServerTimeout
                }
            }

            val state = monitor.getCurrentNetworkState()
            if (state.isConnected) {
                if (!preferValidated || state.isValidated) {
                    if (networkRecoveryDebounceMs > 0L) {
                        delay(minOf(networkRecoveryDebounceMs, 400L))
                    }
                    if (monitor.getCurrentNetworkState().isConnected && !userStoppedWaiting) {
                        return true
                    }
                } else {
                    val graceMs = if (networkRecoveryDebounceMs <= 100L) {
                        networkRecoveryDebounceMs
                    } else {
                        AppConstants.Timeout.NETWORK_VALIDATED_GRACE_MS
                    }
                    if (graceMs > 0L) {
                        withTimeoutOrNull(graceMs) {
                            monitor.networkState.first { !it.isConnected || it.isValidated }
                        }
                    }
                    if (monitor.getCurrentNetworkState().isConnected && !userStoppedWaiting) {
                        return true
                    }
                }
            }

            callback?.onStateChanged(TransferEngineState.RECONNECTING)
            callback?.onError(
                ErrorCode.ERR_RELAY_UNAVAILABLE,
                "Đang mất kết nối mạng — Sẽ tự động nối lại khi có Wi-Fi/4G."
            )

            val remainingMs = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(1L)
            withTimeoutOrNull(remainingMs) {
                monitor.networkState.first { it.isConnected }
            }
        }
        return false
    }

    /**
     * Xử lý chuỗi văn bản mã QR quét được từ CameraX Scanner.
     */
    fun onQrCodeScanned(
        qrRawText: String,
        targetDir: File? = null,
        onValidQr: ((SessionQrPayload) -> Unit)? = null
    ): Job {
        if (!_uiState.value.isScanning) return Job().apply { complete() }

        return scope.launch {
            try {
                val result = scanQrTokenUseCase.execute(qrRawText)
                result.onSuccess { payload ->
                    activeConnectionJob?.cancel()
                    hasJoinedTransferSession = false
                    canRetryLast = false
                    wasNetworkLostDuringSession = false
                    userStoppedWaiting = false
                    lastAttemptChannel = payload.channel
                    lastOfflineTapAtMs = 0L
                    lastObservedEngineState = TransferEngineState.IDLE
                    autoRetryJob?.cancel()
                    // Kiểm tra dung lượng đĩa trống thực tế (StatFs)
                    val storageResult = checkReceiverStorageUseCase.execute(
                        requiredBytes = payload.totalBytes,
                        targetDir = targetDir,
                        sessionId = payload.sessionId
                    )

                    _uiState.update {
                        it.copy(
                            isScanning = false,
                            qrPayload = payload,
                            availableBytes = storageResult.availableBytes,
                            isStorageSufficient = storageResult.isSufficient,
                            shortfallBytes = storageResult.shortfallBytes,
                            pendingSessionId = payload.sessionId,
                            errorMessage = null,
                            errorResId = null
                        )
                    }

                    onValidQr?.invoke(payload)
                }.onFailure { error ->
                    val domainErr = DomainError.fromThrowable(error)
                    _uiState.update {
                        it.copy(
                            errorResId = UiErrorMapper.mapToStringRes(domainErr),
                            errorMessage = error.message ?: domainErr.message
                        )
                    }
                }
            } catch (e: Throwable) {
                val domainErr = DomainError.fromThrowable(e)
                _uiState.update {
                    it.copy(
                        errorResId = UiErrorMapper.mapToStringRes(domainErr),
                        errorMessage = e.message ?: domainErr.message
                    )
                }
            }
        }
    }

    /**
     * Xác thực nhanh chuỗi mã chia sẻ (phục vụ xem trước Live Preview trên UI nhập mã).
     */
    fun validateShareCode(codeText: String): Result<SessionQrPayload> {
        return try {
            val payload = SessionQrPayload.parse(codeText)
            if (payload.isExpired) {
                Result.failure(DomainError.SessionExpired)
            } else {
                Result.success(payload)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Xử lý khi người dùng nhập hoặc dán mã chia sẻ thủ công.
     */
    fun onManualCodeEntered(
        codeText: String,
        targetDir: File? = null,
        onValidCode: ((SessionQrPayload) -> Unit)? = null
    ): Job {
        _uiState.update { it.copy(isScanning = true, errorMessage = null, errorResId = null) }
        return onQrCodeScanned(
            qrRawText = codeText,
            targetDir = targetDir,
            onValidQr = onValidCode
        )
    }

    /**
     * Bật lại chế độ quét Camera khi người dùng muốn quét lại.
     */
    fun resetScanner() {
        autoRetryJob?.cancel()
        activeConnectionJob?.cancel()
        canRetryLast = false
        hasJoinedTransferSession = false
        wasNetworkLostDuringSession = false
        userStoppedWaiting = false
        lastAttemptChannel = TransferChannel.DIRECT_LAN
        lastOfflineTapAtMs = 0L
        lastObservedEngineState = TransferEngineState.IDLE
        lastConnectionParams = null
        serviceController?.notifyStateChanged(TransferEngineState.CANCELLED)
        runCatching { serviceLauncher?.stopService() }
        _uiState.update {
            it.copy(
                isScanning = true,
                qrPayload = null,
                availableBytes = 0L,
                isStorageSufficient = true,
                shortfallBytes = 0L,
                pendingSessionId = null,
                errorMessage = null,
                errorResId = null,
                connectionState = ReceiverConnectionState.IDLE
            )
        }
    }

    /**
     * Gửi yêu cầu kết nối tới Người gửi để bắt đầu tải tệp.
     */
    fun requestConnection(
        targetDir: File,
        callback: TransferProgressCallback? = null,
        onManifestRiskCheck: (suspend (List<String>) -> Boolean)? = null,
        onConnected: ((File) -> Unit)? = null,
        tempDir: File? = null,
        isManualRetry: Boolean = false,
        isLanReconnect: Boolean = false
    ) {
        val payload = _uiState.value.qrPayload ?: return
        if (!_uiState.value.isStorageSufficient) {
            _uiState.update {
                it.copy(
                    errorResId = R.string.msg_storage_insufficient,
                    errorMessage = "Không đủ dung lượng để nhận tệp. Giải phóng thêm bộ nhớ rồi thử lại."
                )
            }
            return
        }

        lastConnectionParams = ConnectionRequestParams(
            targetDir = targetDir,
            callback = callback,
            onManifestRiskCheck = onManifestRiskCheck,
            onConnected = onConnected,
            tempDir = tempDir
        )
        canRetryLast = false
        autoRetryJob?.cancel()
        activeConnectionJob?.cancel()
        wasNetworkLostDuringSession = false
        userStoppedWaiting = false
        if (!isManualRetry && !isLanReconnect) {
            lastAttemptChannel = payload.channel
        }
        lastOfflineTapAtMs = 0L
        lastObservedEngineState = if (isManualRetry) TransferEngineState.RECONNECTING else TransferEngineState.CONNECTING

        val connUseCase = requestConnectionUseCase
        val engine = lanEngine
        if (connUseCase == null || (engine == null && relayEngine == null)) {
            // Trường hợp chạy UI mockup hoặc chưa khởi tạo động cơ mạng
            _uiState.update { it.copy(connectionState = ReceiverConnectionState.APPROVED) }
            return
        }

        val docName = payload.fileName.takeIf { it.isNotBlank() }
            ?: if (payload.itemCount > 1) "Bộ tệp (${payload.itemCount} mục)" else "Tài liệu nhận"
        val initialIsLan = !lastAttemptChannel.isRelay
        serviceController?.startSession(
            sessionId = payload.sessionId,
            documentName = docName,
            totalBytes = payload.totalBytes,
            isLan = initialIsLan
        )
        runCatching {
            serviceLauncher?.startService(
                sessionId = payload.sessionId,
                documentName = docName,
                totalBytes = payload.totalBytes,
                isLan = initialIsLan
            )
        }

        val trackedCallback = object : TransferProgressCallback {
            override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {
                if (bytesTransferred > 0L) {
                    hasJoinedTransferSession = true
                }
                serviceController?.notifyProgress(bytesTransferred, totalBytes, speedBytesPerSec)
                callback?.onProgress(bytesTransferred, totalBytes, speedBytesPerSec)
            }

            override fun onStateChanged(newState: TransferEngineState) {
                lastObservedEngineState = newState
                if (newState == TransferEngineState.TRANSFERRING ||
                    newState == TransferEngineState.PAUSED ||
                    newState == TransferEngineState.VERIFYING ||
                    newState == TransferEngineState.COMPLETED
                ) {
                    hasJoinedTransferSession = true
                }
                when (newState) {
                    TransferEngineState.COMPLETED -> {
                        wasNetworkLostDuringSession = false
                        autoRetryJob?.cancel()
                    }
                    TransferEngineState.CANCELLED -> {
                        wasNetworkLostDuringSession = false
                        autoRetryJob?.cancel()
                        serviceController?.notifyStateChanged(TransferEngineState.CANCELLED)
                        runCatching { serviceLauncher?.stopService() }
                    }
                    TransferEngineState.FAILED -> {
                        // Xử lý thông báo lỗi/hủy cuối cùng tại onFailure để tránh dừng service khi còn retry
                    }
                    else -> {
                        serviceController?.notifyStateChanged(newState)
                    }
                }
                callback?.onStateChanged(newState)
            }

            override fun onPauseOriginChanged(isPausedBySender: Boolean) {
                callback?.onPauseOriginChanged(isPausedBySender)
            }

            override fun onItemProgress(itemIndex: Int, totalItems: Int, itemName: String) {
                hasJoinedTransferSession = true
                callback?.onItemProgress(itemIndex, totalItems, itemName)
            }

            override fun onCompleted(transferId: String, finalSha256: String) {
                hasJoinedTransferSession = true
                serviceController?.notifyCompleted(transferId, finalSha256)
                callback?.onCompleted(transferId, finalSha256)
            }

            override fun onError(errorCode: String, message: String) {
                callback?.onError(errorCode, message)
            }

            override fun onChannelChanged(channel: com.filetransfer.app.domain.model.TransferChannel) {
                lastAttemptChannel = channel
                serviceController?.updateChannel(!channel.isRelay)
                callback?.onChannelChanged(channel)
            }
        }

        activeConnectionJob = scope.launch {
            _uiState.update { it.copy(connectionState = ReceiverConnectionState.CONNECTING, errorMessage = null, errorResId = null) }
            val profile = getDeviceIdentityUseCase?.execute() ?: DeviceProfile(
                manufacturer = "Android",
                model = "Device",
                fingerprint = "fp_${System.currentTimeMillis()}"
            )

            val downloadResult = connUseCase.execute(
                payload = payload,
                myProfile = profile,
                targetDirectory = targetDir,
                lanEngine = engine ?: LanTransferEngine(),
                relayEngineOverride = relayEngine,
                callback = trackedCallback,
                tempDirectory = tempDir,
                onManifestRiskCheck = onManifestRiskCheck,
                isManualRetry = isManualRetry,
                isLanReconnect = isLanReconnect || (!lastAttemptChannel.isRelay && hasJoinedTransferSession),
                isNetworkOnline = networkMonitor?.let { m -> { m.isOnline() } },
                awaitNetworkReady = if (networkMonitor != null) {
                    { preferValidated -> awaitNetworkReadyForSession(payload, trackedCallback, preferValidated) }
                } else {
                    null
                },
                isAborted = { userStoppedWaiting }
            )

            if (!isActive || userStoppedWaiting) return@launch

            downloadResult.onSuccess { downloadedFile ->
                hasJoinedTransferSession = true
                canRetryLast = false
                wasNetworkLostDuringSession = false
                userStoppedWaiting = false
                lastOfflineTapAtMs = 0L
                lastObservedEngineState = TransferEngineState.COMPLETED
                _uiState.update { it.copy(connectionState = ReceiverConnectionState.APPROVED) }
                onConnected?.invoke(downloadedFile)
            }.onFailure { error ->
                if (userStoppedWaiting) return@launch
                val domainErr = DomainError.fromThrowable(error)
                val nonRetryable = domainErr.code in nonRetryableCodes ||
                    error is CancellationException ||
                    error is SecurityException
                canRetryLast = !nonRetryable && (!payload.isExpired || hasJoinedTransferSession)
                if (canRetryLast && networkMonitor?.getCurrentNetworkState()?.isConnected == false) {
                    wasNetworkLostDuringSession = true
                }
                lastObservedEngineState = if (error is CancellationException) {
                    serviceController?.notifyStateChanged(TransferEngineState.CANCELLED)
                    runCatching { serviceLauncher?.stopService() }
                    TransferEngineState.CANCELLED
                } else {
                    if (!canRetryLast) {
                        serviceController?.notifyError(
                            errorCode = domainErr.code,
                            message = domainErr.message ?: domainErr.technicalMessage
                        )
                    } else if (!wasNetworkLostDuringSession) {
                        serviceController?.notifyStateChanged(TransferEngineState.IDLE)
                        runCatching { serviceLauncher?.stopService() }
                    } else {
                        serviceController?.notifyStateChanged(TransferEngineState.RECONNECTING)
                    }
                    TransferEngineState.FAILED
                }
                _uiState.update {
                    it.copy(
                        connectionState = ReceiverConnectionState.FAILED,
                        errorResId = UiErrorMapper.mapToStringRes(domainErr),
                        errorMessage = if (domainErr is DomainError.GeneralException) domainErr.details else null
                    )
                }
            }
        }
    }

    fun canRetryLastConnection(): Boolean {
        val payload = _uiState.value.qrPayload ?: return false
        return canRetryLast && lastConnectionParams != null && (!payload.isExpired || hasJoinedTransferSession)
    }

    fun retryLastConnection(): Boolean {
        val params = lastConnectionParams ?: return false
        val payload = _uiState.value.qrPayload ?: return false
        if (payload.isExpired && !hasJoinedTransferSession) {
            canRetryLast = false
            params.callback?.onError(
                ErrorCode.ERR_SESSION_EXPIRED,
                "Mã nhận tệp đã hết hạn hiệu lực. Nhờ người gửi tạo mã mới."
            )
            return false
        }
        if (!canRetryLastConnection()) return false
        if (activeConnectionJob?.isActive == true) return true
        userStoppedWaiting = false
        wasNetworkLostDuringSession = false
        lastOfflineTapAtMs = 0L
        val nextState = if (networkMonitor != null && !networkMonitor.isOnline()) {
            TransferEngineState.RECONNECTING
        } else {
            TransferEngineState.CONNECTING
        }
        params.callback?.onStateChanged(nextState)
        requestConnection(
            targetDir = params.targetDir,
            callback = params.callback,
            onManifestRiskCheck = params.onManifestRiskCheck,
            onConnected = params.onConnected,
            tempDir = params.tempDir,
            isManualRetry = true,
            isLanReconnect = !lastAttemptChannel.isRelay
        )
        return true
    }

    /**
     * Dừng chờ kết nối lại nhưng vẫn giữ toàn bộ tệp tạm đã nhận để tiếp tục sau.
     */
    fun stopWaitingReconnect() {
        userStoppedWaiting = true
        wasNetworkLostDuringSession = false
        autoRetryJob?.cancel()
        activeConnectionJob?.cancel()
        activeConnectionJob = null
        lanEngine?.abortReceiverAttemptKeepingTemp()
        relayEngine?.abortAttemptKeepingTemp()
        val payload = _uiState.value.qrPayload
        canRetryLast = lastConnectionParams != null && payload != null && (!payload.isExpired || hasJoinedTransferSession)
        lastObservedEngineState = TransferEngineState.FAILED
        serviceController?.notifyStateChanged(TransferEngineState.IDLE)
        runCatching { serviceLauncher?.stopService() }
        _uiState.update {
            it.copy(
                connectionState = ReceiverConnectionState.FAILED,
                errorMessage = null,
                errorResId = null
            )
        }
    }

    /**
     * Hủy bỏ quá trình nhận tệp và quay lại trạng thái ban đầu.
     */
    fun cancelDownload() {
        userStoppedWaiting = false
        autoRetryJob?.cancel()
        activeConnectionJob?.cancel()
        canRetryLast = false
        hasJoinedTransferSession = false
        wasNetworkLostDuringSession = false
        lastAttemptChannel = TransferChannel.DIRECT_LAN
        lastOfflineTapAtMs = 0L
        lastObservedEngineState = TransferEngineState.IDLE
        lastConnectionParams = null
        serviceController?.notifyStateChanged(TransferEngineState.CANCELLED)
        runCatching { serviceLauncher?.stopService() }
        _uiState.update {
            it.copy(
                isScanning = true,
                qrPayload = null,
                connectionState = ReceiverConnectionState.IDLE,
                errorMessage = null,
                errorResId = null
            )
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null, errorResId = null) }
    }

    override fun onCleared() {
        super.onCleared()
        autoRetryJob?.cancel()
        activeConnectionJob?.cancel()
        networkMonitorJob?.cancel()
        runCatching { serviceLauncher?.stopService() }
    }
}
