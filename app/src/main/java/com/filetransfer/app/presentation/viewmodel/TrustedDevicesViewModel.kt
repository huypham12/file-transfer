package com.filetransfer.app.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.filetransfer.app.domain.model.TrustedDevice
import com.filetransfer.app.domain.usecase.device.ManageTrustedDevicesUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * ViewModel quản lý danh sách Thiết bị Tin cậy (tìm kiếm, đổi tên gợi nhớ, gỡ bỏ).
 */
class TrustedDevicesViewModel(
    private val manageTrustedDevicesUseCase: ManageTrustedDevicesUseCase,
    private val customScope: CoroutineScope? = null
) : ViewModel() {

    private val scope: CoroutineScope get() = customScope ?: viewModelScope

    private val _uiState = MutableStateFlow(TrustedDevicesUiState())
    val uiState: StateFlow<TrustedDevicesUiState> = _uiState.asStateFlow()

    private var observeJob: Job? = null

    init {
        loadDevices()
    }

    fun loadDevices() {
        observeJob?.cancel()
        observeJob = scope.launch {
            _uiState.update { it.copy(isLoading = true) }
            manageTrustedDevicesUseCase.observeTrustedDevices().collect { list ->
                _uiState.update { current ->
                    current.copy(
                        devices = list,
                        filteredDevices = applyFilter(list, current.searchQuery),
                        isLoading = false
                    )
                }
            }
        }
    }

    fun onSearchQueryChange(query: String) {
        _uiState.update { current ->
            current.copy(
                searchQuery = query,
                filteredDevices = applyFilter(current.devices, query)
            )
        }
    }

    fun renameDevice(fingerprint: String, newAlias: String) {
        scope.launch(Dispatchers.IO) {
            manageTrustedDevicesUseCase.renameDevice(fingerprint, newAlias)
            val feedback = if (newAlias.trim().isBlank()) {
                "Đã khôi phục tên thiết bị mặc định"
            } else {
                "Đã cập nhật tên gợi nhớ"
            }
            _uiState.update { it.copy(feedbackMessage = feedback) }
        }
    }

    fun removeDevice(device: TrustedDevice) {
        scope.launch(Dispatchers.IO) {
            manageTrustedDevicesUseCase.removeDevice(
                fingerprint = device.fingerprint,
                displayName = device.displayName
            )
            _uiState.update { it.copy(feedbackMessage = "Đã gỡ ${device.displayName} khỏi thiết bị tin cậy") }
        }
    }

    fun clearAllDevices() {
        scope.launch(Dispatchers.IO) {
            manageTrustedDevicesUseCase.clearAllDevices()
            _uiState.update { it.copy(feedbackMessage = "Đã xóa toàn bộ danh sách thiết bị tin cậy") }
        }
    }

    fun consumeFeedback() {
        _uiState.update { it.copy(feedbackMessage = null) }
    }

    companion object {
        internal fun applyFilter(devices: List<TrustedDevice>, query: String): List<TrustedDevice> {
            val cleanQuery = query.trim()
            if (cleanQuery.isBlank()) return devices
            return devices.filter { device ->
                device.displayName.contains(cleanQuery, ignoreCase = true) ||
                    device.hardwareName.contains(cleanQuery, ignoreCase = true) ||
                    device.alias.contains(cleanQuery, ignoreCase = true) ||
                    device.deviceModel.contains(cleanQuery, ignoreCase = true) ||
                    device.manufacturer.contains(cleanQuery, ignoreCase = true)
            }
        }
    }
}
