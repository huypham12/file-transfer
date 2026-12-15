package com.filetransfer.app.domain.usecase.transfer

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.platform.network.NetworkConfig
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
import java.io.File
import java.io.IOException

/**
 * FR-RCV-03: Gửi yêu cầu kết nối kèm danh tính phần cứng thiết bị.
 * Hỗ trợ chế độ kênh đôi: Ưu tiên LAN trực tiếp, tự động chuyển tiếp dự phòng (Fallback) sang Server Go Relay.
 * Tuân thủ SDD Mục 7.4, 8.1, 8.3, 10.5.
 */
class RequestConnectionUseCase(
    private val transferRepository: ITransferRepository,
    private val checkReceiverStorageUseCase: CheckReceiverStorageUseCase,
    private val auditRepository: IAuditRepository? = null,
    private val relayEngine: RelayClientEngine? = null
) {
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
        isManualRetry: Boolean = false
    ): Result<File> {
        val effectiveRelay = relayEngineOverride ?: relayEngine

        // 1. Kiểm tra dung lượng bộ nhớ đĩa trống (StatFs) trước khi kết nối (FR-RCV-02)
        val hasSpace = checkReceiverStorageUseCase(payload.totalBytes, targetDirectory)
        if (!hasSpace) {
            val err = "${ErrorCode.ERR_INSUFFICIENT_STORAGE}: Thiết bị không đủ bộ nhớ trống để nhận ${payload.totalBytes} bytes (+ ${AppConstants.FlowControl.DISK_SAFETY_MARGIN_BYTES / (1024 * 1024)}MB an toàn)"
            return Result.failure(IOException(err))
        }

        // 2. Khởi tạo hoặc khôi phục phiên nhận cục bộ trong CSDL (bảo toàn confirmedOffset khi reconnect)
        val existingSession = transferRepository.getSessionById(payload.sessionId)
        val session = if (existingSession != null) {
            transferRepository.updateSessionChannel(payload.sessionId, payload.channel)
            transferRepository.updateSessionStatus(payload.sessionId, SessionStatus.HANDSHAKING)
            existingSession.copy(
                sessionToken = payload.sessionToken,
                channel = payload.channel,
                status = SessionStatus.HANDSHAKING
            )
        } else {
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
                startedAt = System.currentTimeMillis()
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

        // 3. Nếu mã QR chỉ định kênh Relay, kết nối thẳng qua Relay
        if (payload.channel.isRelay && effectiveRelay != null) {
            callback?.onChannelChanged(TransferChannel.RELAY_E2EE)
            return receiveViaRelay(
                payload = payload,
                session = session,
                myProfile = myProfile,
                targetDirectory = targetDirectory,
                relayEngine = effectiveRelay,
                lanEngine = lanEngine,
                callback = callback,
                tempDirectory = tempDirectory,
                onManifestRiskCheck = onManifestRiskCheck,
                isManualRetry = isManualRetry
            )
        }

        // 4. Nếu mã QR là DIRECT_LAN, thử kết nối LAN Socket TCP + TLS mTLS Pinning
        callback?.onChannelChanged(TransferChannel.DIRECT_LAN)
        val lanProbeTimeoutMs = if (isManualRetry) {
            minOf(NetworkConfig.LAN_FAST_PROBE_TIMEOUT_MS, AppConstants.Timeout.LAN_RETRY_REPROBE_TIMEOUT_MS)
        } else {
            NetworkConfig.LAN_FAST_PROBE_TIMEOUT_MS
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
            timeoutMs = lanProbeTimeoutMs,
            callback = callback,
            onManifestRiskCheck = onManifestRiskCheck,
            tempDirectory = tempDirectory
        )

        if (transferResult.isSuccess) {
            return completeLanTransfer(payload, myProfile, targetName, transferResult)
        }

        // 5. Phase 5 Fix (ADR-09): Chỉ chuyển dự phòng sang Relay khi lỗi thực sự là không thể thiết lập TCP LAN
        // (TUYỆT ĐỐI không fallback khi gặp Read timed out lúc chờ Manual Approval hay lỗi bảo mật / từ chối)
        val exception = transferResult.exceptionOrNull()
        val rawError = exception?.message ?: "Lỗi kết nối không xác định"
        val isNetworkUnreachable = isLanUnreachableError(exception)

        val hasRelayCandidate = payload.relayUrl.isNotBlank() ||
                NetworkConfig.configuredRelayHost.isNotBlank()

        // TỰ ĐỘNG CHUYỂN TIẾP DỰ PHÒNG (FAILOVER SANG RELAY SERVER)
        if (isNetworkUnreachable && effectiveRelay != null && hasRelayCandidate) {
            transferRepository.updateSessionChannel(payload.sessionId, TransferChannel.RELAY_E2EE)
            callback?.onChannelChanged(TransferChannel.RELAY_E2EE)
            callback?.onStateChanged(com.filetransfer.app.core.transfer.TransferEngineState.RECONNECTING)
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
                session = session,
                myProfile = myProfile,
                targetDirectory = targetDirectory,
                relayEngine = effectiveRelay,
                lanEngine = lanEngine,
                callback = callback,
                tempDirectory = tempDirectory,
                onManifestRiskCheck = onManifestRiskCheck,
                isManualRetry = isManualRetry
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

    private fun isLanUnreachableError(exception: Throwable?): Boolean {
        val rawError = exception?.message ?: "Lỗi kết nối không xác định"
        val isSecurityOrBusinessRejection = exception is SecurityException ||
            exception is DomainError ||
            exception is kotlin.coroutines.cancellation.CancellationException ||
            rawError.contains(ErrorCode.ERR_DEVICE_REJECTED) ||
            rawError.contains(ErrorCode.ERR_INVALID_CREDENTIAL) ||
            rawError.contains(ErrorCode.ERR_SESSION_REVOKED) ||
            rawError.contains(ErrorCode.ERR_SESSION_FULL) ||
            rawError.contains(ErrorCode.ERR_MANIFEST_MISMATCH) ||
            rawError.contains(ErrorCode.ERR_CRYPTO_TAMPERED) ||
            rawError.contains("Read timed out", ignoreCase = true)

        return !isSecurityOrBusinessRejection && (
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
        lanEngine: LanTransferEngine? = null,
        callback: TransferProgressCallback? = null,
        tempDirectory: File? = null,
        onManifestRiskCheck: (suspend (List<String>) -> Boolean)? = null,
        isManualRetry: Boolean = false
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

        val isBatch = payload.transferType == TransferType.BATCH_FILES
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

        val targetName = if (payload.senderDeviceModel.isNotBlank()) payload.senderDeviceModel else "thiết bị đối tác"
        val lanReprobeCallback: (suspend (Int) -> File?)? = if (!payload.channel.isRelay && lanEngine != null) {
            { _ ->
                callback?.onChannelChanged(TransferChannel.DIRECT_LAN)
                val lanAttempt = lanEngine.connectReceiver(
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
                    timeoutMs = minOf(NetworkConfig.LAN_FAST_PROBE_TIMEOUT_MS, AppConstants.Timeout.LAN_RETRY_REPROBE_TIMEOUT_MS),
                    callback = callback,
                    onManifestRiskCheck = onManifestRiskCheck,
                    tempDirectory = effectiveTempDir
                )
                if (lanAttempt.isSuccess) {
                    transferRepository.updateSessionChannel(payload.sessionId, TransferChannel.DIRECT_LAN)
                    completeLanTransfer(payload, myProfile, targetName, lanAttempt).getOrNull()
                } else {
                    val lanErr = lanAttempt.exceptionOrNull()
                    if (!isLanUnreachableError(lanErr) && lanErr != null) {
                        throw lanErr
                    }
                    callback?.onChannelChanged(TransferChannel.RELAY_E2EE)
                    callback?.onStateChanged(com.filetransfer.app.core.transfer.TransferEngineState.RECONNECTING)
                    null
                }
            }
        } else {
            null
        }

        return try {
            val downloadedFile = relayEngine.receiveFileViaRelayWithRetry(
                relayWsUrl = targetRelayUrl,
                session = relaySession,
                targetFile = targetFile,
                expectedSha256 = "",
                relayAuthTicket = receiverRelayTicket,
                expectedSenderCertSha256 = payload.senderCertFingerprintBytes(),
                localProfile = myProfile,
                expectedTotalBytes = payload.totalBytes,
                callback = callback,
                onManifestRiskCheck = onManifestRiskCheck,
                tempDirectory = effectiveTempDir,
                maxRetries = if (isManualRetry) AppConstants.Retry.MAX_MANUAL_RELAY_RETRIES else AppConstants.Retry.MAX_RELAY_RETRIES,
                handshakeTimeoutMs = if (isManualRetry) AppConstants.Timeout.RELAY_MANUAL_RETRY_HANDSHAKE_TIMEOUT_MS else AppConstants.Timeout.RELAY_HANDSHAKE_TIMEOUT_MS,
                backoffDelays = if (isManualRetry) AppConstants.Retry.MANUAL_RETRY_BACKOFF_DELAYS_MS else AppConstants.Retry.BACKOFF_DELAYS_MS,
                initialConnectState = if (isManualRetry) com.filetransfer.app.core.transfer.TransferEngineState.RECONNECTING else com.filetransfer.app.core.transfer.TransferEngineState.CONNECTING,
                beforeRetryAttempt = lanReprobeCallback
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
                transferRepository.updateSessionStatus(payload.sessionId, SessionStatus.FAILED, errorCode = ErrorCode.ERR_RELAY_UNAVAILABLE)
                Result.failure(IOException("Không thể nhận tệp qua Relay Server (kết nối thất bại hoặc tệp lỗi)"))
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
