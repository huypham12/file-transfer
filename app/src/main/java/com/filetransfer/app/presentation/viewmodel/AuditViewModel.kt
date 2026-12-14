package com.filetransfer.app.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.domain.usecase.audit.QuerySecurityAuditUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * ViewModel quản lý truy vấn và hiển thị nhật ký kiểm toán an ninh cục bộ (FR-AUD-01).
 * Hỗ trợ bộ lọc mức độ nghiêm trọng và tìm kiếm sự kiện thời gian thực.
 */
class AuditViewModel(
    private val querySecurityAuditUseCase: QuerySecurityAuditUseCase,
    private val customScope: CoroutineScope? = null
) : ViewModel() {

    private val scope: CoroutineScope get() = customScope ?: viewModelScope

    private val _uiState = MutableStateFlow(AuditUiState())
    val uiState: StateFlow<AuditUiState> = _uiState.asStateFlow()

    private var auditJob: Job? = null

    /**
     * Tải và liên tục quan sát nhật ký kiểm toán an ninh sắp xếp theo thời gian mới nhất.
     */
    fun loadLogs(sessionId: String? = null) {
        auditJob?.cancel()
        auditJob = scope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            querySecurityAuditUseCase(sessionId).collect { logs ->
                _uiState.update { current ->
                    current.copy(
                        logs = logs,
                        filteredLogs = applyFilter(logs, current.filterSeverity, current.searchQuery),
                        isLoading = false,
                        errorMessage = null
                    )
                }
            }
        }
    }

    /**
     * Lọc danh sách theo mức độ nghiêm trọng (ALL, INFO, WARNING, CRITICAL).
     */
    fun filterBySeverity(severity: String) {
        _uiState.update { current ->
            current.copy(
                filterSeverity = severity,
                filteredLogs = applyFilter(current.logs, severity, current.searchQuery)
            )
        }
    }

    /**
     * Tìm kiếm sự kiện theo từ khóa (chi tiết, actor, loại sự kiện).
     */
    fun search(query: String) {
        _uiState.update { current ->
            current.copy(
                searchQuery = query,
                filteredLogs = applyFilter(current.logs, current.filterSeverity, query)
            )
        }
    }

    private fun applyFilter(logs: List<SecurityAuditLog>, severity: String, query: String): List<SecurityAuditLog> =
        filterLogs(logs, severity, query)

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    override fun onCleared() {
        super.onCleared()
        auditJob?.cancel()
    }

    companion object {
        fun filterLogs(logs: List<SecurityAuditLog>, severity: String, query: String): List<SecurityAuditLog> {
            val upperSeverity = severity.uppercase()
            return logs.filter { log ->
                val matchSeverity = when (upperSeverity) {
                    "ALL" -> true
                    "INFO" -> log.severity == AuditSeverity.INFO
                    "WARNING" -> log.severity == AuditSeverity.WARNING || log.severity == AuditSeverity.SECURITY_ALERT
                    "ERROR" -> log.severity == AuditSeverity.ERROR
                    "SECURITY_ALERT" -> log.severity == AuditSeverity.SECURITY_ALERT
                    else -> log.severity.name.equals(severity, ignoreCase = true)
                }
                val matchQuery = if (query.isBlank()) true else {
                    val localizedEventName = when (log.eventType) {
                        com.filetransfer.app.domain.model.AuditEventType.SESSION_CREATED -> "Đã tạo mã nhận tệp"
                        com.filetransfer.app.domain.model.AuditEventType.SESSION_APPROVED -> "Đã cho phép nhận tệp"
                        com.filetransfer.app.domain.model.AuditEventType.APPROVAL_MODE_CHANGED -> "Đã đổi chế độ duyệt"
                        com.filetransfer.app.domain.model.AuditEventType.TRUSTED_DEVICE_ADDED -> "Đã thêm thiết bị tin cậy"
                        com.filetransfer.app.domain.model.AuditEventType.TRUSTED_DEVICE_REMOVED -> "Đã gỡ thiết bị tin cậy"
                        com.filetransfer.app.domain.model.AuditEventType.SESSION_REJECTED -> "Đã từ chối yêu cầu nhận tệp"
                        com.filetransfer.app.domain.model.AuditEventType.DEVICE_CONNECTED -> "Thiết bị đã kết nối"
                        com.filetransfer.app.domain.model.AuditEventType.TRANSFER_STARTED -> "Đã bắt đầu truyền tệp"
                        com.filetransfer.app.domain.model.AuditEventType.TRANSFER_COMPLETED -> "Truyền tệp thành công"
                        com.filetransfer.app.domain.model.AuditEventType.TRANSFER_PAUSED -> "Đã tạm dừng truyền tệp"
                        com.filetransfer.app.domain.model.AuditEventType.TRANSFER_RESUMED -> "Đã tiếp tục truyền tệp"
                        com.filetransfer.app.domain.model.AuditEventType.TRANSFER_CANCELLED -> "Đã hủy truyền tệp"
                        com.filetransfer.app.domain.model.AuditEventType.CHECKSUM_VERIFIED -> "Đã kiểm tra tệp"
                        com.filetransfer.app.domain.model.AuditEventType.CHECKSUM_FAILED -> "Tệp nhận được không khớp"
                        com.filetransfer.app.domain.model.AuditEventType.STORAGE_INSUFFICIENT -> "Không đủ dung lượng"
                        com.filetransfer.app.domain.model.AuditEventType.BIOMETRIC_AUTHENTICATED -> "Xác thực bảo mật"
                        com.filetransfer.app.domain.model.AuditEventType.BIOMETRIC_FAILED -> "Lỗi xác thực bảo mật"
                        com.filetransfer.app.domain.model.AuditEventType.FILE_OPENED -> "Mở tệp"
                        com.filetransfer.app.domain.model.AuditEventType.CONNECTION_FAILED -> "Lỗi kết nối mạng"
                        com.filetransfer.app.domain.model.AuditEventType.SECURITY_ALERT -> "Cảnh báo bảo mật"
                        com.filetransfer.app.domain.model.AuditEventType.CRYPTO_TAMPERING_DETECTED -> "Không xác minh được dữ liệu nhận"
                    }
                    log.details.contains(query, ignoreCase = true) ||
                        log.actorDevice.contains(query, ignoreCase = true) ||
                        log.eventType.name.contains(query, ignoreCase = true) ||
                        localizedEventName.contains(query, ignoreCase = true) ||
                        (log.sessionId?.contains(query, ignoreCase = true) == true)
                }
                matchSeverity && matchQuery
            }
        }
    }
}
