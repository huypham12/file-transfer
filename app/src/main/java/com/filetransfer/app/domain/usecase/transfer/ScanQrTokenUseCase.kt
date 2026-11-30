package com.filetransfer.app.domain.usecase.transfer

import com.filetransfer.app.core.security.crypto.CryptoEngine
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.repository.IAuditRepository
import java.util.Base64

/**
 * FR-RCV-01: Quét mã QR, Thẩm định Chữ ký số ECDSA & Phân giải Token ngoài băng.
 * Tuân thủ SDD Mục 8.1 và Bảng 12.1.
 */
class ScanQrTokenUseCase(
    private val auditRepository: IAuditRepository? = null,
    private val requireSignature: Boolean = true
) {
    /**
     * Phân giải chuỗi mã QR raw nhận được từ Camera Scanner.
     * Kiểm tra chữ ký số ECDSA (mã lỗi 0x101) và thời hạn hiệu lực TTL 5 phút chống Replay Attack (mã lỗi 0x103).
     *
     * @param qrRawText Chuỗi văn bản quét được từ mã QR
     * @return Result<SessionQrPayload> Dữ liệu phân giải phiên
     */
    suspend fun execute(qrRawText: String): Result<SessionQrPayload> {
        return try {
            val payload = SessionQrPayload.parse(qrRawText)

            // 1. Thẩm định chữ ký số ECDSA trên toàn bộ payload chuẩn tắc (chống giả mạo / sửa đổi 1 ký tự)
            if (requireSignature && !verifyPayloadSignature(payload)) {
                auditRepository?.logEvent(
                    SecurityAuditLog(
                        sessionId = payload.sessionId,
                        actorDevice = "LOCAL_DEVICE",
                        eventType = AuditEventType.SECURITY_ALERT,
                        severity = AuditSeverity.SECURITY_ALERT,
                        details = "Phát hiện mã QR thiếu chữ ký số hoặc chữ ký ECDSA không hợp lệ (nghi vấn giả mạo)."
                    )
                )
                return Result.failure(
                    SecurityException("${ErrorCode.ERR_INVALID_CREDENTIAL}: Chữ ký số mã QR không hợp lệ hoặc nội dung đã bị chỉnh sửa.")
                )
            }

            // 2. Kiểm tra thời hạn hiệu lực (TTL 5 phút theo SDD 6.5 & 8.1)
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
                return Result.failure(SecurityException("${ErrorCode.ERR_SESSION_EXPIRED}: Mã QR đã hết hạn hiệu lực. Vui lòng yêu cầu người gửi tạo mã mới."))
            }

            Result.success(payload)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Xác minh chữ ký số ECDSA SHA256withECDSA bằng khóa công khai nhúng trong QR payload.
     */
    fun verifyPayloadSignature(payload: SessionQrPayload): Boolean {
        if (payload.senderPublicKey.isBlank() || payload.signature.isBlank()) {
            return false
        }
        return try {
            val pubKeyBytes = Base64.getUrlDecoder().decode(payload.senderPublicKey)
            val publicKey = CryptoEngine.decodeEcPublicKey(pubKeyBytes)
            val sigBytes = Base64.getUrlDecoder().decode(payload.signature)
            CryptoEngine.verifySignature(publicKey, payload.canonicalSigningBytes(), sigBytes)
        } catch (_: Throwable) {
            false
        }
    }

    suspend operator fun invoke(qrRawText: String): Result<SessionQrPayload> = execute(qrRawText)
}
