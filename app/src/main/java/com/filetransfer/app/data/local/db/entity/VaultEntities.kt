package com.filetransfer.app.data.local.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Index

@Entity(tableName = "vault_config")
data class VaultConfigEntity(
    @PrimaryKey val id: Int = 1,
    val version: Int = 1,
    val salt: ByteArray,
    val iterations: Int,
    val wrappedMaster: ByteArray
)

// No cascading session foreign key: deleting history must not delete the user's vault.
@Entity(tableName = "vault_files", indices = [Index(value = ["sourcePath"])])
data class VaultFileEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val sourcePath: String,
    val relativePath: String,
    val size: Long,
    val sourceModifiedAt: Long,
    val sha256: String,
    val wrappedKeyset: ByteArray,
    val state: String,
    val createdAt: Long,
    val formatVersion: Int = 1
)
