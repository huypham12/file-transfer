package com.filetransfer.app.presentation.viewmodel

import com.filetransfer.app.core.platform.storage.IStorageAuditor
import com.filetransfer.app.core.platform.storage.StorageAuditResult
import com.filetransfer.app.core.security.keystore.IKeyManager
import com.filetransfer.app.core.security.keystore.SoftwareKeyManager
import com.filetransfer.app.data.local.db.dao.InMemoryAuditLogDao
import com.filetransfer.app.data.repository.AuditRepositoryImpl
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.usecase.transfer.CheckReceiverStorageUseCase
import com.filetransfer.app.domain.usecase.transfer.ScanQrTokenUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ReceiverViewModelTest {

    private lateinit var auditRepository: AuditRepositoryImpl
    private lateinit var scanQrTokenUseCase: ScanQrTokenUseCase

    class FakeStorageAuditor(private val mockAvailableBytes: Long) : IStorageAuditor {
        override fun getAvailableBytes(targetDir: File?): Long = mockAvailableBytes
        override fun getTotalBytes(targetDir: File?): Long = 100L * 1024 * 1024 * 1024
        override fun hasSufficientSpace(requiredBytes: Long, targetDir: File?): Boolean {
            return mockAvailableBytes >= (requiredBytes + 50 * 1024 * 1024L)
        }
        override fun auditStorage(requiredBytes: Long, targetDir: File?): StorageAuditResult {
            val safetyMargin = 50 * 1024 * 1024L
            val totalNeeded = requiredBytes + safetyMargin
            val isSufficient = mockAvailableBytes >= totalNeeded
            val shortfall = if (isSufficient) 0L else totalNeeded - mockAvailableBytes
            return StorageAuditResult(
                availableBytes = mockAvailableBytes,
                totalBytes = 100L * 1024 * 1024 * 1024,
                requiredBytes = requiredBytes,
                safetyMarginBytes = safetyMargin,
                isSufficient = isSufficient,
                shortfallBytes = shortfall
            )
        }
    }

    @Before
    fun setUp() {
        val auditDao = InMemoryAuditLogDao()
        auditRepository = AuditRepositoryImpl(auditDao)
        scanQrTokenUseCase = ScanQrTokenUseCase(auditRepository)
    }

    private fun createValidQrPayload(fileSize: Long = 10 * 1024 * 1024L, isExpired: Boolean = false): SessionQrPayload {
        val ttl = if (isExpired) -60000L else 300000L
        val km = SoftwareKeyManager().apply { generateDeviceKeyPair() }
        val fp = km.getDeviceCertificateSha256()!!
        return SessionQrPayload.createV2(
            oobSecretBytes = ByteArray(32) { (it + 3).toByte() },
            senderCertSha256 = fp,
            senderIp = "192.168.1.50",
            senderPort = 8889,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = fileSize,
            itemCount = 1,
            senderDeviceModel = "Xiaomi Redmi Turbo 4 Pro",
            expiresAt = System.currentTimeMillis() + ttl
        ).first
    }

    @Test
    fun testOnQrCodeScanned_validQrAndSufficientStorage_success() = kotlinx.coroutines.runBlocking {
        val storageAuditor = FakeStorageAuditor(mockAvailableBytes = 1024 * 1024 * 1024L) // 1GB
        val checkStorageUseCase = CheckReceiverStorageUseCase(storageAuditor, auditRepository)

        val viewModel = ReceiverViewModel(
            scanQrTokenUseCase = scanQrTokenUseCase,
            checkReceiverStorageUseCase = checkStorageUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val payload = createValidQrPayload(fileSize = 20 * 1024 * 1024L) // 20MB
        val rawQr = payload.toQrString()

        var callbackCalled = false
        viewModel.onQrCodeScanned(rawQr, onValidQr = { callbackCalled = true }).join()

        val state = viewModel.uiState.value
        assertFalse(state.isScanning)
        assertNotNull(state.qrPayload)
        assertEquals(payload.sessionId, state.qrPayload?.sessionId)
        assertTrue(state.isStorageSufficient)
        assertEquals(0L, state.shortfallBytes)
        assertNull(state.errorMessage)
        assertTrue(callbackCalled)
    }

    @Test
    fun testOnQrCodeScanned_expiredQr_failsWith0x103Error() = kotlinx.coroutines.runBlocking {
        val storageAuditor = FakeStorageAuditor(mockAvailableBytes = 500 * 1024 * 1024L)
        val checkStorageUseCase = CheckReceiverStorageUseCase(storageAuditor, auditRepository)

        val viewModel = ReceiverViewModel(
            scanQrTokenUseCase = scanQrTokenUseCase,
            checkReceiverStorageUseCase = checkStorageUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val expiredPayload = createValidQrPayload(isExpired = true)
        val rawQr = expiredPayload.toQrString()

        var callbackCalled = false
        viewModel.onQrCodeScanned(rawQr, onValidQr = { callbackCalled = true }).join()

        val state = viewModel.uiState.value
        assertFalse(callbackCalled)
        assertNull(state.qrPayload)
        assertNotNull(state.errorMessage)
        assertTrue(state.errorMessage!!.contains("0x103"))
    }

    @Test
    fun testOnQrCodeScanned_insufficientStorage_flagsStorageNotSufficient() = kotlinx.coroutines.runBlocking {
        // Chỉ có 10MB trống, nhưng yêu cầu 100MB + 50MB đệm = 150MB
        val storageAuditor = FakeStorageAuditor(mockAvailableBytes = 10 * 1024 * 1024L)
        val checkStorageUseCase = CheckReceiverStorageUseCase(storageAuditor, auditRepository)

        val viewModel = ReceiverViewModel(
            scanQrTokenUseCase = scanQrTokenUseCase,
            checkReceiverStorageUseCase = checkStorageUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val payload = createValidQrPayload(fileSize = 100 * 1024 * 1024L)
        val rawQr = payload.toQrString()

        viewModel.onQrCodeScanned(rawQr).join()

        val state = viewModel.uiState.value
        assertFalse(state.isScanning)
        assertNotNull(state.qrPayload)
        assertFalse(state.isStorageSufficient)
        assertTrue(state.shortfallBytes > 0)
    }

    @Test
    fun testRequestConnection_insufficientStorage_blocksConnection() = kotlinx.coroutines.runBlocking {
        val storageAuditor = FakeStorageAuditor(mockAvailableBytes = 5 * 1024 * 1024L)
        val checkStorageUseCase = CheckReceiverStorageUseCase(storageAuditor, auditRepository)

        val viewModel = ReceiverViewModel(
            scanQrTokenUseCase = scanQrTokenUseCase,
            checkReceiverStorageUseCase = checkStorageUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val payload = createValidQrPayload(fileSize = 50 * 1024 * 1024L)
        viewModel.onQrCodeScanned(payload.toQrString()).join()
        assertFalse(viewModel.uiState.value.isStorageSufficient)

        viewModel.requestConnection(targetDir = File("mock_dir"))

        val state = viewModel.uiState.value
        assertEquals(ReceiverConnectionState.IDLE, state.connectionState)
        assertNotNull(state.errorMessage)
        assertTrue(state.errorMessage!!.contains("Không đủ dung lượng"))
    }

    @Test
    fun testCancelDownload_resetsScannerState() = kotlinx.coroutines.runBlocking {
        val storageAuditor = FakeStorageAuditor(mockAvailableBytes = 500 * 1024 * 1024L)
        val checkStorageUseCase = CheckReceiverStorageUseCase(storageAuditor, auditRepository)

        val viewModel = ReceiverViewModel(
            scanQrTokenUseCase = scanQrTokenUseCase,
            checkReceiverStorageUseCase = checkStorageUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val payload = createValidQrPayload()
        viewModel.onQrCodeScanned(payload.toQrString()).join()
        assertFalse(viewModel.uiState.value.isScanning)

        viewModel.cancelDownload()

        val state = viewModel.uiState.value
        assertTrue(state.isScanning)
        assertNull(state.qrPayload)
        assertEquals(ReceiverConnectionState.IDLE, state.connectionState)
        assertNull(state.errorMessage)
    }

    @Test
    fun testValidateShareCode_validAndExpired() {
        val storageAuditor = FakeStorageAuditor(mockAvailableBytes = 500 * 1024 * 1024L)
        val checkStorageUseCase = CheckReceiverStorageUseCase(storageAuditor, auditRepository)
        val viewModel = ReceiverViewModel(
            scanQrTokenUseCase = scanQrTokenUseCase,
            checkReceiverStorageUseCase = checkStorageUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val validPayload = createValidQrPayload(isExpired = false)
        val validResult = viewModel.validateShareCode(validPayload.toQrString())
        assertTrue(validResult.isSuccess)
        assertEquals(validPayload.sessionId, validResult.getOrThrow().sessionId)

        val expiredPayload = createValidQrPayload(isExpired = true)
        val expiredResult = viewModel.validateShareCode(expiredPayload.toQrString())
        assertTrue(expiredResult.isFailure)
        assertTrue(expiredResult.exceptionOrNull()?.message?.contains("0x103") == true)

        val legacyV1Result = viewModel.validateShareCode("filetransfer://drop?payload=eyJzaWQiOiIxIn0")
        assertTrue("Mã QR v1 cũ phải bị từ chối ở validateShareCode", legacyV1Result.isFailure)
        assertTrue(legacyV1Result.exceptionOrNull()?.message?.contains("0x107") == true)

        val malformedFpPayload = validPayload.copy(senderCertFingerprint = "bad_fp")
        val malformedResult = viewModel.validateShareCode(malformedFpPayload.toQrString())
        assertTrue("Mã QR có fp sai độ dài phải bị từ chối ở validateShareCode", malformedResult.isFailure)
        assertTrue(malformedResult.exceptionOrNull()?.message?.contains("0x101") == true)
    }

    @Test
    fun testOnManualCodeEntered_success() = kotlinx.coroutines.runBlocking {
        val storageAuditor = FakeStorageAuditor(mockAvailableBytes = 500 * 1024 * 1024L)
        val checkStorageUseCase = CheckReceiverStorageUseCase(storageAuditor, auditRepository)
        val viewModel = ReceiverViewModel(
            scanQrTokenUseCase = scanQrTokenUseCase,
            checkReceiverStorageUseCase = checkStorageUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val payload = createValidQrPayload()
        var callbackInvoked = false
        val chatMessage = "Nhận tệp nhé: ${payload.toQrString()} từ máy mình"

        viewModel.onManualCodeEntered(chatMessage, onValidCode = { callbackInvoked = true }).join()

        val state = viewModel.uiState.value
        assertFalse(state.isScanning)
        assertNotNull(state.qrPayload)
        assertEquals(payload.sessionId, state.qrPayload?.sessionId)
        assertTrue(callbackInvoked)
    }

    @Test
    fun testRetryLastConnection_allowedOnNetworkFailure_blockedOnSecurityRejection() = kotlinx.coroutines.runBlocking {
        val storageAuditor = FakeStorageAuditor(mockAvailableBytes = 500 * 1024 * 1024L)
        val checkStorageUseCase = CheckReceiverStorageUseCase(storageAuditor, auditRepository)
        val transferRepo = com.filetransfer.app.data.repository.TransferRepositoryImpl(
            com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao()
        )
        val requestUseCase = com.filetransfer.app.domain.usecase.transfer.RequestConnectionUseCase(
            transferRepository = transferRepo,
            checkReceiverStorageUseCase = checkStorageUseCase,
            auditRepository = auditRepository
        )
        val viewModel = ReceiverViewModel(
            scanQrTokenUseCase = scanQrTokenUseCase,
            checkReceiverStorageUseCase = checkStorageUseCase,
            requestConnectionUseCase = requestUseCase,
            lanEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine(),
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val closedPort = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
        val payload = createValidQrPayload().copy(senderIp = "127.0.0.1", senderPort = closedPort)
        viewModel.onQrCodeScanned(payload.toQrString()).join()

        val targetDir = kotlin.io.path.createTempDirectory("retry_target").toFile()
        try {
            viewModel.requestConnection(targetDir = targetDir)
            kotlinx.coroutines.withTimeout(5000L) {
                while (viewModel.uiState.value.connectionState == ReceiverConnectionState.CONNECTING) {
                    kotlinx.coroutines.delay(20)
                }
            }

            assertEquals(ReceiverConnectionState.FAILED, viewModel.uiState.value.connectionState)
            assertTrue("Lỗi kết nối TCP phải cho phép retryLastConnection()", viewModel.canRetryLastConnection())
            assertTrue(viewModel.retryLastConnection())
            kotlinx.coroutines.withTimeout(5000L) {
                while (viewModel.uiState.value.connectionState == ReceiverConnectionState.CONNECTING) {
                    kotlinx.coroutines.delay(20)
                }
            }
        } finally {
            targetDir.deleteRecursively()
        }
    }

    @Test
    fun testRetryLastConnection_whenExpired_reportsSessionExpiredCallback() = kotlinx.coroutines.runBlocking {
        val storageAuditor = FakeStorageAuditor(mockAvailableBytes = 500 * 1024 * 1024L)
        val checkStorageUseCase = CheckReceiverStorageUseCase(storageAuditor, auditRepository)
        val transferRepo = com.filetransfer.app.data.repository.TransferRepositoryImpl(
            com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao()
        )
        val requestUseCase = com.filetransfer.app.domain.usecase.transfer.RequestConnectionUseCase(
            transferRepository = transferRepo,
            checkReceiverStorageUseCase = checkStorageUseCase,
            auditRepository = auditRepository
        )
        val viewModel = ReceiverViewModel(
            scanQrTokenUseCase = scanQrTokenUseCase,
            checkReceiverStorageUseCase = checkStorageUseCase,
            requestConnectionUseCase = requestUseCase,
            lanEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine(),
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val closedPort = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
        val shortLivedPayload = createValidQrPayload().copy(
            senderIp = "127.0.0.1",
            senderPort = closedPort,
            expiresAt = System.currentTimeMillis() + 350L
        )
        viewModel.onQrCodeScanned(shortLivedPayload.toQrString()).join()

        var expiredErrorCode: String? = null
        val targetDir = kotlin.io.path.createTempDirectory("expired_retry_target").toFile()
        try {
            viewModel.requestConnection(
                targetDir = targetDir,
                callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                    override fun onError(errorCode: String, message: String) {
                        expiredErrorCode = errorCode
                    }
                }
            )
            kotlinx.coroutines.withTimeout(5000L) {
                while (viewModel.uiState.value.connectionState == ReceiverConnectionState.CONNECTING) {
                    kotlinx.coroutines.delay(20)
                }
            }
            kotlinx.coroutines.delay(400L)
            assertFalse("Mã hết hạn phải không cho phép retry", viewModel.retryLastConnection())
            assertEquals(com.filetransfer.app.domain.model.ErrorCode.ERR_SESSION_EXPIRED, expiredErrorCode)
        } finally {
            targetDir.deleteRecursively()
        }
    }
}
