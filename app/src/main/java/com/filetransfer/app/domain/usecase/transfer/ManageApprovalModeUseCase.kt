package com.filetransfer.app.domain.usecase.transfer

import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.repository.IAuditRepository
import com.filetransfer.app.domain.repository.ITransferRepository

/**
 * FR-SND-04: Quản lý Chế độ Phê duyệt Thiết bị (Auto-Accept vs Manual Approval).
 * Tuân thủ SDD Mục 7.4 và Bảng 12.1.
 */
class ManageApprovalModeUseCase(
    private val transferRepository: ITransferRepository,
    private val auditRepository: IAuditRepository? = null
) {
    /**
     * Cập nhật chế độ phê duyệt cho một phiên gửi đang hoạt động.
     *
     * @param sessionId Định danh phiên truyền
     * @param mode Chế độ phê duyệt mới (AUTO_ACCEPT hoặc MANUAL_APPROVAL)
     */
    suspend fun execute(sessionId: String, mode: ApprovalMode) {
        if (sessionId.isBlank()) return

        transferRepository.updateApprovalMode(sessionId, mode)

        val modeDesc = if (mode == ApprovalMode.AUTO_ACCEPT) "Tự động chấp nhận kết nối" else "Duyệt thủ công từng thiết bị"
        auditRepository?.logEvent(
            SecurityAuditLog(
                sessionId = sessionId,
                actorDevice = "LOCAL_DEVICE",
                eventType = AuditEventType.APPROVAL_MODE_CHANGED,
                severity = AuditSeverity.INFO,
                details = "Đã chuyển sang chế độ: $modeDesc"
            )
        )
    }

    suspend operator fun invoke(sessionId: String, mode: ApprovalMode) = execute(sessionId, mode)
}

