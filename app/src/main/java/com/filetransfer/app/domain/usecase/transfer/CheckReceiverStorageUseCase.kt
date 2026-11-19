package com.filetransfer.app.domain.usecase.transfer

import com.filetransfer.app.core.platform.storage.IStorageAuditor
import com.filetransfer.app.core.platform.storage.StatFsStorageAuditor
import com.filetransfer.app.core.platform.storage.StorageAuditResult
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.repository.IAuditRepository
import java.io.File

/**
 * FR-RCV-02: Đo đĩa trống thực tế thiết bị nhận (StatFs) & Cảnh báo dung lượng.
 * Tuân thủ SDD Bảng 12.1 và Mục 4.6, 8.5.
 */
class CheckReceiverStorageUseCase(
    private val storageAuditor: IStorageAuditor = StatFsStorageAuditor(),
    private val auditRepository: IAuditRepository? = null
) {
    /**
     * Kiểm tra dung lượng đĩa khả dụng trước khi chấp nhận tải tệp/thư mục.
     *
     * @param requiredBytes Dung lượng tệp tin cần tải về (byte)
     * @param targetDir Thư mục tiếp nhận tải về (Sandbox)
     * @param sessionId Định danh phiên truyền (tùy chọn để ghi log)
     * @return StorageAuditResult kết quả đánh giá dung lượng chi tiết
     */
    suspend fun execute(
        requiredBytes: Long,
        targetDir: File? = null,
        sessionId: String = ""
    ): StorageAuditResult {
        val result = storageAuditor.auditStorage(requiredBytes, targetDir)
        if (!result.isSufficient) {
            val neededMb = (result.requiredBytes + result.safetyMarginBytes + 1024 * 1024 - 1) / (1024 * 1024)
            val availableMb = result.availableBytes / (1024 * 1024)
            val message = "Không đủ dung lượng lưu trữ để nhận tệp (Cần khoảng $neededMb MB, còn trống $availableMb MB). Vui lòng giải phóng thêm bộ nhớ rồi thử lại."
            auditRepository?.logEvent(
                SecurityAuditLog(
                    sessionId = sessionId,
                    actorDevice = "LOCAL_DEVICE",
                    eventType = AuditEventType.STORAGE_INSUFFICIENT,
                    severity = AuditSeverity.ERROR,
                    details = message
                )
            )
        }
        return result
    }

    suspend operator fun invoke(requiredBytes: Long, targetDir: File? = null): Boolean {
        return execute(requiredBytes, targetDir).isSufficient
    }
}

