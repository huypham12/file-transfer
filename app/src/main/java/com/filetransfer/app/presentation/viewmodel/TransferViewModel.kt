package com.filetransfer.app.presentation.viewmodel

import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.filetransfer.app.core.transfer.TransferCoordinator
import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.domain.model.SessionCmd
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferProgress
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.usecase.platform.OpenFileSecurelyUseCase
import com.filetransfer.app.domain.usecase.transfer.ControlSessionUseCase
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.filetransfer.app.core.storage.saf.ExportOverwriteMode
import com.filetransfer.app.core.storage.saf.PublicStorageExporter
import com.filetransfer.app.core.platform.network.INetworkMonitor
import com.filetransfer.app.core.storage.saf.SafeFileDeleter
import com.filetransfer.app.core.transfer.TransferProgressCallback
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.domain.model.ErrorCode

/**
 * ViewModel điều khiển phiên truyền tải tệp P2P (LAN / Relay).
 * Tích hợp động cơ điều tiết (Throttling) ở chu kỳ tối thiểu 100ms (10 FPS)
 * theo chuẩn NFR-PERF-03 để bảo vệ luồng đồ họa Compose khỏi quá tải Recomposition.
 * Tích hợp xác thực sinh trắc học vân tay Class 3 mở tệp an toàn (SRS FR-MOB-02).
 */
