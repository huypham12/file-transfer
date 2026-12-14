package com.filetransfer.app.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.filetransfer.app.data.local.db.entity.TrustedDeviceEntity
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object quản lý bảng thiết bị tin cậy (`trusted_devices`).
 */
@Dao
interface TrustedDeviceDao {
    @Query("SELECT * FROM trusted_devices ORDER BY last_connected_at DESC, trusted_at DESC")
    fun observeAll(): Flow<List<TrustedDeviceEntity>>

    @Query("SELECT * FROM trusted_devices ORDER BY last_connected_at DESC, trusted_at DESC")
    suspend fun getAll(): List<TrustedDeviceEntity>

    @Query("SELECT * FROM trusted_devices WHERE fingerprint = :fingerprint LIMIT 1")
    suspend fun getByFingerprint(fingerprint: String): TrustedDeviceEntity?

    @Query("SELECT COUNT(*) FROM trusted_devices WHERE fingerprint = :fingerprint")
    suspend fun countByFingerprint(fingerprint: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TrustedDeviceEntity): Long

    @Query("UPDATE trusted_devices SET alias = :alias WHERE fingerprint = :fingerprint")
    suspend fun updateAlias(fingerprint: String, alias: String): Int

    @Query("UPDATE trusted_devices SET last_connected_at = :timestamp WHERE fingerprint = :fingerprint")
    suspend fun updateLastConnectedAt(fingerprint: String, timestamp: Long): Int

    @Query("DELETE FROM trusted_devices WHERE fingerprint = :fingerprint")
    suspend fun deleteByFingerprint(fingerprint: String): Int

    @Query("DELETE FROM trusted_devices")
    suspend fun deleteAll(): Int
}
