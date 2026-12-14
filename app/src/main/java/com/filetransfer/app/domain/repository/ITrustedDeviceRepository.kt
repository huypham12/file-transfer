package com.filetransfer.app.domain.repository

import com.filetransfer.app.domain.model.TrustedDevice
import kotlinx.coroutines.flow.Flow

/**
 * Hợp đồng lưu trữ danh sách thiết bị nhận tin cậy phía Người gửi.
 */
interface ITrustedDeviceRepository {
    fun observeAll(): Flow<List<TrustedDevice>>
    suspend fun getAll(): List<TrustedDevice>
    suspend fun getByFingerprint(fingerprint: String): TrustedDevice?
    suspend fun isTrusted(fingerprint: String): Boolean
    suspend fun trustDevice(device: TrustedDevice)
    suspend fun updateAlias(fingerprint: String, alias: String)
    suspend fun touchLastConnected(fingerprint: String, timestamp: Long = System.currentTimeMillis())
    suspend fun removeByFingerprint(fingerprint: String)
    suspend fun removeAll()
}
