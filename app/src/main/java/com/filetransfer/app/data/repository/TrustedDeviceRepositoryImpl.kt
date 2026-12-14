package com.filetransfer.app.data.repository

import com.filetransfer.app.data.local.db.dao.TrustedDeviceDao
import com.filetransfer.app.data.local.db.mapper.toDomain
import com.filetransfer.app.data.local.db.mapper.toEntity
import com.filetransfer.app.domain.model.TrustedDevice
import com.filetransfer.app.domain.repository.ITrustedDeviceRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Triển khai lưu trữ danh sách Thiết bị Tin cậy thông qua Room + SQLCipher.
 */
class TrustedDeviceRepositoryImpl(
    private val trustedDeviceDao: TrustedDeviceDao
) : ITrustedDeviceRepository {

    override fun observeAll(): Flow<List<TrustedDevice>> =
        trustedDeviceDao.observeAll().map { entities -> entities.map { it.toDomain() } }

    override suspend fun getAll(): List<TrustedDevice> =
        trustedDeviceDao.getAll().map { it.toDomain() }

    override suspend fun getByFingerprint(fingerprint: String): TrustedDevice? =
        trustedDeviceDao.getByFingerprint(TrustedDevice.normalizeFingerprint(fingerprint))?.toDomain()

    override suspend fun isTrusted(fingerprint: String): Boolean =
        trustedDeviceDao.countByFingerprint(TrustedDevice.normalizeFingerprint(fingerprint)) > 0

    override suspend fun trustDevice(device: TrustedDevice) {
        trustedDeviceDao.upsert(device.toEntity())
    }

    override suspend fun updateAlias(fingerprint: String, alias: String) {
        trustedDeviceDao.updateAlias(TrustedDevice.normalizeFingerprint(fingerprint), alias)
    }

    override suspend fun touchLastConnected(fingerprint: String, timestamp: Long) {
        trustedDeviceDao.updateLastConnectedAt(TrustedDevice.normalizeFingerprint(fingerprint), timestamp)
    }

    override suspend fun removeByFingerprint(fingerprint: String) {
        trustedDeviceDao.deleteByFingerprint(TrustedDevice.normalizeFingerprint(fingerprint))
    }

    override suspend fun removeAll() {
        trustedDeviceDao.deleteAll()
    }
}
