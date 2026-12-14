package com.filetransfer.app.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.filetransfer.app.R
import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.core.transfer.TransferProgressCallback
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.usecase.device.GetDeviceIdentityUseCase
import com.filetransfer.app.domain.usecase.transfer.CheckReceiverStorageUseCase
import com.filetransfer.app.domain.usecase.transfer.RequestConnectionUseCase
import com.filetransfer.app.domain.usecase.transfer.ScanQrTokenUseCase
import com.filetransfer.app.presentation.ui.mapper.UiErrorMapper
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
    private val customScope: CoroutineScope? = null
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
                    hasJoinedTransferSession = false
                    canRetryLast = false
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
        _uiState.update {
            it.copy(
                isScanning = true,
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
        tempDir: File? = null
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

        val connUseCase = requestConnectionUseCase
        val engine = lanEngine
        if (connUseCase == null || (engine == null && relayEngine == null)) {
            // Trường hợp chạy UI mockup hoặc chưa khởi tạo động cơ mạng
            _uiState.update { it.copy(connectionState = ReceiverConnectionState.APPROVED) }
            return
        }

        val trackedCallback = object : TransferProgressCallback {
            override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {
                if (bytesTransferred > 0L) {
                    hasJoinedTransferSession = true
                }
                callback?.onProgress(bytesTransferred, totalBytes, speedBytesPerSec)
            }

            override fun onStateChanged(newState: TransferEngineState) {
                if (newState == TransferEngineState.TRANSFERRING ||
                    newState == TransferEngineState.PAUSED ||
                    newState == TransferEngineState.VERIFYING ||
                    newState == TransferEngineState.COMPLETED
                ) {
                    hasJoinedTransferSession = true
                }
                callback?.onStateChanged(newState)
            }

            override fun onItemProgress(itemIndex: Int, totalItems: Int, itemName: String) {
                hasJoinedTransferSession = true
                callback?.onItemProgress(itemIndex, totalItems, itemName)
            }

            override fun onCompleted(transferId: String, finalSha256: String) {
                hasJoinedTransferSession = true
                callback?.onCompleted(transferId, finalSha256)
            }

            override fun onError(errorCode: String, message: String) {
                callback?.onError(errorCode, message)
            }

            override fun onChannelChanged(channel: com.filetransfer.app.domain.model.TransferChannel) {
                callback?.onChannelChanged(channel)
            }
        }

        scope.launch {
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
                onManifestRiskCheck = onManifestRiskCheck
            )

            downloadResult.onSuccess { downloadedFile ->
                hasJoinedTransferSession = true
                canRetryLast = false
                _uiState.update { it.copy(connectionState = ReceiverConnectionState.APPROVED) }
                onConnected?.invoke(downloadedFile)
            }.onFailure { error ->
                val domainErr = DomainError.fromThrowable(error)
                val nonRetryable = domainErr.code in nonRetryableCodes ||
                    error is kotlinx.coroutines.CancellationException ||
                    error is SecurityException
                canRetryLast = !nonRetryable && (!payload.isExpired || hasJoinedTransferSession)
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
        params.callback?.onStateChanged(TransferEngineState.CONNECTING)
        requestConnection(
            targetDir = params.targetDir,
            callback = params.callback,
            onManifestRiskCheck = params.onManifestRiskCheck,
            onConnected = params.onConnected,
            tempDir = params.tempDir
        )
        return true
    }

    /**
     * Hủy bỏ quá trình nhận tệp và quay lại trạng thái ban đầu.
     */
    fun cancelDownload() {
        canRetryLast = false
        hasJoinedTransferSession = false
        lastConnectionParams = null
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
}
