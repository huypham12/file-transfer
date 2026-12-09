package com.filetransfer.app.domain.usecase.transfer

import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.repository.IAuditRepository

/**
 * FR-RCV-01: Quét và thẩm định mã QR / Share Code Protocol v2 (ADR-01 + ADR-02).
 *
 * - Kiểm tra bắt buộc phiên bản `v == 2` (từ chối QR v1 cũ với `0x107` chống hạ cấp).
 * - Kiểm tra tính hợp lệ cấu trúc `k` (32B OOB secret) và `fp` (32B SHA-256 chứng chỉ TLS Sender).
 * - Kiểm tra thời hạn hiệu lực TTL (`0x103`).
 * - Xác thực mật mã thực sự đối với Sender được thực thi bởi TLS mTLS Certificate Pinning khi kết nối.
 */
class ScanQrTokenUseCase(
    private val auditRepository: IAuditRepository? = null
) {
    suspend fun execute(qrRawText: String): Result<SessionQrPayload> {
        return try {
            val payload = SessionQrPayload.parse(qrRawText)

            if (payload.isExpired) {
                auditRepository?.logEvent(
                    SecurityAuditLog(
                        sessionId = payload.sessionId,
                        actorDevice = "LOCAL_DEVICE",
                        eventType = AuditEventType.SECURITY_ALERT,
                        severity = AuditSeverity.WARNING,
                        details = "Mã QR đã hết hạn. Vui lòng yêu cầu người gửi tạo mã mới."
                    )
                )
                return Result.failure(DomainError.SessionExpired)
            }

            Result.success(payload)
        } catch (e: DomainError) {
            if (e is DomainError.ProtocolVersionMismatch || e is DomainError.InvalidCredential) {
                auditRepository?.logEvent(
                    SecurityAuditLog(
                        sessionId = "UNKNOWN",
                        actorDevice = "LOCAL_DEVICE",
                        eventType = AuditEventType.SECURITY_ALERT,
                        severity = AuditSeverity.SECURITY_ALERT,
                        details = e.technicalMessage
                    )
                )
            }
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend operator fun invoke(qrRawText: String): Result<SessionQrPayload> = execute(qrRawText)
}
