package com.filetransfer.app.domain.usecase.platform

import com.filetransfer.app.domain.model.ExternalVaultInput
import com.filetransfer.app.domain.model.VaultExternalImportResult
import com.filetransfer.app.domain.model.VaultImportResult
import com.filetransfer.app.domain.model.VaultSource
import com.filetransfer.app.domain.repository.IVaultRepository
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Sequential imports bound peak disk usage to one file and report partial success. */
class ManageVaultUseCase(private val repository: IVaultRepository) {
    suspend fun importFiles(sources: List<VaultSource>, onResult: (VaultImportResult) -> Unit) {
        require(sources.isNotEmpty())
        for (source in sources.distinctBy { it.path }) {
            currentCoroutineContext().ensureActive()
            check(repository.status.value.unlocked) { "Kho bảo mật đã khóa" }
            onResult(repository.importFile(source))
        }
    }

    suspend fun importExternalFiles(inputs: List<ExternalVaultInput>, onResult: (VaultExternalImportResult) -> Unit) {
        require(inputs.isNotEmpty())
        for (input in inputs) {
            currentCoroutineContext().ensureActive()
            check(repository.status.value.unlocked) { "Kho bảo mật đã khóa" }
            onResult(repository.importExternalFile(input))
        }
    }
}
