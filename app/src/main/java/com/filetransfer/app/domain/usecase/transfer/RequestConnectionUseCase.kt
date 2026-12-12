package com.filetransfer.app.domain.usecase.transfer

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.platform.network.NetworkConfig
import com.filetransfer.app.core.security.sanitizer.FilenameSanitizer
import com.filetransfer.app.core.storage.saf.SafeFileDeleter
import com.filetransfer.app.core.transfer.TransferProgressCallback
import com.filetransfer.app.core.transfer.lan.LanConnectUnreachableException
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.core.transfer.zip.SafeStreamExtractor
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
import java.util.zip.ZipInputStream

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
        onManifestRiskCheck: (suspend (List<String>) -> Boolean)? = null
    ): Result<File> {
        val effectiveRelay = relayEngineOverride ?: relayEngine

        // 1. Kiểm tra dung lượng bộ nhớ đĩa trống (StatFs) trước khi kết nối (FR-RCV-02)
        val hasSpace = checkReceiverStorageUseCase(payload.totalBytes, targetDirectory)
        if (!hasSpace) {
            val err = "${ErrorCode.ERR_INSUFFICIENT_STORAGE}: Thiết bị không đủ bộ nhớ trống để nhận ${payload.totalBytes} bytes (+ ${AppConstants.FlowControl.DISK_SAFETY_MARGIN_BYTES / (1024 * 1024)}MB an toàn)"
            return Result.failure(IOException(err))
        }

        // 2. Khởi tạo phiên nhận cục bộ trong CSDL (ADR-10: không lưu sessionToken thô xuống DB)
        val session = TransferSession(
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
        transferRepository.createSession(session.copy(sessionToken = ""))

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
            return receiveViaRelay(payload, session, myProfile, targetDirectory, effectiveRelay, callback, tempDirectory, onManifestRiskCheck)
        }

        // 4. Nếu mã QR là DIRECT_LAN, thử kết nối LAN Socket TCP + TLS mTLS Pinning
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
            timeoutMs = NetworkConfig.LAN_FAST_PROBE_TIMEOUT_MS,
            callback = callback,
            onManifestRiskCheck = onManifestRiskCheck,
            tempDirectory = tempDirectory
        )

        if (transferResult.isSuccess) {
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

        // 5. Phase 5 Fix (ADR-09): Chỉ chuyển dự phòng sang Relay khi lỗi thực sự là không thể thiết lập TCP LAN
        // (TUYỆT ĐỐI không fallback khi gặp Read timed out lúc chờ Manual Approval hay lỗi bảo mật / từ chối)
        val exception = transferResult.exceptionOrNull()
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

        val isNetworkUnreachable = !isSecurityOrBusinessRejection && (
                exception is LanConnectUnreachableException ||
                exception is java.net.ConnectException ||
                exception is java.net.NoRouteToHostException ||
                rawError.contains("ETIMEDOUT", ignoreCase = true) ||
                rawError.contains("ECONNREFUSED", ignoreCase = true) ||
                rawError.contains("Connection refused", ignoreCase = true) ||
                rawError.contains("No route to host", ignoreCase = true) ||
                rawError.contains("CONNECT_ERROR", ignoreCase = true)
            )

        val hasRelayCandidate = payload.relayUrl.isNotBlank() ||
                NetworkConfig.configuredRelayHost.isNotBlank()

        // TỰ ĐỘNG CHUYỂN TIẾP DỰ PHÒNG (FAILOVER SANG RELAY SERVER)
        if (isNetworkUnreachable && effectiveRelay != null && hasRelayCandidate) {
            transferRepository.updateSessionChannel(payload.sessionId, TransferChannel.RELAY_E2EE)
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
            return receiveViaRelay(payload, session, myProfile, targetDirectory, effectiveRelay, callback, tempDirectory, onManifestRiskCheck)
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
        onManifestRiskCheck: (suspend (List<String>) -> Boolean)? = null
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

        val isArchive = payload.transferType == TransferType.BATCH_FILES
        // ADR-11 [11A]: Không đọc tên tệp từ QR; RelayClientEngine sẽ tự đổi tên từ SESSION_MANIFEST đã giải mã
        val targetFileName = when (payload.transferType) {
            TransferType.BATCH_FILES -> "${AppConstants.StorageDirectory.BATCH_DIR_PREFIX}${payload.sessionId.take(8)}${AppConstants.StorageDirectory.ZIP_EXTENSION}"
            else -> "${AppConstants.StorageDirectory.FILE_PREFIX}${payload.sessionId.take(8)}"
        }
        val effectiveTempDir = tempDirectory?.apply { mkdirs() }
        val targetFile = if (isArchive && effectiveTempDir != null) {
            File(effectiveTempDir, targetFileName)
        } else {
            File(targetDirectory, targetFileName)
        }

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
                expectedSenderCertSha256 = payload.senderCertFingerprintBytes(),
                localProfile = myProfile,
                expectedTotalBytes = payload.totalBytes,
                callback = callback,
                onManifestRiskCheck = onManifestRiskCheck,
                tempDirectory = effectiveTempDir
            )

            if (downloadedFile != null && downloadedFile.exists()) {
                // Nếu là gói nhiều tệp (batch), tự động giải nén an toàn vào completed/ và xóa sạch tệp nén tạm
                val finalFile = if (isArchive) {
                    val folderPrefix = AppConstants.StorageDirectory.BATCH_DIR_PREFIX
                    val targetFolderName = "$folderPrefix${payload.sessionId.take(8)}"
                    val extractDir = File(targetDirectory, targetFolderName)
                    try {
                        SafeStreamExtractor.extractZipFile(
                            zipFile = downloadedFile,
                            destinationDir = extractDir
                        )
                        SafeFileDeleter.wipeAndSanitizeFile(downloadedFile)
                        extractDir
                    } catch (e: Exception) {
                        SafeFileDeleter.wipeAndSanitizeFile(downloadedFile)
                        SafeFileDeleter.wipeDirectory(extractDir)
                        if (e is SecurityException) {
                            auditRepository?.logEvent(
                                SecurityAuditLog(
                                    sessionId = payload.sessionId,
                                    actorDevice = myProfile.model,
                                    eventType = AuditEventType.SECURITY_ALERT,
                                    severity = AuditSeverity.SECURITY_ALERT,
                                    details = "Chặn giải nén gói tệp nguy hiểm qua Relay: ${e.message}"
                                )
                            )
                        }
                        throw e
                    }
                } else {
                    downloadedFile
                }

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
            val finalStatus = when {
                isCancelled || isRejected -> SessionStatus.CANCELLED
                else -> SessionStatus.FAILED
            }
            transferRepository.updateSessionStatus(payload.sessionId, finalStatus, errorCode = e.message)
            Result.failure(e)
        }
    }
}
