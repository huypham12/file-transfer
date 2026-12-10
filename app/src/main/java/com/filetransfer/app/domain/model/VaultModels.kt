package com.filetransfer.app.domain.model

enum class VaultFileState { IMPORTING, VERIFIED, CLEANUP_PENDING, READY, DELETING }

data class VaultFile(
    val id: String,
    val sessionId: String,
    val relativePath: String,
    val size: Long,
    val state: VaultFileState
)

data class VaultSource(val sessionId: String, val path: String, val relativePath: String, val size: Long)
data class VaultImportResult(val source: VaultSource, val success: Boolean, val message: String)
data class VaultStatus(val configured: Boolean = false, val unlocked: Boolean = false)
