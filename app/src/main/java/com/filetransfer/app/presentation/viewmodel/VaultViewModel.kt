package com.filetransfer.app.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.filetransfer.app.domain.model.*
import com.filetransfer.app.domain.repository.IVaultRepository
import com.filetransfer.app.domain.usecase.platform.ManageVaultUseCase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.OutputStream

data class VaultUiState(
    val busy: Boolean = false,
    val sourcesLoaded: Boolean = false,
    val sources: List<VaultSource> = emptyList(),
    val files: List<VaultFile> = emptyList(),
    val sessionCounts: Map<String, Int> = emptyMap(),
    val sessionFiles: Map<String, List<VaultFileSummary>> = emptyMap(),
    val autoLockNotice: String? = null,
    val feedback: String? = null,
    val isErrorFeedback: Boolean = false,
    val progress: Int = 0,
    val total: Int = 0
)

class VaultViewModel(
    private val repository: IVaultRepository,
    private val customScope: CoroutineScope? = null
) : ViewModel() {
    private val scope: CoroutineScope get() = customScope ?: viewModelScope
    val status = repository.status
    private val _ui = MutableStateFlow(VaultUiState())
    val ui = _ui.asStateFlow()
    private var task: Job? = null
    private val manage = ManageVaultUseCase(repository)

    init {
        refresh()
        scope.launch {
            var wasUnlocked = status.value.unlocked
            status.collect { state ->
                if (!state.unlocked) {
                    val notice = if (wasUnlocked && state.lockReason == VaultLockReason.BACKGROUND_OR_SCREEN_OFF) {
                        "Kho đã tự khóa để bảo vệ tệp khi bạn rời ứng dụng. Nhập mã PIN 6 số để tiếp tục."
                    } else null
                    _ui.update {
                        it.copy(
                            sourcesLoaded = false,
                            files = emptyList(),
                            sources = emptyList(),
                            autoLockNotice = notice ?: it.autoLockNotice
                        )
                    }
                } else {
                    _ui.update { it.copy(autoLockNotice = null) }
                }
                wasUnlocked = state.unlocked
            }
        }
    }

    private fun runAction(block: suspend () -> Unit) {
        if (_ui.value.busy) return
        task = scope.launch {
            _ui.update { it.copy(busy = true, feedback = null, isErrorFeedback = false) }
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                _ui.update {
                    it.copy(
                        feedback = e.message ?: "Không thể thực hiện thao tác kho bảo mật",
                        isErrorFeedback = true
                    )
                }
            }
            finally {
                try {
                    withContext(NonCancellable) { reload() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    com.filetransfer.app.core.security.sanitizer.SafeLogger.e(
                        "VaultViewModel",
                        "Lỗi tải lại dữ liệu Kho bảo mật",
                        e
                    )
                    _ui.update {
                        it.copy(
                            sourcesLoaded = true,
                            feedback = it.feedback ?: (e.message ?: "Không thể tải danh sách tệp trong Kho bảo mật"),
                            isErrorFeedback = true
                        )
                    }
                } finally {
                    _ui.update { it.copy(busy = false) }
                }
            }
        }
    }

    private suspend fun reload() {
        val unlocked = status.value.unlocked
        val sources = if (unlocked) repository.sources() else emptyList()
        val files = repository.files()
        val summaries = runCatching { repository.fileSummaries() }
            .onFailure {
                com.filetransfer.app.core.security.sanitizer.SafeLogger.w(
                    "VaultViewModel",
                    "Không tải được tóm tắt tệp kho: ${it.message}"
                )
            }
            .getOrElse { emptyList() }
        val groupedSummaries = summaries.filter { !it.isExternal }.groupBy { it.sessionId }
        val counts = runCatching { repository.sessionCounts() }
            .onFailure {
                com.filetransfer.app.core.security.sanitizer.SafeLogger.w(
                    "VaultViewModel",
                    "Không tải được bộ đếm phiên kho: ${it.message}"
                )
            }
            .getOrElse { emptyMap() }
        _ui.update {
            it.copy(
                sources = sources,
                sourcesLoaded = unlocked,
                files = files,
                sessionCounts = counts,
                sessionFiles = groupedSummaries
            )
        }
    }

    fun refresh() = runAction { repository.initialize(); reload() }
    fun setup(password: CharArray) {
        if (_ui.value.busy) { password.fill('\u0000'); return }
        runAction { try { repository.setup(password) } finally { password.fill('\u0000') } }
    }
    fun unlock(password: CharArray) {
        if (_ui.value.busy) { password.fill('\u0000'); return }
        runAction { try { repository.unlock(password) } finally { password.fill('\u0000') } }
    }
    fun lock() {
        repository.lock()
        _ui.update { it.copy(sourcesLoaded = false, files = emptyList(), sources = emptyList(), autoLockNotice = null) }
    }

    fun onSystemPickerLaunched() {
        repository.setSystemPickerInProgress(true)
    }

    fun onSystemPickerFinished() {
        repository.setSystemPickerInProgress(false)
    }

    fun dismissAutoLockNotice() {
        _ui.update { it.copy(autoLockNotice = null) }
    }
    fun changePassword(old: CharArray, replacement: CharArray, onSuccess: () -> Unit = {}) {
        if (_ui.value.busy) {
            old.fill('\u0000')
            replacement.fill('\u0000')
            return
        }
        runAction {
            try {
                repository.changePassword(old, replacement)
                _ui.update { it.copy(feedback = "Đã đổi mã PIN thành công", isErrorFeedback = false) }
                onSuccess()
            } finally {
                old.fill('\u0000')
                replacement.fill('\u0000')
            }
        }
    }

    fun reportFeedback(message: String, isError: Boolean = true) {
        _ui.update { it.copy(feedback = message, isErrorFeedback = isError) }
    }
    fun importFiles(sources: List<VaultSource>) {
        if (sources.isEmpty()) return
        runAction {
            _ui.update { it.copy(total = sources.size, progress = 0) }
            val failures = mutableListOf<String>()
            var success = 0
            manage.importFiles(sources) { result ->
                if (result.success) success++ else failures.add("${result.source.relativePath}: ${result.message}")
                _ui.update { it.copy(progress = it.progress + 1) }
            }
            val hasFailures = failures.isNotEmpty()
            _ui.update {
                it.copy(
                    feedback = "Đã cất $success/${sources.size} tệp vào Kho bảo mật." + if (hasFailures) "\n" + failures.joinToString("\n") else "",
                    isErrorFeedback = hasFailures && success == 0
                )
            }
        }
    }

    fun importExternalFiles(inputs: List<ExternalVaultInput>) {
        if (inputs.isEmpty()) return
        runAction {
            _ui.update { it.copy(total = inputs.size, progress = 0) }
            val failures = mutableListOf<String>()
            var success = 0
            manage.importExternalFiles(inputs) { result ->
                if (result.success) success++ else failures.add("${result.displayName}: ${result.message}")
                _ui.update { it.copy(progress = it.progress + 1) }
            }
            val hasFailures = failures.isNotEmpty()
            val message = buildString {
                append("Đã mã hóa $success/${inputs.size} tệp từ thiết bị vào Kho bảo mật.")
                if (success > 0) {
                    append("\nLưu ý: Bản gốc trên thiết bị vẫn còn, hãy tự xóa ngoài Trình quản lý tệp nếu muốn ẩn hoàn toàn.")
                }
                if (hasFailures) {
                    append("\n")
                    append(failures.joinToString("\n"))
                }
            }
            _ui.update {
                it.copy(
                    feedback = message,
                    isErrorFeedback = hasFailures && success == 0
                )
            }
        }
    }
    fun cancel() { task?.cancel() }
    fun retry(id: String) = runAction { repository.retryCleanup(id) }
    fun delete(id: String) = runAction { repository.delete(id) }
    fun reset() = runAction {
        if (!status.value.unlocked) {
            throw SecurityException("Cần mở khóa Kho bảo mật trước khi đặt lại")
        }
        repository.reset()
    }
    fun preview(id: String, onReady: (String) -> Unit) = runAction {
        val path = repository.preparePreview(id)
        check(status.value.unlocked) { "Kho bảo mật đã khóa" }
        onReady(path)
    }
    fun export(id: String, createOutput: () -> OutputStream, rollback: () -> Boolean, onSuccess: () -> Unit) = runAction {
        try {
            createOutput().use { repository.export(id, it) }
            onSuccess()
            _ui.update {
                it.copy(
                    feedback = "Đã lưu bản thường ra ngoài. Bản trong Kho bảo mật vẫn được giữ nguyên và bảo vệ.",
                    isErrorFeedback = false
                )
            }
        } catch (e: Exception) {
            withContext(NonCancellable) {
                val cleaned = withContext(Dispatchers.IO) { rollback() }
                val errMsg = if (!cleaned) {
                    "Xuất thất bại; chưa xóa được bản xuất dở. Hãy xóa tại nơi đã chọn."
                } else {
                    "Xuất thất bại hoặc Kho vừa bị khóa; đã dọn bản xuất dở."
                }
                _ui.update { it.copy(feedback = errMsg, isErrorFeedback = true) }
            }
            if (e is CancellationException) throw e
        }
    }
    override fun onCleared() { repository.lock(); super.onCleared() }
}
