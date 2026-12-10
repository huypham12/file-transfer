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
    val sources: List<VaultSource> = emptyList(),
    val files: List<VaultFile> = emptyList(),
    val feedback: String? = null,
    val progress: Int = 0,
    val total: Int = 0
)

class VaultViewModel(private val repository: IVaultRepository) : ViewModel() {
    val status = repository.status
    private val _ui = MutableStateFlow(VaultUiState())
    val ui = _ui.asStateFlow()
    private var task: Job? = null
    private val manage = ManageVaultUseCase(repository)

    init {
        refresh()
        viewModelScope.launch {
            status.collect { state ->
                if (!state.unlocked) _ui.update { it.copy(files = emptyList(), sources = emptyList()) }
            }
        }
    }

    private fun runAction(block: suspend () -> Unit) {
        if (_ui.value.busy) return
        task = viewModelScope.launch {
            _ui.update { it.copy(busy = true, feedback = null) }
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _ui.update { it.copy(feedback = e.message ?: "Không thể thực hiện thao tác kho bảo mật") } }
            finally {
                try { withContext(NonCancellable) { reload() } } catch (_: Exception) { }
                _ui.update { it.copy(busy = false) }
            }
        }
    }

    private suspend fun reload() {
        val sources = if (status.value.unlocked) repository.sources() else emptyList()
        val files = repository.files()
        _ui.update { it.copy(sources = sources, files = files) }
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
    fun lock() { repository.lock(); _ui.update { it.copy(files = emptyList(), sources = emptyList()) } }
    fun changePassword(old: CharArray, replacement: CharArray, onSuccess: () -> Unit = {}) {
        if (_ui.value.busy) {
            old.fill('\u0000')
            replacement.fill('\u0000')
            return
        }
        runAction {
            try {
                repository.changePassword(old, replacement)
                _ui.update { it.copy(feedback = "Đã đổi mật khẩu") }
                onSuccess()
            } finally {
                old.fill('\u0000')
                replacement.fill('\u0000')
            }
        }
    }

    fun reportFeedback(message: String) {
        _ui.update { it.copy(feedback = message) }
    }
    fun importFiles(sources: List<VaultSource>) = runAction {
        _ui.update { it.copy(total = sources.size, progress = 0) }
        val failures = mutableListOf<String>()
        var success = 0
        manage.importFiles(sources) { result ->
            if (result.success) success++ else failures.add("${result.source.relativePath}: ${result.message}")
            _ui.update { it.copy(progress = it.progress + 1) }
        }
        _ui.update { it.copy(feedback = "Đã chuyển $success/${sources.size} tệp." + if (failures.isEmpty()) "" else "\n" + failures.joinToString("\n")) }
    }
    fun cancel() { task?.cancel() }
    fun retry(id: String) = runAction { repository.retryCleanup(id) }
    fun delete(id: String) = runAction { repository.delete(id) }
    fun reset() = runAction { repository.reset() }
    fun preview(id: String, onReady: (String) -> Unit) = runAction {
        val path = repository.preparePreview(id)
        check(status.value.unlocked) { "Kho bảo mật đã khóa" }
        onReady(path)
    }
    fun export(id: String, createOutput: () -> OutputStream, rollback: () -> Boolean, onSuccess: () -> Unit) = runAction {
        try {
            createOutput().use { repository.export(id, it) }
            onSuccess()
            _ui.update { it.copy(feedback = "Đã xuất bản không mã hóa. Bản xuất không còn được Vault bảo vệ.") }
        } catch (e: Exception) {
            withContext(NonCancellable) {
                val cleaned = withContext(Dispatchers.IO) { rollback() }
                if (!cleaned) _ui.update { it.copy(feedback = "Xuất thất bại; chưa xóa được bản xuất dở. Hãy xóa tại nơi đã chọn.") }
                else _ui.update { it.copy(feedback = "Xuất thất bại hoặc đã bị khóa; đã dọn bản xuất dở.") }
            }
            if (e is CancellationException) throw e
        }
    }
    override fun onCleared() { repository.lock(); super.onCleared() }
}
