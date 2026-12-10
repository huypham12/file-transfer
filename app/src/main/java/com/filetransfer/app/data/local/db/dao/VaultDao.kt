package com.filetransfer.app.data.local.db.dao

import androidx.room.*
import com.filetransfer.app.data.local.db.entity.VaultConfigEntity
import com.filetransfer.app.data.local.db.entity.VaultFileEntity

@Dao
interface VaultDao {
    @Query("SELECT * FROM vault_config WHERE id = 1")
    suspend fun config(): VaultConfigEntity?
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveConfig(config: VaultConfigEntity): Long
    @Query("SELECT * FROM vault_files ORDER BY createdAt DESC")
    suspend fun files(): List<VaultFileEntity>
    @Query("SELECT * FROM vault_files WHERE id = :id")
    suspend fun file(id: String): VaultFileEntity?
    @Insert
    suspend fun insert(file: VaultFileEntity): Long
    @Update
    suspend fun update(file: VaultFileEntity): Int
    @Query("DELETE FROM vault_files WHERE id = :id")
    suspend fun delete(id: String): Int
    @Query("DELETE FROM vault_config")
    suspend fun clearConfig(): Int
}
