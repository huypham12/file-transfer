package com.filetransfer.app.domain.usecase.transfer

import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.repository.IAuditRepository
import com.filetransfer.app.domain.repository.ITransferRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Xử lý kết thúc phiên chia sẻ phía Người gửi một cách an toàn và đúng ngữ nghĩa.
 *
 * Tiêu chí đánh giá trạng thái hoàn tất:
 * - Nếu completedCount >= maxReceivers: SessionStatus.COMPLETED
 * - Nếu 0 < completedCount < maxReceivers: SessionStatus.PARTIALLY_COMPLETED
 * - Nếu completedCount == 0 && isExpired: SessionStatus.EXPIRED
 * - Nếu completedCount == 0 && user chủ động dừng / hủy: SessionStatus.CANCELLED
 */
class StopSharingSessionUseCase(
    private val transferRepository: ITransferRepository,
    private val auditRepository: IAuditRepository? = null
) {
    suspend fun execute(
        sessionId: String,
        isExpired: Boolean = false,
        reason: String? = null
    ): SessionStatus = withContext(Dispatchers.IO) {
        if (sessionId.isBlank()) return@withContext SessionStatus.CANCELLED

        val session = transferRepository.getSessionById(sessionId)
        val completedReceivers = transferRepository.countCompletedReceivers(sessionId)
        val maxReceivers = session?.maxReceivers ?: 5

        // Terminal State Guard:
        // Nếu phiên đã EXPIRED và không có máy nào hoàn tất (0 máy nhận),
        // việc người dùng đóng phiên sau đó (isExpired = false) KHÔNG được ghi đè thành CANCELLED
        val currentStatus = session?.status
        if (currentStatus == SessionStatus.EXPIRED && !isExpired && completedReceivers == 0) {
            return@withContext SessionStatus.EXPIRED
        }
        // Nếu phiên đã hoàn tất, không ghi đè lại
        if (currentStatus == SessionStatus.COMPLETED) {
            return@withContext SessionStatus.COMPLETED
        }

        val outcomeStatus = when {
            completedReceivers >= maxReceivers -> SessionStatus.COMPLETED
            completedReceivers > 0 -> SessionStatus.PARTIALLY_COMPLETED
            isExpired -> SessionStatus.EXPIRED
            else -> SessionStatus.CANCELLED
        }

        val closeReasonText = reason ?: when (outcomeStatus) {
            SessionStatus.COMPLETED -> "Phiên đã hoàn tất ($completedReceivers/$maxReceivers máy đã nhận)"
            SessionStatus.PARTIALLY_COMPLETED -> "Dừng phiên: $completedReceivers/$maxReceivers máy đã nhận thành công"
            SessionStatus.EXPIRED -> "Mã QR đã hết thời gian hiệu lực (TTL)"
            SessionStatus.CANCELLED -> "Người gửi chủ động dừng chia sẻ"
            else -> "Kết thúc phiên"
        }

        transferRepository.closeSessionWithOutcome(
            sessionId = sessionId,
            status = outcomeStatus,
            closeReason = closeReasonText
        )

        auditRepository?.logEvent(
            SecurityAuditLog(
                sessionId = sessionId,
                actorDevice = "LOCAL_DEVICE",
                eventType = when (outcomeStatus) {
                    SessionStatus.COMPLETED, SessionStatus.PARTIALLY_COMPLETED -> AuditEventType.TRANSFER_COMPLETED
                    SessionStatus.CANCELLED -> AuditEventType.TRANSFER_CANCELLED
                    else -> AuditEventType.SECURITY_ALERT
                },
                severity = if (outcomeStatus == SessionStatus.CANCELLED || outcomeStatus == SessionStatus.EXPIRED) {
                    AuditSeverity.WARNING
                } else {
                    AuditSeverity.INFO
                },
                details = closeReasonText
            )
        )

        outcomeStatus
    }

    suspend operator fun invoke(
        sessionId: String,
        isExpired: Boolean = false,
        reason: String? = null
    ): SessionStatus = execute(sessionId, isExpired, reason)
}
