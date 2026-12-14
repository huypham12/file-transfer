package com.filetransfer.app.domain.usecase.device

import com.filetransfer.app.data.local.db.dao.InMemoryAuditLogDao
import com.filetransfer.app.data.repository.AuditRepositoryImpl
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.TrustedDevice
import com.filetransfer.app.domain.repository.ITrustedDeviceRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FakeTrustedDeviceRepository : ITrustedDeviceRepository {
    private val store = LinkedHashMap<String, TrustedDevice>()
    private val state = MutableStateFlow<List<TrustedDevice>>(emptyList())

    private fun emitSorted() {
        state.value = store.values.sortedWith(
            compareByDescending<TrustedDevice> { it.lastConnectedAt }
                .thenByDescending { it.trustedAt }
        )
    }

    override fun observeAll(): Flow<List<TrustedDevice>> = state.map { it }

    override suspend fun getAll(): List<TrustedDevice> = state.value

    override suspend fun getByFingerprint(fingerprint: String): TrustedDevice? =
        store[TrustedDevice.normalizeFingerprint(fingerprint)]

    override suspend fun isTrusted(fingerprint: String): Boolean =
        store.containsKey(TrustedDevice.normalizeFingerprint(fingerprint))

    override suspend fun trustDevice(device: TrustedDevice) {
        val norm = TrustedDevice.normalizeFingerprint(device.fingerprint)
        store[norm] = device.copy(fingerprint = norm)
        emitSorted()
    }

    override suspend fun updateAlias(fingerprint: String, alias: String) {
        val norm = TrustedDevice.normalizeFingerprint(fingerprint)
        store[norm]?.let {
            store[norm] = it.copy(alias = alias)
            emitSorted()
        }
    }

    override suspend fun touchLastConnected(fingerprint: String, timestamp: Long) {
        val norm = TrustedDevice.normalizeFingerprint(fingerprint)
        store[norm]?.let {
            store[norm] = it.copy(lastConnectedAt = timestamp)
            emitSorted()
        }
    }

    override suspend fun removeByFingerprint(fingerprint: String) {
        store.remove(TrustedDevice.normalizeFingerprint(fingerprint))
        emitSorted()
    }

    override suspend fun removeAll() {
        store.clear()
        emitSorted()
    }
}

class ManageTrustedDevicesUseCaseTest {

    private lateinit var repository: FakeTrustedDeviceRepository
    private lateinit var auditRepo: AuditRepositoryImpl
    private lateinit var useCase: ManageTrustedDevicesUseCase

    @Before
    fun setUp() {
        repository = FakeTrustedDeviceRepository()
        auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        useCase = ManageTrustedDevicesUseCase(repository, auditRepo)
    }

    @Test
    fun testTrustRenameTouchAndRemove_persistsAndLogsAuditEvents() = runBlocking {
        val profile = DeviceProfile(
            manufacturer = "Xiaomi",
            model = "Xiaomi 25053RT47C",
            fingerprint = "  ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789  "
        )

        val saved = useCase.trustDevice(profile, alias = "  Máy bạn An  ", sessionId = "sess_1")
        assertNotNull(saved)
        assertEquals("abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789", saved?.fingerprint)
        assertEquals("Máy bạn An", saved?.displayName)
        assertEquals("Xiaomi 25053RT47C", saved?.hardwareName)
        assertTrue(useCase.isDeviceTrusted(profile.fingerprint))

        useCase.renameDevice(profile.fingerprint, "Laptop cá nhân")
        assertEquals("Laptop cá nhân", useCase.getTrustedDevice(profile.fingerprint)?.displayName)

        useCase.recordTrustedConnection(profile, sessionId = "sess_2", logAutoApproval = true)
        val logsAfterApprove = auditRepo.getRecentLogs().first()
        assertTrue(logsAfterApprove.any { it.eventType == AuditEventType.TRUSTED_DEVICE_ADDED })
        assertTrue(logsAfterApprove.any { it.eventType == AuditEventType.SESSION_APPROVED })

        useCase.removeDevice(profile.fingerprint)
        assertFalse(useCase.isDeviceTrusted(profile.fingerprint))
        assertNull(useCase.getTrustedDevice(profile.fingerprint))

        val logsAfterRemove = auditRepo.getRecentLogs().first()
        assertTrue(logsAfterRemove.any { it.eventType == AuditEventType.TRUSTED_DEVICE_REMOVED })
    }

    @Test
    fun testClearAllAndBlankFingerprintIgnored() = runBlocking {
        assertNull(useCase.trustDevice(DeviceProfile("A", "B", "   ")))
        useCase.trustDevice(DeviceProfile("Samsung", "S24", "fp_one"))
        useCase.trustDevice(DeviceProfile("Google", "Pixel 9", "fp_two"))
        assertEquals(2, useCase.getAllTrustedDevices().size)

        useCase.clearAllDevices()
        assertTrue(useCase.getAllTrustedDevices().isEmpty())
    }
}
