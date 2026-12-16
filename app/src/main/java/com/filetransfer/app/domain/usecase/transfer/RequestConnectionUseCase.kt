package com.filetransfer.app.domain.usecase.transfer

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.platform.network.NetworkConfig
import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.core.transfer.TransferProgressCallback
import com.filetransfer.app.core.transfer.lan.LanConnectUnreachableException
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.repository.IAuditRepository
import com.filetransfer.app.domain.repository.ITransferRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64

data class ReconnectPolicy(
    val maxLanReconnectAttempts: Int = AppConstants.Retry.MAX_LAN_RECONNECT_ATTEMPTS,
    val lanReconnectProbeTimeoutMs: Int = AppConstants.Timeout.LAN_RETRY_REPROBE_TIMEOUT_MS,
    val lanFastReprobeTimeoutMs: Int = 1500,
    val lanReconnectDelayMs: Long = AppConstants.Timeout.LAN_RECONNECT_RETRY_DELAY_MS,
    val maxRelayRetries: Int = AppConstants.Retry.MAX_RELAY_RETRIES,
    val relayHandshakeTimeoutMs: Long = AppConstants.Timeout.RELAY_HANDSHAKE_TIMEOUT_MS,
    val relayBackoffDelaysMs: List<Long> = AppConstants.Retry.BACKOFF_DELAYS_MS
)

/**
 * FR-RCV-03: Gửi yêu cầu kết nối kèm danh tính phần cứng thiết bị.
 * Hỗ trợ chế độ kênh đôi: Ưu tiên LAN trực tiếp, tự động chuyển tiếp dự phòng (Fallback) sang Server Go Relay.
 * Tuân thủ SDD Mục 7.4, 8.1, 8.3, 10.5.
 */
