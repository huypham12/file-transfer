package com.filetransfer.app.domain.model

import java.io.InputStream

enum class VaultFileState { IMPORTING, VERIFIED, CLEANUP_PENDING, READY, DELETING }

enum class VaultLockReason { NONE, USER_EXPLICIT, BACKGROUND_OR_SCREEN_OFF }

data class VaultFile(
    val id: String,
    val sessionId: String,
    val relativePath: String,
    val size: Long,
    val state: VaultFileState,
    val isExternal: Boolean = false,
    val createdAt: Long = 0L
)

data class VaultFileSummary(
    val id: String,
    val sessionId: String,
    val relativePath: String,
    val sourcePath: String,
    val size: Long,
    val state: VaultFileState,
    val isExternal: Boolean = false
)

data class VaultSource(val sessionId: String, val path: String, val relativePath: String, val size: Long)
data class VaultImportResult(val source: VaultSource, val success: Boolean, val message: String)
data class ExternalVaultInput(val displayName: String, val size: Long, val openInput: () -> InputStream?)
data class VaultExternalImportResult(val displayName: String, val success: Boolean, val message: String)
data class VaultStatus(
    val configured: Boolean = false,
    val unlocked: Boolean = false,
    val lockReason: VaultLockReason = VaultLockReason.NONE
)