class TransferViewModel(
    private val controlSessionUseCase: ControlSessionUseCase,
    private val transferCoordinator: TransferCoordinator? = null,
    private val openFileSecurelyUseCase: OpenFileSecurelyUseCase? = null,
    private val biometricAuthManager: com.filetransfer.app.core.security.biometric.IBiometricAuthManager? = null,
    private val fileProviderGateway: com.filetransfer.app.core.storage.saf.FileProviderGateway? = null,
    private val customScope: CoroutineScope? = null,
    private val networkMonitor: INetworkMonitor? = null
) : ViewModel() {

    private val scope: CoroutineScope get() = customScope ?: viewModelScope

    private val _uiState = MutableStateFlow(TransferUiState())
    val uiState: StateFlow<TransferUiState> = _uiState.asStateFlow()

    private var progressJob: Job? = null
    private var networkMonitorJob: Job? = null
    private var pendingManifestRiskDeferred: kotlinx.coroutines.CompletableDeferred<Boolean>? = null
    private var lastEmitTime = 0L
    internal var nowProvider: () -> Long = { System.currentTimeMillis() }
    private var timingSessionId: String = ""
    private var hasStartedByteTransfer: Boolean = false
    private var activeTransferDurationMs: Long = 0L
    private var activeSegmentStartMs: Long = 0L

    init {
        networkMonitor?.let { monitor ->
            networkMonitorJob = scope.launch {
                monitor.networkState.collect { net ->
                    _uiState.update { it.copy(isLocalNetworkOffline = !net.isConnected) }
                }
            }
        }
    }

    companion object {
        const val THROTTLE_INTERVAL_MS = 100L
        private val NON_RETRYABLE_ERROR_CODES = setOf(
            ErrorCode.ERR_INVALID_CREDENTIAL,
            ErrorCode.ERR_DEVICE_REJECTED,
            ErrorCode.ERR_SESSION_EXPIRED,
            ErrorCode.ERR_SESSION_FULL,
            ErrorCode.ERR_SESSION_REVOKED,
            ErrorCode.ERR_PROTOCOL_VERSION_MISMATCH,
            ErrorCode.ERR_INSUFFICIENT_STORAGE,
            ErrorCode.ERR_CHECKSUM_MISMATCH,
            ErrorCode.ERR_CRYPTO_TAMPERED,
            ErrorCode.ERR_MANIFEST_MISMATCH,
            ErrorCode.ERR_BIOMETRIC_FAILED
        )
    }

    /**
     * Tự động kết nối và nạp trạng thái phiên truyền tải từ TransferCoordinator.
     */
    fun attachSession(sessionId: String, fileName: String = "", peerDeviceModel: String = "") {
        val activeSession = transferCoordinator?.getActiveSession(sessionId)
        if (activeSession != null) {
            _uiState.update {
                it.copy(
                    sessionId = sessionId,
                    fileName = if (fileName.isNotBlank()) fileName else it.fileName,
                    peerDeviceModel = if (peerDeviceModel.isNotBlank()) peerDeviceModel else it.peerDeviceModel,
                    transferredBytes = activeSession.confirmedOffset,
                    totalBytes = activeSession.totalBytes,
                    progressPercent = if (activeSession.totalBytes > 0)
                        (activeSession.confirmedOffset.toFloat() / activeSession.totalBytes.toFloat())
                    else 0f,
                    channel = activeSession.channel,
                    state = TransferEngineState.TRANSFERRING
                )
            }
        } else {
            _uiState.update {
                it.copy(
                    sessionId = sessionId,
                    fileName = if (fileName.isNotBlank()) fileName else it.fileName,
                    peerDeviceModel = if (peerDeviceModel.isNotBlank()) peerDeviceModel else it.peerDeviceModel
                )
            }
        }
    }

    fun setPeerDeviceModel(model: String) {
        _uiState.update { it.copy(peerDeviceModel = model) }
    }

    fun setCompletedFilePath(path: String) {
        _uiState.update { it.copy(completedFilePath = path) }
    }

    fun syncVaultAndDiskState(
        context: android.content.Context,
        vaultSessionFiles: List<com.filetransfer.app.domain.model.VaultFileSummary>
    ) {
        val state = _uiState.value
        if (state.state != TransferEngineState.COMPLETED) return
        val vaultReadyCount = vaultSessionFiles.count { it.state == com.filetransfer.app.domain.model.VaultFileState.READY }
        val vaultBySource = vaultSessionFiles.associateBy { it.sourcePath }

        if (state.isDirectoryOrBatch) {
            val updatedList = state.receivedFileList.map { item ->
                val f = File(item.absolutePath)
                val inVault = vaultBySource[item.absolutePath]?.state == com.filetransfer.app.domain.model.VaultFileState.READY ||
                    vaultSessionFiles.any {
                        it.state == com.filetransfer.app.domain.model.VaultFileState.READY &&
                            File(it.relativePath).name == item.name &&
                            !f.exists()
                    }
                when {
                    inVault -> item.copy(storageState = FileStorageState.VAULTED)
                    !f.exists() && item.storageState == FileStorageState.SAVED_TO_PUBLIC ->
                        item.copy(storageState = FileStorageState.SANDBOX_CLEANED)
                    else -> item
                }
            }
            if (updatedList != state.receivedFileList) {
                _uiState.update { it.copy(receivedFileList = updatedList) }
            }
        } else {
            val filePath = state.completedFilePath
            val targetFile = if (!filePath.isNullOrBlank()) {
                File(filePath)
            } else {
                File(
                    context.filesDir,
                    "${com.filetransfer.app.core.constant.AppConstants.StorageDirectory.TRANSFERS}/${com.filetransfer.app.core.constant.AppConstants.StorageDirectory.COMPLETED}/${state.fileName}"
                )
            }
            if (!targetFile.exists() && vaultReadyCount > 0 && state.singleFileStorageState != FileStorageState.VAULTED) {
                _uiState.update { it.copy(singleFileStorageState = FileStorageState.VAULTED) }
            }
        }
    }

    /**
     * Khởi tạo trạng thái phiên nhận tệp từ thông tin mã QR trước khi bắt đầu tải.
     */
    fun initTransferSession(
        sessionId: String,
        fileName: String,
        totalBytes: Long,
        peerDeviceModel: String,
        channel: TransferChannel
    ) {
        pendingManifestRiskDeferred?.complete(false)
        pendingManifestRiskDeferred = null
        resetTransferStopwatch(sessionId)
        lastEmitTime = 0L
        _uiState.update {
            it.copy(
                sessionId = sessionId,
                fileName = fileName,
                peerDeviceModel = peerDeviceModel,
                totalBytes = totalBytes,
                transferredBytes = 0L,
                progressPercent = 0f,
                speedBytesPerSec = 0L,
                averageSpeedBytesPerSec = 0L,
                activeDurationSeconds = 0.0,
                durationText = "",
                channel = channel,
                state = TransferEngineState.CONNECTING,
                isPausedBySender = false,
                pendingRiskyManifestFiles = emptyList(),
                isWaitingManifestRiskConfirm = false,
                errorMessage = null,
                errorCode = null,
                canRetryConnection = false,
                completedFilePath = null,
                isDirectoryOrBatch = false,
                receivedFileList = emptyList(),
                singleFileStorageState = FileStorageState.SANDBOX_ONLY,
                duplicateFileToConfirm = null,
                showSingleDuplicateDialog = false,
                showBatchDuplicateDialog = false,
                pendingBatchDuplicates = emptyList(),
                showCleanupSuggestionDialog = false,
                cleanableBytes = 0L,
                exportFeedbackMessage = null,
                currentItemIndex = 0,
                totalItems = 0,
                currentItemName = null
            )
        }
    }

    /**
     * Tạm dừng luồng nhận (LAN / Relay) trước 0x03 REQUEST_STREAM để hiển thị cảnh báo
     * danh sách tệp có phần mở rộng rủi ro cao vừa giải mã từ SESSION_MANIFEST (ADR-11 [11A]).
     */
    suspend fun awaitManifestRiskConfirmation(riskyFileNames: List<String>): Boolean {
        pendingManifestRiskDeferred?.complete(false)
        val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
        pendingManifestRiskDeferred = deferred
        _uiState.update {
            it.copy(
                pendingRiskyManifestFiles = riskyFileNames,
                isWaitingManifestRiskConfirm = true
            )
        }
        return try {
            deferred.await()
        } finally {
            if (pendingManifestRiskDeferred === deferred) {
                pendingManifestRiskDeferred = null
                _uiState.update {
                    it.copy(
                        pendingRiskyManifestFiles = emptyList(),
                        isWaitingManifestRiskConfirm = false
                    )
                }
            }
        }
    }

    /**
     * Người nhận chọn tiếp tục tải (true) hoặc hủy phiên do tệp rủi ro cao (false).
     */
    fun confirmManifestRiskProceed(proceed: Boolean) {
        _uiState.update {
            it.copy(
                pendingRiskyManifestFiles = emptyList(),
                isWaitingManifestRiskConfirm = false
            )
        }
        pendingManifestRiskDeferred?.complete(proceed)
        pendingManifestRiskDeferred = null
    }

    /**
     * Tạo TransferProgressCallback liên kết trực tiếp với động cơ truyền tải mạng LAN/Relay
     * để cập nhật thanh tiến trình theo thời gian thực (điều tiết 100ms NFR-PERF-03).
     */
    fun createTransferCallback(
        sessionId: String,
        fileName: String = ""
    ): TransferProgressCallback {
        if (timingSessionId != sessionId) {
            resetTransferStopwatch(sessionId)
        }
        lastEmitTime = 0L

        return object : TransferProgressCallback {
            override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {
                val now = nowProvider()
                if (!hasStartedByteTransfer && bytesTransferred > 0L) {
                    hasStartedByteTransfer = true
                    activeSegmentStartMs = now
                } else if (hasStartedByteTransfer && activeSegmentStartMs == 0L) {
                    activeSegmentStartMs = now
                }

                if ((now - lastEmitTime) >= THROTTLE_INTERVAL_MS || (totalBytes > 0L && bytesTransferred >= totalBytes)) {
                    lastEmitTime = now
                    val elapsedSec = currentActiveTransferMs(now) / 1000.0
                    val speed = if (speedBytesPerSec > 0L) {
                        speedBytesPerSec
                    } else if (elapsedSec > 0 && bytesTransferred > 0) {
                        (bytesTransferred / elapsedSec).toLong()
                    } else {
                        0L
                    }

                    val safeTotal = if (totalBytes > 0L) totalBytes else _uiState.value.totalBytes
                    val remainingBytes = (safeTotal - bytesTransferred).coerceAtLeast(0L)
                    val eta = if (speed > 0L) remainingBytes / speed else 0L
                    val progressPercent = if (safeTotal > 0L) {
                        (bytesTransferred.toFloat() / safeTotal.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }

                    _uiState.update { current ->
                        val keepPaused = current.state == TransferEngineState.PAUSED &&
                            (safeTotal <= 0L || bytesTransferred < safeTotal)
                        current.copy(
                            sessionId = sessionId,
                            fileName = fileName.ifBlank { current.fileName },
                            transferredBytes = bytesTransferred,
                            totalBytes = safeTotal,
                            progressPercent = progressPercent,
                            speedBytesPerSec = if (keepPaused) 0L else speed,
                            state = if (keepPaused) TransferEngineState.PAUSED else TransferEngineState.TRANSFERRING,
                            etaSeconds = eta,
                            canRetryConnection = false
                        )
                    }
                }
            }

            override fun onItemProgress(itemIndex: Int, totalItems: Int, itemName: String) {
                _uiState.update { current ->
                    current.copy(
                        currentItemIndex = itemIndex,
                        totalItems = totalItems,
                        currentItemName = itemName
                    )
                }
            }

            override fun onStateChanged(newState: TransferEngineState) {
                val now = nowProvider()
                if (newState == TransferEngineState.TRANSFERRING) {
                    if (hasStartedByteTransfer && activeSegmentStartMs == 0L) {
                        activeSegmentStartMs = now
                    }
                } else {
                    pauseTransferStopwatch(now)
                }
                val clearSpeed = newState == TransferEngineState.PAUSED ||
                    newState == TransferEngineState.RECONNECTING ||
                    newState == TransferEngineState.VERIFYING ||
                    newState == TransferEngineState.FAILED ||
                    newState == TransferEngineState.CANCELLED ||
                    newState == TransferEngineState.WAITING_APPROVAL
                _uiState.update { current ->
                    val preserveReconnectBanner = newState == TransferEngineState.RECONNECTING &&
                        current.state == TransferEngineState.RECONNECTING
                    current.copy(
                        sessionId = sessionId,
                        fileName = fileName.ifBlank { current.fileName },
                        state = newState,
                        speedBytesPerSec = if (clearSpeed) 0L else current.speedBytesPerSec,
                        isPausedBySender = if (newState == TransferEngineState.PAUSED) current.isPausedBySender else false,
                        errorMessage = if (newState != TransferEngineState.FAILED && !preserveReconnectBanner) null else current.errorMessage,
                        errorCode = if (newState != TransferEngineState.FAILED && !preserveReconnectBanner) null else current.errorCode,
                        canRetryConnection = if (newState != TransferEngineState.FAILED) false else current.canRetryConnection
                    )
                }
            }

            override fun onCompleted(transferId: String, finalSha256: String) {
                pauseTransferStopwatch(nowProvider())
                val safeTotal = _uiState.value.totalBytes
                val (activeSec, avgSpeed, durationFormatted) = calculateCompletionMetrics(safeTotal)
                _uiState.update { current ->
                    current.copy(
                        sessionId = sessionId,
                        fileName = fileName.ifBlank { current.fileName },
                        transferredBytes = current.totalBytes,
                        progressPercent = 1f,
                        speedBytesPerSec = 0L,
                        state = TransferEngineState.COMPLETED,
                        pendingRiskyManifestFiles = emptyList(),
                        isWaitingManifestRiskConfirm = false,
                        durationText = durationFormatted,
                        activeDurationSeconds = activeSec,
                        averageSpeedBytesPerSec = avgSpeed,
                        canRetryConnection = false,
                        currentItemIndex = 0,
                        totalItems = 0,
                        currentItemName = null
                    )
                }
            }

            override fun onPauseOriginChanged(isPausedBySender: Boolean) {
                _uiState.update { it.copy(isPausedBySender = isPausedBySender) }
            }

            override fun onError(errorCode: String, message: String) {
                pauseTransferStopwatch(nowProvider())
                val isCancelSignal = message.contains("CMD_CANCEL", ignoreCase = true) ||
                    message.contains("yêu cầu CANCEL", ignoreCase = true) ||
                    message.contains("CANCELED", ignoreCase = true)
                val retryable = errorCode !in NON_RETRYABLE_ERROR_CODES && !isCancelSignal
                _uiState.update { current ->
                    val isExhaustedRetryMessage = message.contains("lần thử lại", ignoreCase = true) &&
                        !message.contains("Thử lại sau", ignoreCase = true)
                    val retrying = current.state == TransferEngineState.RECONNECTING &&
                        errorCode == ErrorCode.ERR_RELAY_UNAVAILABLE &&
                        !isExhaustedRetryMessage
                    val friendlyMessage = when (errorCode) {
                        ErrorCode.ERR_DEVICE_REJECTED ->
                            "Người gửi đã từ chối yêu cầu nhận tệp."
                        ErrorCode.ERR_SESSION_REVOKED ->
                            "Người gửi đã thu hồi quyền truy cập phiên chia sẻ này."
                        ErrorCode.ERR_SESSION_EXPIRED ->
                            "Mã nhận tệp đã hết hạn. Nhờ người gửi tạo mã mới."
                        ErrorCode.ERR_SESSION_FULL ->
                            "Đã đạt giới hạn thiết bị nhận của phiên chia sẻ."
                        ErrorCode.ERR_RELAY_UNAVAILABLE -> if (retrying && message.isNotBlank()) {
                            message
                        } else {
                            "Chưa kết nối được tới máy gửi. Bật mạng trên hai máy rồi bấm «Tiếp tục nhận»."
                        }
                        ErrorCode.ERR_RELAY_CHANNEL_BUSY ->
                            "Đang có thiết bị khác nhận qua Relay. Chờ thiết bị đó hoàn tất hoặc kết nối cùng Wi-Fi."
                        ErrorCode.ERR_SERVER_TIMEOUT ->
                            "Không nhận được dữ liệu từ máy gửi (quá thời gian chờ). Kiểm tra kết nối mạng và bấm «Tiếp tục nhận»."
                        else -> when {
                            isCancelSignal -> "Người gửi đã chủ động dừng phiên truyền này."
                            message.contains("Read timed out", ignoreCase = true) ->
                                "Không nhận được dữ liệu từ máy gửi (quá thời gian chờ). Kiểm tra kết nối mạng và bấm «Tiếp tục nhận»."
                            errorCode == ErrorCode.ERR_SYSTEM_EXCEPTION && message.contains("Wi-Fi", ignoreCase = true) ->
                                "Kết nối Wi-Fi nội bộ bị ngắt trước khi hoàn tất. Kiểm tra hai thiết bị dùng chung Wi-Fi và máy gửi vẫn mở chia sẻ, rồi bấm «Tiếp tục nhận»."
                            else -> message
                        }
                    }
                    current.copy(
                        sessionId = sessionId,
                        state = if (retrying) TransferEngineState.RECONNECTING else TransferEngineState.FAILED,
                        channel = if (retrying && message.contains("Relay", ignoreCase = true)) {
                            com.filetransfer.app.domain.model.TransferChannel.RELAY_E2EE
                        } else {
                            current.channel
                        },
                        speedBytesPerSec = 0L,
                        pendingRiskyManifestFiles = emptyList(),
                        isWaitingManifestRiskConfirm = false,
                        errorCode = errorCode,
                        errorMessage = friendlyMessage,
                        canRetryConnection = !retrying && retryable
                    )
                }
            }

            override fun onChannelChanged(channel: com.filetransfer.app.domain.model.TransferChannel) {
                _uiState.update { it.copy(channel = channel) }
            }
        }
    }

    fun reportRetryUnavailable(errorCode: String, message: String) {
        pauseTransferStopwatch(nowProvider())
        val retryable = errorCode !in NON_RETRYABLE_ERROR_CODES
        _uiState.update { current ->
            current.copy(
                state = TransferEngineState.FAILED,
                errorCode = errorCode,
                errorMessage = message,
                speedBytesPerSec = 0L,
                canRetryConnection = retryable
            )
        }
    }

    fun onWaitingStopped() {
        pauseTransferStopwatch(nowProvider())
        _uiState.update { current ->
            current.copy(
                state = TransferEngineState.FAILED,
                errorCode = ErrorCode.ERR_RELAY_UNAVAILABLE,
                errorMessage = "Đã dừng chờ. Bật mạng ở máy gửi rồi bấm «Tiếp tục nhận».",
                speedBytesPerSec = 0L,
                canRetryConnection = true
            )
        }
    }

    /**
     * Thông báo phiên tải tệp đã hoàn tất thành công và lưu đường dẫn tệp.
     */
    fun onTransferFinished(file: File) {
        val isDir = file.isDirectory
        val childFiles = if (isDir) {
            val list = mutableListOf<ReceivedFileInfo>()
            fun collectFiles(dir: File) {
                dir.listFiles()?.filterNot { it.name.startsWith(".") }?.forEach { f ->
                    if (f.isDirectory) {
                        collectFiles(f)
                    } else {
                        list.add(
                            ReceivedFileInfo(
                                name = f.name,
                                sizeBytes = f.length(),
                                absolutePath = f.absolutePath,
                                isDirectory = false
                            )
                        )
                    }
                }
            }
            collectFiles(file)
            list.sortedBy { it.name }
        } else {
            emptyList()
        }

        val safeTotal = if (_uiState.value.totalBytes > 0L) _uiState.value.totalBytes else file.length()
        val (activeSec, avgSpeed, durationFormatted) = calculateCompletionMetrics(safeTotal)

        _uiState.update { current ->
            current.copy(
                state = TransferEngineState.COMPLETED,
                fileName = file.name,
                transferredBytes = safeTotal,
                totalBytes = safeTotal,
                progressPercent = 1f,
                completedFilePath = file.absolutePath,
                isDirectoryOrBatch = isDir,
                receivedFileList = childFiles,
                durationText = durationFormatted,
                activeDurationSeconds = activeSec,
                averageSpeedBytesPerSec = avgSpeed
            )
        }
    }

    private fun resetTransferStopwatch(sessionId: String = "") {
        timingSessionId = sessionId
        hasStartedByteTransfer = false
        activeTransferDurationMs = 0L
        activeSegmentStartMs = 0L
    }

    private fun pauseTransferStopwatch(now: Long = nowProvider()) {
        if (activeSegmentStartMs > 0L) {
            activeTransferDurationMs += (now - activeSegmentStartMs).coerceAtLeast(0L)
            activeSegmentStartMs = 0L
        }
    }

    private fun currentActiveTransferMs(now: Long = nowProvider()): Long {
        val ongoing = if (activeSegmentStartMs > 0L) (now - activeSegmentStartMs).coerceAtLeast(0L) else 0L
        return activeTransferDurationMs + ongoing
    }

    private fun calculateCompletionMetrics(currentTotalBytes: Long): Triple<Double, Long, String> {
        pauseTransferStopwatch(nowProvider())
        val totalActiveMs = activeTransferDurationMs.coerceAtLeast(100L)
        val activeSec = totalActiveMs / 1000.0
        val avgSpeed = if (activeSec > 0 && currentTotalBytes > 0) {
            (currentTotalBytes / activeSec).toLong()
        } else {
            0L
        }
        val durationFormatted = if (activeSec < 1.0) {
            String.format(java.util.Locale.US, "%.1f giây", activeSec)
        } else if (activeSec < 60) {
            String.format(java.util.Locale.US, "%.0f giây", activeSec)
        } else {
            val mins = (activeSec / 60).toLong()
            val secs = (activeSec % 60).toLong()
            "$mins phút $secs giây"
        }
        return Triple(activeSec, avgSpeed, durationFormatted)
    }

    fun observeProgress(
        progressFlow: Flow<TransferProgress>,
        fileName: String,
        onCompleted: (() -> Unit)? = null
    ) {
        progressJob?.cancel()
        resetTransferStopwatch("")
        lastEmitTime = 0L

        progressJob = scope.launch {
            progressFlow.collect { progress ->
                val now = nowProvider()
                if (!hasStartedByteTransfer && progress.bytesTransferred > 0L) {
                    hasStartedByteTransfer = true
                    activeSegmentStartMs = now
                }
                val isTerminal = progress.isCompleted || progress.isFailed || progress.state == TransferEngineState.CANCELLED

                if (isTerminal || (now - lastEmitTime) >= THROTTLE_INTERVAL_MS) {
                    lastEmitTime = now
                    val elapsedSec = currentActiveTransferMs(now) / 1000.0
                    val speed = if (elapsedSec > 0 && progress.bytesTransferred > 0) {
                        (progress.bytesTransferred / elapsedSec).toLong()
                    } else {
                        0L
                    }

                    val remainingBytes = (progress.totalBytes - progress.bytesTransferred).coerceAtLeast(0L)
                    val eta = if (speed > 0L) remainingBytes / speed else 0L

                    _uiState.update { current ->
                        current.copy(
                            sessionId = progress.sessionId,
                            fileName = fileName,
                            transferredBytes = progress.bytesTransferred,
                            totalBytes = progress.totalBytes,
                            progressPercent = progress.progressPercent,
                            speedBytesPerSec = if (progress.speedBytesPerSec > 0L) progress.speedBytesPerSec else speed,
                            channel = progress.channel,
                            state = progress.state,
                            errorCode = progress.errorCode,
                            errorMessage = progress.errorMessage,
                            etaSeconds = eta
                        )
                    }

                    if (progress.isCompleted) {
                        onCompleted?.invoke()
                    }
                }
            }
        }
    }

    /**
     * Mở tệp an toàn qua FileProvider sau khi xác thực sinh trắc học vân tay Class 3 thành công.
     */
    fun openFileSecurely(
        activity: FragmentActivity?,
        file: File,
        onResult: (Boolean, String?) -> Unit
    ) {
        val useCase = openFileSecurelyUseCase
        if (useCase == null) {
            onResult(false, "Tính năng xác thực bảo mật chưa được cấu hình")
            return
        }

        val prefs = if (activity != null) {
            com.filetransfer.app.core.platform.preference.AppPreferencesManager.getInstance(activity)
        } else {
            null
        }
        val isBiometricEnforced = prefs?.requireBiometricForOpen?.value ?: false
        val canAuth = biometricAuthManager?.canAuthenticate() ?: true
        val requireBiometric = isBiometricEnforced

        scope.launch {
            try {
                val result = useCase.execute(
                    file = file,
                    requireBiometric = requireBiometric,
                    authenticate = {
                        val bio = biometricAuthManager ?: return@execute false
                        if (activity == null) return@execute false
                        val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
                        bio.authenticate(
                            activity = activity,
                            title = "Xác nhận để mở tệp",
                            subtitle = "Dùng vân tay hoặc mã khóa màn hình để mở ${file.name}.",
                            negativeButtonText = "Hủy",
                            onSuccess = { deferred.complete(true) },
                            onError = { _, errString -> deferred.completeExceptionally(SecurityException(errString)) },
                            onFailed = { deferred.completeExceptionally(SecurityException("Chưa xác nhận được")) }
                        )
                        deferred.await()
                    }
                )
                result.onSuccess { authorizedFile ->
                    if (activity != null) {
                        val gateway = fileProviderGateway ?: com.filetransfer.app.core.storage.saf.FileProviderGateway(activity)
                        val intent = if (authorizedFile.isDirectory) {
                            gateway.createOpenDirectoryIntent(authorizedFile)
                        } else {
                            gateway.createViewIntent(authorizedFile)
                        }
                        activity.startActivity(intent)
                    }
                    onResult(true, null)
                }.onFailure { err ->
                    val userFriendlyMsg = when {
                        err.message?.contains("0x401") == true && !canAuth ->
                            "Thiết bị chưa cài mã khóa màn hình. Hãy cài PIN/vân tay hoặc tắt \"Xác nhận khi mở tệp\" trong Cài đặt."
                        err.message?.contains("0x401") == true ->
                            "Chưa xác nhận được. Thử lại bằng vân tay hoặc mã khóa màn hình."
                        else ->
                            "Chưa mở được tệp. Kiểm tra tệp còn trên máy và đã có ứng dụng phù hợp để mở."
                    }
                    onResult(false, userFriendlyMsg)
                }
            } catch (e: Exception) {
                val userFriendlyMsg = when {
                    e.message?.contains("0x401") == true && !canAuth ->
                        "Thiết bị chưa cài mã khóa màn hình. Hãy cài PIN/vân tay hoặc tắt \"Xác nhận khi mở tệp\" trong Cài đặt."
                    e.message?.contains("0x401") == true ->
                        "Chưa xác nhận được. Thử lại bằng vân tay hoặc mã khóa màn hình."
                    else ->
                        "Chưa mở được tệp. Kiểm tra tệp còn trên máy và đã có ứng dụng phù hợp để mở."
                }
                onResult(false, userFriendlyMsg)
            }
        }
    }

    fun dismissDuplicateDialog() {
        _uiState.update { it.copy(showSingleDuplicateDialog = false, duplicateFileToConfirm = null, showBatchDuplicateDialog = false) }
    }

    fun dismissCleanupDialog() {
        _uiState.update { it.copy(showCleanupSuggestionDialog = false) }
    }

    fun clearFeedbackMessage() {
        _uiState.update { it.copy(exportFeedbackMessage = null) }
    }

    /**
     * Xuất tệp đơn lẻ có kiểm tra chống trùng lặp (Smart Idempotency Check).
     * Nếu tệp đã có và chưa xác nhận forceOverwrite, kích hoạt Dialog hỏi người dùng.
     */
    fun exportSingleFileSmart(
        context: android.content.Context,
        file: File,
        forceOverwrite: Boolean = false
    ) {
        scope.launch(Dispatchers.IO) {
            val exporter = PublicStorageExporter(context)
            if (!forceOverwrite && exporter.checkFileExistsInDownloads(file.name)) {
                withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(
                            duplicateFileToConfirm = ReceivedFileInfo(file.name, file.length(), file.absolutePath),
                            showSingleDuplicateDialog = true
                        )
                    }
                }
                return@launch
            }

            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(showSingleDuplicateDialog = false, singleFileStorageState = FileStorageState.EXPORTING) }
            }

            val mode = if (forceOverwrite) ExportOverwriteMode.OVERWRITE else ExportOverwriteMode.CREATE_NEW_COPY
            val result = exporter.exportSingleFile(file, overwriteMode = mode)
            if (result.isSuccess) {
                transferCoordinator?.markSessionExportedToDownloads(_uiState.value.sessionId)
            }

            withContext(Dispatchers.Main) {
                result.onSuccess { path ->
                    _uiState.update {
                        it.copy(
                            singleFileStorageState = FileStorageState.SAVED_TO_PUBLIC,
                            cleanableBytes = file.length(),
                            showCleanupSuggestionDialog = true,
                            exportFeedbackMessage = "Đã lưu an toàn vào $path"
                        )
                    }
                }.onFailure {
                    _uiState.update {
                        it.copy(
                            singleFileStorageState = FileStorageState.SANDBOX_ONLY,
                            exportFeedbackMessage = "Chưa lưu được tệp. Kiểm tra dung lượng và quyền lưu tệp rồi thử lại."
                        )
                    }
                }
            }
        }
    }

    /**
     * Xuất 1 tệp con trong danh sách nhiều tệp có kiểm tra trùng lặp.
     */
    fun exportChildFileSmart(
        context: android.content.Context,
        item: ReceivedFileInfo,
        forceOverwrite: Boolean = false
    ) {
        scope.launch(Dispatchers.IO) {
            val exporter = PublicStorageExporter(context)
            if (!forceOverwrite && exporter.checkFileExistsInDownloads(item.name)) {
                withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(
                            duplicateFileToConfirm = item,
                            showSingleDuplicateDialog = true
                        )
                    }
                }
                return@launch
            }

            val file = File(item.absolutePath)
            if (!file.exists()) {
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(exportFeedbackMessage = "Tệp nguồn không tồn tại") }
                }
                return@launch
            }

            val mode = if (forceOverwrite) ExportOverwriteMode.OVERWRITE else ExportOverwriteMode.CREATE_NEW_COPY
            val result = exporter.exportSingleFile(file, overwriteMode = mode)
            if (result.isSuccess) {
                transferCoordinator?.markSessionExportedToDownloads(_uiState.value.sessionId)
            }

            withContext(Dispatchers.Main) {
                _uiState.update { state ->
                    val updatedList = state.receivedFileList.map {
                        if (it.absolutePath == item.absolutePath) {
                            it.copy(storageState = if (result.isSuccess) FileStorageState.SAVED_TO_PUBLIC else FileStorageState.SANDBOX_ONLY)
                        } else it
                    }
                    state.copy(
                        receivedFileList = updatedList,
                        showSingleDuplicateDialog = false,
                        duplicateFileToConfirm = null,
                        exportFeedbackMessage = result.fold(
                            onSuccess = { "Đã lưu ${item.name} vào Tải xuống" },
                            onFailure = { "Chưa lưu được ${item.name}. Kiểm tra dung lượng và quyền lưu tệp rồi thử lại." }
                        )
                    )
                }
            }
        }
    }

    /**
     * Xuất tất cả các tệp trong danh sách nhiều tệp (Batch):
     * Tự động phát hiện các tệp đã có trong Downloads.
     */
    fun exportAllBatchSmart(
        context: android.content.Context,
        targetFolder: File,
        forceOverwriteAll: Boolean = false,
        onlyNewFiles: Boolean = false
    ) {
        scope.launch(Dispatchers.IO) {
            val exporter = PublicStorageExporter(context)
            val currentList = _uiState.value.receivedFileList

            val duplicates = currentList.filter { exporter.checkFileExistsInDownloads(it.name) }
            if (duplicates.isNotEmpty() && !forceOverwriteAll && !onlyNewFiles) {
                withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(
                            showBatchDuplicateDialog = true,
                            pendingBatchDuplicates = duplicates
                        )
                    }
                }
                return@launch
            }

            val filesToExport = if (onlyNewFiles) {
                currentList.filterNot { exporter.checkFileExistsInDownloads(it.name) }
            } else {
                currentList
            }

            var successCount = 0
            var totalExportedBytes = 0L

            for (item in filesToExport) {
                val f = File(item.absolutePath)
                if (f.exists()) {
                    val mode = if (forceOverwriteAll) ExportOverwriteMode.OVERWRITE else ExportOverwriteMode.CREATE_NEW_COPY
                    val res = exporter.exportSingleFile(f, overwriteMode = mode)
                    if (res.isSuccess) {
                        successCount++
                        totalExportedBytes += f.length()
                        withContext(Dispatchers.Main) {
                            _uiState.update { state ->
                                val updated = state.receivedFileList.map {
                                    if (it.absolutePath == item.absolutePath) it.copy(storageState = FileStorageState.SAVED_TO_PUBLIC) else it
                                }
                                state.copy(receivedFileList = updated)
                            }
                        }
                    }
                }
            }

            if (successCount > 0) {
                transferCoordinator?.markSessionExportedToDownloads(_uiState.value.sessionId)
            }

            withContext(Dispatchers.Main) {
                val totalToExport = filesToExport.size
                val failedCount = (totalToExport - successCount).coerceAtLeast(0)
                val feedback = when {
                    totalToExport == 0 -> "Không có tệp mới nào cần lưu"
                    failedCount == 0 -> "Đã lưu $successCount tệp vào Tải xuống/filetransfer"
                    successCount == 0 -> "Chưa lưu được $failedCount tệp. Kiểm tra dung lượng và quyền lưu tệp rồi thử lại."
                    else -> "Đã lưu $successCount/$totalToExport tệp. $failedCount tệp chưa lưu được. Thử lưu lại các tệp đó."
                }
                _uiState.update {
                    it.copy(
                        showBatchDuplicateDialog = false,
                        pendingBatchDuplicates = emptyList(),
                        cleanableBytes = totalExportedBytes,
                        showCleanupSuggestionDialog = (successCount > 0),
                        exportFeedbackMessage = feedback
                    )
                }
            }
        }
    }

    /**
     * Dọn dẹp an toàn các tệp Sandbox đã được xuất ra Downloads để giải phóng bộ nhớ.
     */
    fun cleanupExportedSandboxFiles(context: android.content.Context) {
        scope.launch(Dispatchers.IO) {
            val state = _uiState.value
            var cleanedCount = 0

            if (state.isDirectoryOrBatch) {
                val savedItems = state.receivedFileList.filter { it.storageState == FileStorageState.SAVED_TO_PUBLIC }
                var failedCount = 0
                for (item in savedItems) {
                    val f = File(item.absolutePath)
                    if (!f.exists() || SafeFileDeleter.wipeAndSanitizeFile(f)) {
                        cleanedCount++
                    } else {
                        failedCount++
                    }
                }
                withContext(Dispatchers.Main) {
                    _uiState.update { s ->
                        val updated = s.receivedFileList.map { item ->
                            val f = File(item.absolutePath)
                            if (item.storageState == FileStorageState.SAVED_TO_PUBLIC && !f.exists()) {
                                item.copy(storageState = FileStorageState.SANDBOX_CLEANED)
                            } else {
                                item
                            }
                        }
                        val feedback = when {
                            failedCount == 0 && cleanedCount > 0 -> "Đã xóa $cleanedCount bản trong ứng dụng"
                            failedCount > 0 && cleanedCount > 0 -> "Đã xóa $cleanedCount bản. Chưa xóa được $failedCount bản trong ứng dụng. Thử lại."
                            failedCount > 0 -> "Chưa xóa được $failedCount bản trong ứng dụng. Thử lại."
                            else -> "Không có bản nào trong ứng dụng cần xóa"
                        }
                        s.copy(
                            receivedFileList = updated,
                            showCleanupSuggestionDialog = false,
                            cleanableBytes = if (failedCount == 0) 0L else s.cleanableBytes,
                            exportFeedbackMessage = feedback
                        )
                    }
                }
            } else {
                val filePath = state.completedFilePath
                val targetFile = if (!filePath.isNullOrBlank()) File(filePath) else File(context.filesDir, "${com.filetransfer.app.core.constant.AppConstants.StorageDirectory.TRANSFERS}/${com.filetransfer.app.core.constant.AppConstants.StorageDirectory.COMPLETED}/${state.fileName}")
                val deleted = !targetFile.exists() || SafeFileDeleter.wipeAndSanitizeFile(targetFile)
                withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(
                            singleFileStorageState = if (deleted) FileStorageState.SANDBOX_CLEANED else it.singleFileStorageState,
                            showCleanupSuggestionDialog = false,
                            cleanableBytes = if (deleted) 0L else it.cleanableBytes,
                            exportFeedbackMessage = if (deleted) {
                                "Đã xóa bản trong ứng dụng"
                            } else {
                                "Chưa xóa được bản trong ứng dụng. Thử lại."
                            }
                        )
                    }
                }
            }
        }
    }

    /**
     * Xuất tệp từ Sandbox ra thư mục Tải về (Downloads/filetransfer/) của thiết bị.
     */
    fun exportFileToDownloads(
        context: android.content.Context,
        file: File,
        onResult: (Boolean, String?) -> Unit
    ) {
        scope.launch(Dispatchers.IO) {
            try {
                if (!file.exists()) {
                    withContext(Dispatchers.Main) { onResult(false, "Tệp nguồn không tồn tại") }
                    return@launch
                }

                val exporter = com.filetransfer.app.core.storage.saf.PublicStorageExporter(context)
                if (file.isDirectory) {
                    val result = exporter.exportFolder(file)
                    if (result.isSuccess) {
                        transferCoordinator?.markSessionExportedToDownloads(_uiState.value.sessionId)
                    }
                    withContext(Dispatchers.Main) {
                        result.onSuccess { count ->
                            onResult(true, "Đã lưu $count tệp vào Tải xuống/filetransfer/${file.name}")
                        }.onFailure {
                            onResult(false, "Chưa lưu được tệp. Kiểm tra dung lượng và quyền lưu tệp rồi thử lại.")
                        }
                    }
                } else {
                    val result = exporter.exportSingleFile(file)
                    if (result.isSuccess) {
                        transferCoordinator?.markSessionExportedToDownloads(_uiState.value.sessionId)
                    }
                    withContext(Dispatchers.Main) {
                        result.onSuccess { path ->
                            onResult(true, "Đã lưu vào $path")
                        }.onFailure {
                            onResult(false, "Chưa lưu được tệp. Kiểm tra dung lượng và quyền lưu tệp rồi thử lại.")
                        }
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onResult(false, "Chưa lưu được tệp. Kiểm tra dung lượng và quyền lưu tệp rồi thử lại.")
                }
            }
        }
    }

    fun pauseTransfer(sessionId: String): Job {
        pauseTransferStopwatch(nowProvider())
        _uiState.update { it.copy(state = TransferEngineState.PAUSED, speedBytesPerSec = 0L) }
        return scope.launch {
            controlSessionUseCase(sessionId, SessionCmd.PAUSE).collect {}
        }
    }

    fun resumeTransfer(sessionId: String): Job {
        if (_uiState.value.isPausedBySender) {
            return Job().apply { complete() }
        }
        val now = nowProvider()
        if (hasStartedByteTransfer && activeSegmentStartMs == 0L) {
            activeSegmentStartMs = now
        }
        _uiState.update { it.copy(state = TransferEngineState.TRANSFERRING) }
        return scope.launch {
            controlSessionUseCase(sessionId, SessionCmd.RESUME).collect {}
        }
    }

    fun cancelTransfer(sessionId: String): Job {
        pendingManifestRiskDeferred?.complete(false)
        pendingManifestRiskDeferred = null
        pauseTransferStopwatch(nowProvider())
        _uiState.update {
            it.copy(
                state = TransferEngineState.CANCELLED,
                speedBytesPerSec = 0L,
                pendingRiskyManifestFiles = emptyList(),
                isWaitingManifestRiskConfirm = false
            )
        }
        progressJob?.cancel()
        return scope.launch {
            controlSessionUseCase(sessionId, SessionCmd.CANCEL).collect {}
        }
    }

    fun pauseSession(sessionId: String): Job = pauseTransfer(sessionId)
    fun resumeSession(sessionId: String): Job = resumeTransfer(sessionId)
    fun cancelSession(sessionId: String): Job = cancelTransfer(sessionId)

    override fun onCleared() {
        super.onCleared()
        pendingManifestRiskDeferred?.complete(false)
        pendingManifestRiskDeferred = null
        progressJob?.cancel()
        networkMonitorJob?.cancel()
    }
}