class RequestConnectionUseCase(
    private val transferRepository: ITransferRepository,
    private val checkReceiverStorageUseCase: CheckReceiverStorageUseCase,
    private val auditRepository: IAuditRepository? = null,
    private val relayEngine: RelayClientEngine? = null,
    private val reconnectPolicy: ReconnectPolicy = ReconnectPolicy()
) {
    private fun generateRelayClientId(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /**
     * Thực hiện kết nối tới máy phát từ thông tin mã QR đã quét.
     * Tự động dò kênh và tự động fallback sang Relay nếu kết nối LAN bị nghẽn (NAT/chặn cổng).
     *
     * @param payload Dữ liệu mã QR phiên phát
     * @param myProfile Hồ sơ định danh phần cứng máy nhận
     * @param targetDirectory Thư mục Sandbox tiếp nhận tệp
     * @param lanEngine Động cơ truyền tải mạng LAN
     * @param relayEngineOverride Động cơ Relay ghi đè (tùy chọn)
     * @return Result<File> Tệp tin hoặc thư mục đã nhận thành công
     */
    suspend fun execute(
        payload: SessionQrPayload,
        myProfile: DeviceProfile,
        targetDirectory: File,
        lanEngine: LanTransferEngine,
        relayEngineOverride: RelayClientEngine? = null,
        callback: TransferProgressCallback? = null,
        tempDirectory: File? = null,
        onManifestRiskCheck: (suspend (List<String>) -> Boolean)? = null,
        isManualRetry: Boolean = false,
        isLanReconnect: Boolean = false,
        isNetworkOnline: (() -> Boolean)? = null,
        awaitNetworkReady: (suspend (preferValidated: Boolean) -> Boolean)? = null,
        isAborted: (() -> Boolean)? = null
    ): Result<File> {
        val effectiveRelay = relayEngineOverride ?: relayEngine

        // 1. Kiểm tra dung lượng bộ nhớ đĩa trống (StatFs) trước khi kết nối (FR-RCV-02)
        val hasSpace = checkReceiverStorageUseCase(payload.totalBytes, targetDirectory)
        if (!hasSpace) {
            val err = "${ErrorCode.ERR_INSUFFICIENT_STORAGE}: Thiết bị không đủ bộ nhớ trống để nhận ${payload.totalBytes} bytes (+ ${AppConstants.FlowControl.DISK_SAFETY_MARGIN_BYTES / (1024 * 1024)}MB an toàn)"
            return Result.failure(IOException(err))
        }

        // 2. Khởi tạo hoặc khôi phục phiên nhận cục bộ trong CSDL (bảo toàn confirmedOffset, channel & relayClientId khi reconnect)
        val existingSession = transferRepository.getSessionById(payload.sessionId)
        val session = if (existingSession != null) {
            val resolvedClientId = existingSession.relayClientId.ifBlank {
                generateRelayClientId().also { newId ->
                    transferRepository.updateRelayClientId(payload.sessionId, newId)
                }
            }
            transferRepository.updateSessionStatus(payload.sessionId, SessionStatus.HANDSHAKING)
            existingSession.copy(
                sessionToken = payload.sessionToken,
                relayClientId = resolvedClientId,
                status = SessionStatus.HANDSHAKING
            )
        } else {
            val newClientId = generateRelayClientId()
            val newSession = TransferSession(
                sessionId = payload.sessionId,
                sessionToken = payload.sessionToken,
                direction = TransferDirection.RECEIVER,
                channel = payload.channel,
                peerDeviceModel = payload.senderDeviceModel,
                peerFingerprint = payload.senderCertFingerprint,
                transferType = payload.transferType,
                totalBytes = payload.totalBytes,
                confirmedOffset = 0L,
                tempFilePath = "",
                expectedSha256 = "",
                status = SessionStatus.HANDSHAKING,
                startedAt = System.currentTimeMillis(),
                relayClientId = newClientId
            )
            transferRepository.createSession(newSession.copy(sessionToken = ""))
            newSession
        }

        val targetName = if (payload.senderDeviceModel.isNotBlank()) payload.senderDeviceModel else "thiết bị đối tác"
        auditRepository?.logEvent(
            SecurityAuditLog(
                sessionId = payload.sessionId,
                actorDevice = myProfile.model,
                eventType = AuditEventType.TRANSFER_STARTED,
                severity = AuditSeverity.INFO,
                details = "Đang yêu cầu kết nối với $targetName..."
            )
        )

        // 3. Nếu mã QR hoặc phiên đã chuyển sang Relay (sticky):
        // - Nếu người dùng chủ động bấm "Tiếp tục nhận" từ phiên gốc DIRECT_LAN và có LAN khả dụng,
        //   thử probe nhanh LAN 1 lần (~1.5s) để về lại LAN tốc độ cao; nếu không chạm được thì đi ngay qua Relay.
        val alreadyUsingRelay = session.channel.isRelay
        val hasReachableLanEndpoint = payload.senderPort > 0 &&
            (NetworkConfig.isUsableLanAdvertisedHost(payload.senderIp) || payload.senderIp == "127.0.0.1")
        if (alreadyUsingRelay &&
            !payload.channel.isRelay &&
            isManualRetry &&
            hasReachableLanEndpoint &&
            isNetworkOnline?.invoke() != false &&
            isAborted?.invoke() != true
        ) {
            val probeTimeoutMs = minOf(NetworkConfig.LAN_FAST_PROBE_TIMEOUT_MS, reconnectPolicy.lanFastReprobeTimeoutMs)
            val lanReprobeResult = lanEngine.connectReceiver(
                host = payload.senderIp,
                port = payload.senderPort,
                sessionToken = payload.sessionToken,
                sessionId = payload.sessionId,
                targetDirectory = targetDirectory,
                expectedSenderCertSha256 = payload.senderCertFingerprintBytes(),
                expectedTotalBytes = payload.totalBytes,
                deviceModel = myProfile.model,
                deviceManufacturer = myProfile.manufacturer,
                deviceFingerprint = myProfile.fingerprint,
                timeoutMs = probeTimeoutMs,
                callback = callback,
                onManifestRiskCheck = onManifestRiskCheck,
                tempDirectory = tempDirectory
            )
            if (lanReprobeResult.isSuccess) {
                transferRepository.updateSessionChannel(payload.sessionId, TransferChannel.DIRECT_LAN)
                callback?.onChannelChanged(TransferChannel.DIRECT_LAN)
                return completeLanTransfer(payload, myProfile, targetName, lanReprobeResult)
            }
            if (isAborted?.invoke() == true) {
                return Result.failure(CancellationException("Đã dừng chờ kết nối lại"))
            }
            val reprobeError = lanReprobeResult.exceptionOrNull()
            if (isSecurityOrBusinessRejection(reprobeError)) {
                val isRejected = reprobeError is DomainError.DeviceRejected ||
                    reprobeError?.cause is DomainError.DeviceRejected ||
                    reprobeError?.message?.contains(ErrorCode.ERR_DEVICE_REJECTED) == true ||
                    reprobeError?.message?.contains("0x102") == true
                transferRepository.updateSessionStatus(
                    payload.sessionId,
                    if (isRejected) SessionStatus.CANCELLED else SessionStatus.FAILED,
                    errorCode = reprobeError?.message
                )
                return Result.failure(reprobeError ?: SecurityException("Kết nối bị từ chối"))
            }
        }

        if ((payload.channel.isRelay || alreadyUsingRelay) && effectiveRelay != null) {
            callback?.onChannelChanged(TransferChannel.RELAY_E2EE)
            return receiveViaRelay(
                payload = payload,
                session = session,
                myProfile = myProfile,
                targetDirectory = targetDirectory,
                relayEngine = effectiveRelay,
                callback = callback,
                tempDirectory = tempDirectory,
                onManifestRiskCheck = onManifestRiskCheck,
                isManualRetry = isManualRetry,
                isNetworkOnline = isNetworkOnline,
                awaitNetworkReady = awaitNetworkReady
            )
        }

        // 4. Phiên đang ở DIRECT_LAN: thử 1 lần khi quét mới, hoặc 3 lần ngắn khi nối lại phiên LAN
        callback?.onChannelChanged(TransferChannel.DIRECT_LAN)
        val hasRelayCandidate = payload.relayUrl.isNotBlank() ||
            NetworkConfig.configuredRelayHost.isNotBlank()

        var inReconnectLanMode = isLanReconnect || isManualRetry
        var maxAttempts = if (inReconnectLanMode) reconnectPolicy.maxLanReconnectAttempts.coerceAtLeast(1) else 1
        var lanAttemptIndex = 0
        var lastLanException: Throwable? = null
        var hasEnteredTransfer = session.confirmedOffset > 0L
        val lanTrackedCallback = object : TransferProgressCallback {
            override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {
                if (bytesTransferred > 0L) hasEnteredTransfer = true
                callback?.onProgress(bytesTransferred, totalBytes, speedBytesPerSec)
            }
            override fun onStateChanged(newState: TransferEngineState) {
                if (newState == TransferEngineState.TRANSFERRING || newState == TransferEngineState.PAUSED) {
                    hasEnteredTransfer = true
                }
                callback?.onStateChanged(newState)
            }
            override fun onPauseOriginChanged(isPausedBySender: Boolean) {
                callback?.onPauseOriginChanged(isPausedBySender)
            }
            override fun onItemProgress(itemIndex: Int, totalItems: Int, itemName: String) {
                hasEnteredTransfer = true
                callback?.onItemProgress(itemIndex, totalItems, itemName)
            }
            override fun onCompleted(transferId: String, finalSha256: String) {
                hasEnteredTransfer = true
                callback?.onCompleted(transferId, finalSha256)
            }
            override fun onError(errorCode: String, message: String) {
                callback?.onError(errorCode, message)
            }
            override fun onChannelChanged(channel: TransferChannel) {
                callback?.onChannelChanged(channel)
            }
        }

        while (lanAttemptIndex < maxAttempts) {
            if (isAborted?.invoke() == true) {
                return Result.failure(CancellationException("Đã dừng chờ kết nối lại"))
            }
            if (awaitNetworkReady != null) {
                val ready = try {
                    awaitNetworkReady.invoke(false)
                } catch (e: Exception) {
                    return Result.failure(e)
                }
                if (!ready || isAborted?.invoke() == true) {
                    return Result.failure(CancellationException("Đã dừng chờ kết nối lại"))
                }
            }

            val probeTimeoutMs = if (inReconnectLanMode) {
                minOf(NetworkConfig.LAN_FAST_PROBE_TIMEOUT_MS, reconnectPolicy.lanReconnectProbeTimeoutMs)
            } else {
                NetworkConfig.LAN_FAST_PROBE_TIMEOUT_MS
            }
            if (lanAttemptIndex > 0) {
                callback?.onStateChanged(TransferEngineState.RECONNECTING)
            }

            val transferResult = lanEngine.connectReceiver(
                host = payload.senderIp,
                port = payload.senderPort,
                sessionToken = payload.sessionToken,
                sessionId = payload.sessionId,
                targetDirectory = targetDirectory,
                expectedSenderCertSha256 = payload.senderCertFingerprintBytes(),
                expectedTotalBytes = payload.totalBytes,
                deviceModel = myProfile.model,
                deviceManufacturer = myProfile.manufacturer,
                deviceFingerprint = myProfile.fingerprint,
                timeoutMs = probeTimeoutMs,
                callback = lanTrackedCallback,
                onManifestRiskCheck = onManifestRiskCheck,
                tempDirectory = tempDirectory
            )

            if (transferResult.isSuccess) {
                return completeLanTransfer(payload, myProfile, targetName, transferResult)
            }

            if (isAborted?.invoke() == true) {
                return Result.failure(CancellationException("Đã dừng chờ kết nối lại"))
            }

            val exception = transferResult.exceptionOrNull()
            lastLanException = exception
            if (isSecurityOrBusinessRejection(exception)) {
                break
            }

            val offlineNow = isNetworkOnline?.invoke() == false
            if (offlineNow && awaitNetworkReady != null) {
                // Mạng vừa tắt giữa phiên LAN -> đóng băng lượt thử, chuyển sang chế độ 3 lượt LAN sau khi mạng có lại
                inReconnectLanMode = true
                maxAttempts = reconnectPolicy.maxLanReconnectAttempts.coerceAtLeast(1)
                lanAttemptIndex = 0
                callback?.onStateChanged(TransferEngineState.RECONNECTING)
                callback?.onError(
                    ErrorCode.ERR_RELAY_UNAVAILABLE,
                    "Đang mất kết nối mạng — Sẽ tự động nối lại khi có Wi-Fi/4G."
                )
                continue
            }

            if (!inReconnectLanMode && hasEnteredTransfer) {
                // Đã từng truyền dữ liệu trên LAN (vd: bên gửi tắt Wi-Fi gây SocketTimeoutException) -> thử nối lại LAN ngắn & cho phép fallback Relay
                inReconnectLanMode = true
                maxAttempts = reconnectPolicy.maxLanReconnectAttempts.coerceAtLeast(1)
            }

            lanAttemptIndex++
            if (lanAttemptIndex < maxAttempts) {
                callback?.onStateChanged(TransferEngineState.RECONNECTING)
                if (reconnectPolicy.lanReconnectDelayMs > 0L) {
                    delay(reconnectPolicy.lanReconnectDelayMs)
                }
            }
        }

        // 5. Phase 5 Fix (ADR-09): Chỉ chuyển dự phòng sang Relay khi lỗi thực sự là không thể thiết lập TCP LAN
        // hoặc sau khi rớt mạng giữa phiên LAN và thử lại LAN không thành công
        // (TUYỆT ĐỐI không fallback khi gặp Read timed out lúc chờ Manual Approval hay lỗi bảo mật / từ chối)
        val exception = lastLanException
        val rawError = exception?.message ?: "Lỗi kết nối không xác định"
        val isNetworkUnreachable = isLanUnreachableError(exception) ||
            (inReconnectLanMode && !isSecurityOrBusinessRejection(exception))

        // TỰ ĐỘNG CHUYỂN TIẾP DỰ PHÒNG (FAILOVER SANG RELAY SERVER)
        if (isNetworkUnreachable && effectiveRelay != null && hasRelayCandidate) {
            transferRepository.updateSessionChannel(payload.sessionId, TransferChannel.RELAY_E2EE)
            callback?.onChannelChanged(TransferChannel.RELAY_E2EE)
            callback?.onStateChanged(TransferEngineState.RECONNECTING)
            auditRepository?.logEvent(
                SecurityAuditLog(
                    sessionId = payload.sessionId,
                    actorDevice = myProfile.model,
                    eventType = AuditEventType.TRANSFER_STARTED,
                    severity = AuditSeverity.WARNING,
                    details = "Kết nối trực tiếp LAN không khả dụng. Đang tự động chuyển sang phương thức kết nối dự phòng qua Relay..."
                )
            )
            return receiveViaRelay(
                payload = payload,
                session = session.copy(channel = TransferChannel.RELAY_E2EE),
                myProfile = myProfile,
                targetDirectory = targetDirectory,
                relayEngine = effectiveRelay,
                callback = callback,
                tempDirectory = tempDirectory,
                onManifestRiskCheck = onManifestRiskCheck,
                isManualRetry = isManualRetry,
                isNetworkOnline = isNetworkOnline,
                awaitNetworkReady = awaitNetworkReady
            )
        }

        // Xử lý các lỗi khác không thể fallback (vd: người gửi bấm từ chối 0x102)
        val isRejected = exception is DomainError.DeviceRejected ||
                exception?.cause is DomainError.DeviceRejected ||
                exception?.message?.contains(ErrorCode.ERR_DEVICE_REJECTED) == true ||
                exception?.message?.contains("0x102") == true
        val isSecurityAlert = exception is DomainError.InvalidCredential ||
                exception?.cause is DomainError.InvalidCredential ||
                exception is DomainError.ManifestMismatch ||
                rawError.contains(ErrorCode.ERR_INVALID_CREDENTIAL) ||
                rawError.contains(ErrorCode.ERR_CRYPTO_TAMPERED) ||
                rawError.contains(ErrorCode.ERR_MANIFEST_MISMATCH) ||
                rawError.contains("checksum", ignoreCase = true) ||
                rawError.contains("credential", ignoreCase = true)
        val status = if (isRejected) SessionStatus.CANCELLED else SessionStatus.FAILED
        transferRepository.updateSessionStatus(payload.sessionId, status, errorCode = exception?.message)

        val friendlyDetails = when {
            isRejected -> "Yêu cầu kết nối đã bị người gửi từ chối."
            isNetworkUnreachable && !hasRelayCandidate -> "Không thể kết nối trực tiếp tới thiết bị gửi qua Wi-Fi (${payload.senderIp}:${payload.senderPort}) và phiên này chưa bật máy chủ Relay dự phòng. Hãy kiểm tra hai thiết bị đang dùng chung một mạng Wi-Fi."
            else -> "Không thể kết nối với thiết bị gửi. Vui lòng kiểm tra lại kết nối và thử lại."
        }

        if (isNetworkUnreachable) {
            callback?.onError(ErrorCode.ERR_SYSTEM_EXCEPTION, friendlyDetails)
        }

        val eventType = when {
            isRejected -> AuditEventType.SESSION_REJECTED
            isSecurityAlert -> AuditEventType.SECURITY_ALERT
            else -> AuditEventType.CONNECTION_FAILED
        }

        val severity = when {
            isSecurityAlert -> AuditSeverity.SECURITY_ALERT
            isRejected -> AuditSeverity.WARNING
            else -> AuditSeverity.ERROR
        }

        auditRepository?.logEvent(
            SecurityAuditLog(
                sessionId = payload.sessionId,
                actorDevice = myProfile.model,
                eventType = eventType,
                severity = severity,
                details = friendlyDetails
            )
        )
        return Result.failure(if (exception is DomainError) exception else IOException(friendlyDetails, exception))
    }

    private suspend fun completeLanTransfer(
        payload: SessionQrPayload,
        myProfile: DeviceProfile,
        targetName: String,
        transferResult: Result<File>
    ): Result<File> {
        val downloadedFile = transferResult.getOrNull()
        if (downloadedFile != null) {
            transferRepository.updateSessionFile(payload.sessionId, downloadedFile.absolutePath)
        }
        transferRepository.updateSessionStatus(payload.sessionId, SessionStatus.COMPLETED)
        auditRepository?.logEvent(
            SecurityAuditLog(
                sessionId = payload.sessionId,
                actorDevice = myProfile.model,
                eventType = AuditEventType.TRANSFER_COMPLETED,
                severity = AuditSeverity.INFO,
                details = "Đã nhận tệp thành công từ $targetName."
            )
        )
        return transferResult
    }

    private fun isSecurityOrBusinessRejection(exception: Throwable?): Boolean {
        val rawError = exception?.message ?: return false
        return exception is SecurityException ||
            exception is DomainError ||
            exception is CancellationException ||
            rawError.contains(ErrorCode.ERR_DEVICE_REJECTED) ||
            rawError.contains(ErrorCode.ERR_INVALID_CREDENTIAL) ||
            rawError.contains(ErrorCode.ERR_SESSION_EXPIRED) ||
            rawError.contains(ErrorCode.ERR_SESSION_REVOKED) ||
            rawError.contains(ErrorCode.ERR_SESSION_FULL) ||
            rawError.contains(ErrorCode.ERR_MANIFEST_MISMATCH) ||
            rawError.contains(ErrorCode.ERR_CRYPTO_TAMPERED) ||
            rawError.contains(ErrorCode.ERR_CHECKSUM_MISMATCH) ||
            rawError.contains(ErrorCode.ERR_INSUFFICIENT_STORAGE)
    }

    private fun isLanUnreachableError(exception: Throwable?): Boolean {
        val rawError = exception?.message ?: "Lỗi kết nối không xác định"
        val isRejectionOrTimeout = isSecurityOrBusinessRejection(exception) ||
            rawError.contains("Read timed out", ignoreCase = true)

        return !isRejectionOrTimeout && (
            exception is LanConnectUnreachableException ||
            exception is java.net.ConnectException ||
            exception is java.net.NoRouteToHostException ||
            rawError.contains("ETIMEDOUT", ignoreCase = true) ||
            rawError.contains("ECONNREFUSED", ignoreCase = true) ||
            rawError.contains("Connection refused", ignoreCase = true) ||
            rawError.contains("No route to host", ignoreCase = true) ||
            rawError.contains("CONNECT_ERROR", ignoreCase = true)
        )
    }

    /**
     * Kéo luồng tệp tin an toàn từ Zero-Knowledge Go Relay Server.
     */
    private suspend fun receiveViaRelay(
        payload: SessionQrPayload,
        session: TransferSession,
        myProfile: DeviceProfile,
        targetDirectory: File,
        relayEngine: RelayClientEngine,
        callback: TransferProgressCallback? = null,
        tempDirectory: File? = null,
        onManifestRiskCheck: (suspend (List<String>) -> Boolean)? = null,
        isManualRetry: Boolean = false,
        isNetworkOnline: (() -> Boolean)? = null,
        awaitNetworkReady: (suspend (preferValidated: Boolean) -> Boolean)? = null
    ): Result<File> {
        val rawOrDiscoveredUrl = when {
            payload.relayUrl.isNotBlank() -> payload.relayUrl
            NetworkConfig.configuredRelayHost.isNotBlank() -> NetworkConfig.formatRelayUrl(NetworkConfig.configuredRelayHost)
            else -> NetworkConfig.discoverLanRelayUrl().orEmpty()
        }
        val targetRelayUrl = NetworkConfig.resolveRelayUrlForReceiver(rawOrDiscoveredUrl)
        if (targetRelayUrl.isBlank()) {
            callback?.onError(ErrorCode.ERR_RELAY_UNAVAILABLE, DomainError.RelayUnavailable.technicalMessage)
            transferRepository.updateSessionStatus(payload.sessionId, SessionStatus.FAILED, errorCode = ErrorCode.ERR_RELAY_UNAVAILABLE)
            return Result.failure(DomainError.RelayUnavailable)
        }

        auditRepository?.logEvent(
            SecurityAuditLog(
                sessionId = payload.sessionId,
                actorDevice = myProfile.model,
                eventType = AuditEventType.TRANSFER_STARTED,
                severity = AuditSeverity.INFO,
                details = "Đang thiết lập kết nối an toàn để nhận tệp..."
            )
        )

        // ADR-11 [11A]: Không đọc tên tệp từ QR; RelayClientEngine sẽ tự đổi tên từ SESSION_MANIFEST đã giải mã
        val targetFileName = when (payload.transferType) {
            TransferType.BATCH_FILES -> "${AppConstants.StorageDirectory.BATCH_DIR_PREFIX}${payload.sessionId.take(8)}"
            else -> "${AppConstants.StorageDirectory.FILE_PREFIX}${payload.sessionId.take(8)}"
        }
        val effectiveTempDir = tempDirectory?.apply { mkdirs() }
        val targetFile = File(targetDirectory, targetFileName)

        val relaySession = session.copy(
            channel = TransferChannel.RELAY_E2EE
        )
        val receiverRelayTicket = payload.relayTicketReceiver.ifBlank { payload.sessionToken }

        return try {
            val downloadedFile = relayEngine.receiveFileViaRelayWithRetry(
                relayWsUrl = targetRelayUrl,
                session = relaySession,
                targetFile = targetFile,
                expectedSha256 = "",
                relayAuthTicket = receiverRelayTicket,
                relayClientId = session.relayClientId,
                expectedSenderCertSha256 = payload.senderCertFingerprintBytes(),
                localProfile = myProfile,
                expectedTotalBytes = payload.totalBytes,
                callback = callback,
                onManifestRiskCheck = onManifestRiskCheck,
                tempDirectory = effectiveTempDir,
                maxRetries = reconnectPolicy.maxRelayRetries,
                handshakeTimeoutMs = reconnectPolicy.relayHandshakeTimeoutMs,
                backoffDelays = reconnectPolicy.relayBackoffDelaysMs,
                initialConnectState = if (isManualRetry) TransferEngineState.RECONNECTING else TransferEngineState.CONNECTING,
                beforeRetryAttempt = null,
                isNetworkOnline = isNetworkOnline,
                awaitNetworkReady = if (awaitNetworkReady != null) ({ awaitNetworkReady.invoke(true) }) else null
            )

            if (downloadedFile != null && downloadedFile.exists()) {
                val finalFile = downloadedFile

                transferRepository.updateSessionFile(payload.sessionId, finalFile.absolutePath)
                transferRepository.updateSessionStatus(payload.sessionId, SessionStatus.COMPLETED)
                val senderName = if (payload.senderDeviceModel.isNotBlank()) payload.senderDeviceModel else "thiết bị đối tác"
                auditRepository?.logEvent(
                    SecurityAuditLog(
                        sessionId = payload.sessionId,
                        actorDevice = myProfile.model,
                        eventType = AuditEventType.TRANSFER_COMPLETED,
                        severity = AuditSeverity.INFO,
                        details = "Đã nhận tệp an toàn thành công từ $senderName."
                    )
                )
                Result.success(finalFile)
            } else {
                if (relayEngine.wasCancelled()) {
                    transferRepository.updateSessionStatus(payload.sessionId, SessionStatus.CANCELLED)
                    Result.failure(CancellationException("Phiên truyền đã bị hủy"))
                } else {
                    transferRepository.updateSessionStatus(payload.sessionId, SessionStatus.FAILED, errorCode = ErrorCode.ERR_RELAY_UNAVAILABLE)
                    Result.failure(IOException("Không thể nhận tệp qua Relay Server (kết nối thất bại hoặc tệp lỗi)"))
                }
            }
        } catch (e: Exception) {
            val isCancelled = e is java.util.concurrent.CancellationException ||
                    e.message?.contains("CANCEL", ignoreCase = true) == true ||
                    e.message?.contains("hủy", ignoreCase = true) == true
            val isRejected = e.message?.contains(ErrorCode.ERR_DEVICE_REJECTED) == true ||
                    e.message?.contains("0x102") == true
            val isSecurityAlert = e is SecurityException ||
                    e is DomainError.CryptoTampered ||
                    e is DomainError.ManifestMismatch ||
                    e.message?.contains(ErrorCode.ERR_CRYPTO_TAMPERED) == true ||
                    e.message?.contains(ErrorCode.ERR_MANIFEST_MISMATCH) == true ||
                    e.message?.contains(ErrorCode.ERR_CHECKSUM_MISMATCH) == true
            if (isSecurityAlert) {
                auditRepository?.logEvent(
                    SecurityAuditLog(
                        sessionId = payload.sessionId,
                        actorDevice = myProfile.model,
                        eventType = AuditEventType.SECURITY_ALERT,
                        severity = AuditSeverity.SECURITY_ALERT,
                        details = "Cảnh báo an ninh khi nhận gói tệp qua Relay: ${e.message}"
                    )
                )
            }
            val finalStatus = when {
                isCancelled || isRejected -> SessionStatus.CANCELLED
                else -> SessionStatus.FAILED
            }
            transferRepository.updateSessionStatus(payload.sessionId, finalStatus, errorCode = e.message)
            Result.failure(e)
        }
    }
}
