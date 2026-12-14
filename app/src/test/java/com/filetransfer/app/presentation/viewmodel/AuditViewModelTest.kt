package com.filetransfer.app.presentation.viewmodel

import com.filetransfer.app.data.local.db.dao.InMemoryAuditLogDao
import com.filetransfer.app.data.repository.AuditRepositoryImpl
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.usecase.audit.QuerySecurityAuditUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AuditViewModelTest {

    private lateinit var auditDao: InMemoryAuditLogDao
    private lateinit var auditRepository: AuditRepositoryImpl
    private lateinit var queryUseCase: QuerySecurityAuditUseCase
    private lateinit var viewModel: AuditViewModel

    @Before
    fun setUp() {
        auditDao = InMemoryAuditLogDao()
        auditRepository = AuditRepositoryImpl(auditDao)
        queryUseCase = QuerySecurityAuditUseCase(auditRepository)

        viewModel = AuditViewModel(
            querySecurityAuditUseCase = queryUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )
    }

    private suspend fun insertSampleLogs() {
        auditRepository.logEvent(
            SecurityAuditLog(
                sessionId = "sess_001",
                eventType = AuditEventType.SESSION_CREATED,
                actorDevice = "Xiaomi Redmi Turbo 4 Pro",
                severity = AuditSeverity.INFO,
                details = "Đã khởi tạo phiên phát chia sẻ 1-N"
            )
        )
        auditRepository.logEvent(
            SecurityAuditLog(
                sessionId = "sess_001",
                eventType = AuditEventType.SECURITY_ALERT,
                actorDevice = "Unknown Scanner",
                severity = AuditSeverity.SECURITY_ALERT,
                details = "0x103: Quét mã QR đã hết hạn hiệu lực"
            )
        )
        auditRepository.logEvent(
            SecurityAuditLog(
                sessionId = "sess_002",
                eventType = AuditEventType.TRANSFER_COMPLETED,
                actorDevice = "Samsung Galaxy S23",
                severity = AuditSeverity.WARNING,
                details = "Dung lượng bộ nhớ máy nhận gần đầy (còn dưới 500MB)"
            )
        )
        auditRepository.logEvent(
            SecurityAuditLog(
                sessionId = "sess_003",
                eventType = AuditEventType.STORAGE_INSUFFICIENT,
                actorDevice = "Xiaomi Redmi Turbo 4 Pro",
                severity = AuditSeverity.ERROR,
                details = "Không đủ dung lượng lưu trữ để nhận tệp"
            )
        )
    }

    @Test
    fun testLoadLogs_populatesLogsList() = runBlocking {
        insertSampleLogs()

        viewModel.loadLogs()

        val state = viewModel.uiState.value
        assertEquals(4, state.logs.size)
        assertEquals(4, state.filteredLogs.size)
        assertFalse(state.isLoading)
        assertNull(state.errorMessage)
    }

    @Test
    fun testFilterBySeverity_filtersCorrectly() = runBlocking {
        insertSampleLogs()
        viewModel.loadLogs()

        // Lọc WARNING (gộp cả WARNING và SECURITY_ALERT)
        viewModel.filterBySeverity("WARNING")
        var state = viewModel.uiState.value
        assertEquals("WARNING", state.filterSeverity)
        assertEquals(2, state.filteredLogs.size)
        assertTrue(state.filteredLogs.all { it.severity == AuditSeverity.WARNING || it.severity == AuditSeverity.SECURITY_ALERT })

        // Lọc ERROR
        viewModel.filterBySeverity("ERROR")
        state = viewModel.uiState.value
        assertEquals(1, state.filteredLogs.size)
        assertEquals(AuditSeverity.ERROR, state.filteredLogs[0].severity)

        // Lọc INFO
        viewModel.filterBySeverity("INFO")
        state = viewModel.uiState.value
        assertEquals(1, state.filteredLogs.size)
        assertEquals(AuditSeverity.INFO, state.filteredLogs[0].severity)

        // Lọc ALL
        viewModel.filterBySeverity("ALL")
        state = viewModel.uiState.value
        assertEquals(4, state.filteredLogs.size)
    }

    @Test
    fun testSearch_filtersByKeywordInDetailsOrDevice() = runBlocking {
        insertSampleLogs()
        viewModel.loadLogs()

        // Tìm kiếm theo tên thiết bị
        viewModel.search("Redmi")
        var state = viewModel.uiState.value
        assertEquals(2, state.filteredLogs.size)
        assertTrue(state.filteredLogs.all { it.actorDevice.contains("Redmi") })

        // Tìm kiếm theo mã lỗi trong details
        viewModel.search("0x103")
        state = viewModel.uiState.value
        assertEquals(1, state.filteredLogs.size)
        assertTrue(state.filteredLogs[0].details.contains("0x103"))

        // Xóa tìm kiếm
        viewModel.search("")
        state = viewModel.uiState.value
        assertEquals(4, state.filteredLogs.size)
    }

    @Test
    fun testCompanionFilterLogs_matchesPagerPerSeverityFiltering() = runBlocking {
        insertSampleLogs()
        viewModel.loadLogs()
        val allLogs = viewModel.uiState.value.logs

        assertEquals(4, AuditViewModel.filterLogs(allLogs, "ALL", "").size)
        assertEquals(1, AuditViewModel.filterLogs(allLogs, "INFO", "").size)
        assertEquals(2, AuditViewModel.filterLogs(allLogs, "WARNING", "").size)
        assertEquals(1, AuditViewModel.filterLogs(allLogs, "ERROR", "").size)
        assertEquals(1, AuditViewModel.filterLogs(allLogs, "ERROR", "Redmi").size)
        assertEquals(0, AuditViewModel.filterLogs(allLogs, "INFO", "0x103").size)
    }
}

