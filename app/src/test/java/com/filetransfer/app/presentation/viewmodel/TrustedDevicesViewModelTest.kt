package com.filetransfer.app.presentation.viewmodel

import com.filetransfer.app.data.local.db.dao.InMemoryAuditLogDao
import com.filetransfer.app.data.repository.AuditRepositoryImpl
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.usecase.device.FakeTrustedDeviceRepository
import com.filetransfer.app.domain.usecase.device.ManageTrustedDevicesUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TrustedDevicesViewModelTest {

    private lateinit var useCase: ManageTrustedDevicesUseCase
    private lateinit var viewModel: TrustedDevicesViewModel

    @Before
    fun setUp() {
        val repo = FakeTrustedDeviceRepository()
        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        useCase = ManageTrustedDevicesUseCase(repo, auditRepo)
        viewModel = TrustedDevicesViewModel(
            manageTrustedDevicesUseCase = useCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )
    }

    @Test
    fun testFilterRenameRemoveAndClearAll_updatesUiStateAndFeedback() = runBlocking {
        val d1 = useCase.trustDevice(DeviceProfile("Samsung", "Galaxy S24", "fp_1"), alias = "Máy thầy")!!
        useCase.trustDevice(DeviceProfile("Google", "Pixel 9", "fp_2"))

        assertEquals(2, viewModel.uiState.value.devices.size)
        assertEquals(2, viewModel.uiState.value.filteredDevices.size)

        viewModel.onSearchQueryChange("thầy")
        assertEquals(1, viewModel.uiState.value.filteredDevices.size)
        assertEquals("fp_1", viewModel.uiState.value.filteredDevices.first().fingerprint)

        viewModel.onSearchQueryChange("")
        assertEquals(2, viewModel.uiState.value.filteredDevices.size)

        viewModel.renameDevice(d1.fingerprint, "Máy lab KMA")
        delay(50)
        assertEquals("Máy lab KMA", viewModel.uiState.value.devices.first { it.fingerprint == "fp_1" }.displayName)
        assertEquals("Đã cập nhật tên gợi nhớ", viewModel.uiState.value.feedbackMessage)
        viewModel.consumeFeedback()
        assertNull(viewModel.uiState.value.feedbackMessage)

        viewModel.removeDevice(d1.copy(alias = "Máy lab KMA"))
        delay(50)
        assertEquals(1, viewModel.uiState.value.devices.size)

        viewModel.clearAllDevices()
        delay(50)
        assertTrue(viewModel.uiState.value.devices.isEmpty())
    }
}
