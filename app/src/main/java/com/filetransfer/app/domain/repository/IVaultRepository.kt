package com.filetransfer.app.domain.repository

import com.filetransfer.app.domain.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.OutputStream

private val DefaultVaultRevisionFlow: StateFlow<Long> = MutableStateFlow(0L)

/** Local storage contract. Passwords and plaintext keys must never be persisted. */
interface IVaultRepository {
    val status: StateFlow<VaultStatus>
    val vaultRevision: StateFlow<Long>
        get() = DefaultVaultRevisionFlow
    suspend fun initialize()
    suspend fun setup(password: CharArray)
    suspend fun unlock(password: CharArray)
    fun lock()
    fun setSystemPickerInProgress(active: Boolean) {}
    suspend fun changePassword(current: CharArray, replacement: CharArray)
    suspend fun sources(): List<VaultSource>
    suspend fun files(): List<VaultFile>
    suspend fun fileSummaries(): List<VaultFileSummary>
    suspend fun sessionCounts(): Map<String, Int>
    suspend fun importFile(source: VaultSource): VaultImportResult
    suspend fun importExternalFile(input: ExternalVaultInput): VaultExternalImportResult
    suspend fun retryCleanup(id: String)
    suspend fun preparePreview(id: String): String
    suspend fun export(id: String, output: OutputStream)
    suspend fun delete(id: String)
    suspend fun reset()
}
