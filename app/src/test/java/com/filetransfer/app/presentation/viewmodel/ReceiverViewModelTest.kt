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
import kotlinx.coroutines.launch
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

    @Test
    fun testRetryLastConnection_whenExpiredAfterAlreadyJoining_allowsResumeAndCompletes() = kotlinx.coroutines.runBlocking {
        val totalSize = 300 * 1024L
        val fullPayloadBytes = ByteArray(totalSize.toInt()) { (it % 251).toByte() }
        val expectedSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(fullPayloadBytes)
            .joinToString("") { "%02x".format(it) }
        val attemptCounter = java.util.concurrent.atomic.AtomicInteger(0)

        val dropThenSucceedReader = object : com.filetransfer.app.domain.model.ISourceContentReader {
            override fun openSeekableChannel(source: com.filetransfer.app.domain.model.OutgoingFileSource): com.filetransfer.app.domain.model.SeekableSourceChannel? = null

            override fun openInputStream(source: com.filetransfer.app.domain.model.OutgoingFileSource): java.io.InputStream {
                val attempt = attemptCounter.incrementAndGet()
                return if (attempt == 1) {
                    object : java.io.InputStream() {
                        private var idx = 0
                        override fun read(): Int {
                            val b = ByteArray(1)
                            val n = read(b, 0, 1)
                            return if (n <= 0) -1 else (b[0].toInt() and 0xFF)
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val dropThreshold = 264 * 1024
                            if (idx >= dropThreshold) throw java.io.IOException("Simulated mid-stream network drop")
                            val n = minOf(len, 4096, dropThreshold - idx)
                            System.arraycopy(fullPayloadBytes, idx, b, off, n)
                            idx += n
                            return n
                        }
                    }
                } else {
                    java.io.ByteArrayInputStream(fullPayloadBytes)
                }
            }
        }

        val port = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
        val senderEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine(sourceReader = dropThenSucceedReader)
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sourceList = listOf(
            com.filetransfer.app.domain.model.OutgoingFileSource(
                id = "src_resume_1",
                fileName = "video_resume.mp4",
                sizeBytes = totalSize,
                mimeType = "video/mp4",
                sha256 = expectedSha,
                uriString = "content://mock/video_resume.mp4"
            )
        )
        val basePayload = createValidQrPayload(fileSize = totalSize)
        val sessionId = basePayload.sessionId
        val token = basePayload.sessionToken

        val serverJob = launch(Dispatchers.IO) {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                sources = sourceList,
                sessionId = sessionId,
                expectedSha256 = expectedSha,
                approvalMode = com.filetransfer.app.domain.model.ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000,
                onReady = { ready.complete(Unit) }
            )
        }
        ready.await()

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

        val senderCertB64 = com.filetransfer.app.domain.security.SessionSecretDeriver.encodeBase64Url(
            senderEngine.getLocalCertSha256()
        )
        val payload = basePayload.copy(
            senderCertFingerprint = senderCertB64,
            senderIp = "127.0.0.1",
            senderPort = port,
            expiresAt = System.currentTimeMillis() + 500L
        )
        viewModel.onQrCodeScanned(payload.toQrString()).join()

        val targetDir = kotlin.io.path.createTempDirectory("joined_expired_target").toFile()
        val tempDir = kotlin.io.path.createTempDirectory("joined_expired_temp").toFile()
        try {
            val completed = kotlinx.coroutines.CompletableDeferred<File>()
            viewModel.requestConnection(
                targetDir = targetDir,
                tempDir = tempDir,
                onConnected = { file: File -> completed.complete(file) }
            )

            kotlinx.coroutines.withTimeout(5000L) {
                while (viewModel.uiState.value.connectionState == ReceiverConnectionState.CONNECTING) {
                    kotlinx.coroutines.delay(20)
                }
            }
            assertEquals(ReceiverConnectionState.FAILED, viewModel.uiState.value.connectionState)

            // Chờ mã QR vượt mốc expiresAt (500ms)
            kotlinx.coroutines.delay(600L)
            assertTrue("QR lúc này đã hết hạn", payload.isExpired)

            assertTrue("Máy nhận đã vào phiên phải vẫn được phép retryLastConnection() sau khi QR hết hạn", viewModel.canRetryLastConnection())
            assertTrue(viewModel.retryLastConnection())

            val received = kotlinx.coroutines.withTimeout(5000L) { completed.await() }
            assertEquals(totalSize, received.length())
            assertEquals(expectedSha, com.filetransfer.app.core.security.crypto.Sha256StreamCalculator.calculateFileSha256(received))
        } finally {
            senderEngine.cancel()
            runCatching { serverJob.cancel() }
            targetDir.deleteRecursively()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testResetScanner_clearsPreviousQrPayloadForSession2() = kotlinx.coroutines.runBlocking {
        val storageAuditor = FakeStorageAuditor(mockAvailableBytes = 1024 * 1024 * 1024L)
        val checkStorageUseCase = CheckReceiverStorageUseCase(storageAuditor, auditRepository)
        val viewModel = ReceiverViewModel(
            scanQrTokenUseCase = scanQrTokenUseCase,
            checkReceiverStorageUseCase = checkStorageUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val payload = createValidQrPayload(fileSize = 5 * 1024 * 1024L)
        viewModel.onQrCodeScanned(payload.toQrString()).join()
        assertNotNull(viewModel.uiState.value.qrPayload)
        assertFalse(viewModel.uiState.value.isScanning)

        viewModel.resetScanner()
        val resetState = viewModel.uiState.value
        assertTrue(resetState.isScanning)
        assertNull("resetScanner phải xóa qrPayload phiên trước để Phiên 2 quét lại an toàn", resetState.qrPayload)
        assertNull(resetState.pendingSessionId)
        assertFalse(viewModel.canRetryLastConnection())
    }

    @Test
    fun testNetworkRecovery_afterRetryableDisconnect_autoRetriesOnceAndCompletes() = kotlinx.coroutines.runBlocking {
        val totalSize = 300 * 1024L
        val fullPayloadBytes = ByteArray(totalSize.toInt()) { (it % 241).toByte() }
        val expectedSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(fullPayloadBytes)
            .joinToString("") { "%02x".format(it) }
        val attemptCounter = java.util.concurrent.atomic.AtomicInteger(0)

        val dropFirstThenCompleteReader = object : com.filetransfer.app.domain.model.ISourceContentReader {
            override fun openSeekableChannel(source: com.filetransfer.app.domain.model.OutgoingFileSource): com.filetransfer.app.domain.model.SeekableSourceChannel? = null

            override fun openInputStream(source: com.filetransfer.app.domain.model.OutgoingFileSource): java.io.InputStream {
                val attempt = attemptCounter.incrementAndGet()
                return if (attempt == 1) {
                    object : java.io.InputStream() {
                        private var idx = 0
                        override fun read(): Int {
                            val b = ByteArray(1)
                            val n = read(b, 0, 1)
                            return if (n <= 0) -1 else (b[0].toInt() and 0xFF)
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val dropThreshold = 128 * 1024
                            if (idx >= dropThreshold) throw java.io.IOException("Simulated receiver Wi-Fi drop")
                            val n = minOf(len, 4096, dropThreshold - idx)
                            System.arraycopy(fullPayloadBytes, idx, b, off, n)
                            idx += n
                            return n
                        }
                    }
                } else {
                    java.io.ByteArrayInputStream(fullPayloadBytes)
                }
            }
        }

        val port = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
        val senderEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine(sourceReader = dropFirstThenCompleteReader)
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sourceList = listOf(
            com.filetransfer.app.domain.model.OutgoingFileSource(
                id = "src_auto_retry",
                fileName = "auto_retry_video.mp4",
                sizeBytes = totalSize,
                mimeType = "video/mp4",
                sha256 = expectedSha,
                uriString = "content://mock/auto_retry_video.mp4"
            )
        )
        val basePayload = createValidQrPayload(fileSize = totalSize)
        val serverJob = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = basePayload.sessionToken,
                sources = sourceList,
                sessionId = basePayload.sessionId,
                expectedSha256 = expectedSha,
                approvalMode = com.filetransfer.app.domain.model.ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000,
                onReady = { ready.complete(Unit) }
            )
        }
        ready.await()

        val monitorState = kotlinx.coroutines.flow.MutableStateFlow(
            com.filetransfer.app.core.platform.network.NetworkState(
                type = com.filetransfer.app.core.platform.network.NetworkType.WIFI_SAME_LAN,
                isConnected = true
            )
        )
        val fakeMonitor = object : com.filetransfer.app.core.platform.network.INetworkMonitor {
            override val networkState = monitorState
            override fun startMonitoring() {}
            override fun stopMonitoring() {}
            override fun getCurrentNetworkState() = monitorState.value
            override fun getCurrentNetworkType() = monitorState.value.type
            override fun isOnline() = monitorState.value.isConnected
        }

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
            customScope = CoroutineScope(Dispatchers.IO),
            networkMonitor = fakeMonitor,
            networkRecoveryDebounceMs = 50L
        )

        val senderCertB64 = com.filetransfer.app.domain.security.SessionSecretDeriver.encodeBase64Url(
            senderEngine.getLocalCertSha256()
        )
        val payload = basePayload.copy(
            senderCertFingerprint = senderCertB64,
            senderIp = "127.0.0.1",
            senderPort = port
        )
        viewModel.onQrCodeScanned(payload.toQrString()).join()

        val targetDir = kotlin.io.path.createTempDirectory("auto_retry_target").toFile()
        val tempDir = kotlin.io.path.createTempDirectory("auto_retry_temp").toFile()
        try {
            val completed = kotlinx.coroutines.CompletableDeferred<File>()
            viewModel.requestConnection(
                targetDir = targetDir,
                tempDir = tempDir,
                onConnected = { file -> completed.complete(file) }
            )

            kotlinx.coroutines.withTimeout(5000L) {
                while (viewModel.uiState.value.connectionState != ReceiverConnectionState.FAILED) {
                    kotlinx.coroutines.delay(20)
                }
            }
            assertTrue(viewModel.canRetryLastConnection())

            // Giả lập máy nhận bị rớt mạng rồi có mạng lại -> ReceiverViewModel phải tự động nối lại và hoàn tất
            monitorState.value = com.filetransfer.app.core.platform.network.NetworkState(
                type = com.filetransfer.app.core.platform.network.NetworkType.DISCONNECTED,
                isConnected = false
            )
            kotlinx.coroutines.delay(30)
            monitorState.value = com.filetransfer.app.core.platform.network.NetworkState(
                type = com.filetransfer.app.core.platform.network.NetworkType.WIFI_SAME_LAN,
                isConnected = true
            )

            val received = kotlinx.coroutines.withTimeout(8000L) { completed.await() }
            assertEquals(totalSize, received.length())
            assertEquals(expectedSha, com.filetransfer.app.core.security.crypto.Sha256StreamCalculator.calculateFileSha256(received))
        } finally {
            senderEngine.cancel()
            runCatching { serverJob.cancel() }
            targetDir.deleteRecursively()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testRetryLastConnection_whileOffline_defersUntilNetworkRestoresAndUsesLanFirst() = kotlinx.coroutines.runBlocking {
        val totalSize = 300 * 1024L
        val fullPayloadBytes = ByteArray(totalSize.toInt()) { (it % 239).toByte() }
        val expectedSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(fullPayloadBytes)
            .joinToString("") { "%02x".format(it) }
        val attemptCounter = java.util.concurrent.atomic.AtomicInteger(0)

        val dropFirstThenCompleteReader = object : com.filetransfer.app.domain.model.ISourceContentReader {
            override fun openSeekableChannel(source: com.filetransfer.app.domain.model.OutgoingFileSource): com.filetransfer.app.domain.model.SeekableSourceChannel? = null

            override fun openInputStream(source: com.filetransfer.app.domain.model.OutgoingFileSource): java.io.InputStream {
                val attempt = attemptCounter.incrementAndGet()
                return if (attempt == 1) {
                    object : java.io.InputStream() {
                        private var idx = 0
                        override fun read(): Int {
                            val b = ByteArray(1)
                            val n = read(b, 0, 1)
                            return if (n <= 0) -1 else (b[0].toInt() and 0xFF)
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val dropThreshold = 128 * 1024
                            if (idx >= dropThreshold) throw java.io.IOException("Simulated drop")
                            val n = minOf(len, 4096, dropThreshold - idx)
                            System.arraycopy(fullPayloadBytes, idx, b, off, n)
                            idx += n
                            return n
                        }
                    }
                } else {
                    java.io.ByteArrayInputStream(fullPayloadBytes)
                }
            }
        }

        val port = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
        val senderEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine(sourceReader = dropFirstThenCompleteReader)
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sourceList = listOf(
            com.filetransfer.app.domain.model.OutgoingFileSource(
                id = "src_offline_defer",
                fileName = "offline_defer.mp4",
                sizeBytes = totalSize,
                mimeType = "video/mp4",
                sha256 = expectedSha,
                uriString = "content://mock/offline_defer.mp4"
            )
        )
        val basePayload = createValidQrPayload(fileSize = totalSize)
        val serverJob = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = basePayload.sessionToken,
                sources = sourceList,
                sessionId = basePayload.sessionId,
                expectedSha256 = expectedSha,
                approvalMode = com.filetransfer.app.domain.model.ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000,
                onReady = { ready.complete(Unit) }
            )
        }
        ready.await()

        val monitorState = kotlinx.coroutines.flow.MutableStateFlow(
            com.filetransfer.app.core.platform.network.NetworkState(
                type = com.filetransfer.app.core.platform.network.NetworkType.WIFI_SAME_LAN,
                isConnected = true
            )
        )
        val fakeMonitor = object : com.filetransfer.app.core.platform.network.INetworkMonitor {
            override val networkState = monitorState
            override fun startMonitoring() {}
            override fun stopMonitoring() {}
            override fun getCurrentNetworkState() = monitorState.value
            override fun getCurrentNetworkType() = monitorState.value.type
            override fun isOnline() = monitorState.value.isConnected
        }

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
            customScope = CoroutineScope(Dispatchers.IO),
            networkMonitor = fakeMonitor,
            networkRecoveryDebounceMs = 50L
        )

        val senderCertB64 = com.filetransfer.app.domain.security.SessionSecretDeriver.encodeBase64Url(
            senderEngine.getLocalCertSha256()
        )
        val payload = basePayload.copy(
            senderCertFingerprint = senderCertB64,
            senderIp = "127.0.0.1",
            senderPort = port,
            relayUrl = "wss://unused-relay.example.com/v1/stream"
        )
        viewModel.onQrCodeScanned(payload.toQrString()).join()

        val targetDir = kotlin.io.path.createTempDirectory("offline_defer_target").toFile()
        val tempDir = kotlin.io.path.createTempDirectory("offline_defer_temp").toFile()
        try {
            val completed = kotlinx.coroutines.CompletableDeferred<File>()
            val channelHistory = java.util.Collections.synchronizedList(mutableListOf<com.filetransfer.app.domain.model.TransferChannel>())
            val offlineErrors = java.util.Collections.synchronizedList(mutableListOf<String>())

            viewModel.requestConnection(
                targetDir = targetDir,
                tempDir = tempDir,
                callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                    override fun onChannelChanged(channel: com.filetransfer.app.domain.model.TransferChannel) {
                        channelHistory.add(channel)
                    }
                    override fun onError(errorCode: String, message: String) {
                        offlineErrors.add(message)
                    }
                },
                onConnected = { file -> completed.complete(file) }
            )

            kotlinx.coroutines.withTimeout(5000L) {
                while (viewModel.uiState.value.connectionState != ReceiverConnectionState.FAILED) {
                    kotlinx.coroutines.delay(20)
                }
            }
            assertEquals(1, attemptCounter.get())

            // Tắt mạng máy nhận -> bấm retryLastConnection() không được nhảy sớm sang Relay
            monitorState.value = com.filetransfer.app.core.platform.network.NetworkState(
                type = com.filetransfer.app.core.platform.network.NetworkType.DISCONNECTED,
                isConnected = false
            )
            kotlinx.coroutines.delay(30)
            assertTrue(viewModel.retryLastConnection())
            kotlinx.coroutines.delay(100)
            assertEquals("Không được mở kết nối mới hoặc nhảy Relay khi đang offline", 1, attemptCounter.get())
            assertFalse("Không được chuyển sang RELAY_E2EE khi đang offline", channelHistory.contains(com.filetransfer.app.domain.model.TransferChannel.RELAY_E2EE))

            // Bật lại đúng Wi-Fi -> tự động nối lại bằng LAN và hoàn tất
            monitorState.value = com.filetransfer.app.core.platform.network.NetworkState(
                type = com.filetransfer.app.core.platform.network.NetworkType.WIFI_SAME_LAN,
                isConnected = true
            )
            val received = kotlinx.coroutines.withTimeout(8000L) { completed.await() }
            assertEquals(totalSize, received.length())
            assertEquals(expectedSha, com.filetransfer.app.core.security.crypto.Sha256StreamCalculator.calculateFileSha256(received))
            assertEquals(com.filetransfer.app.domain.model.TransferChannel.DIRECT_LAN, channelHistory.lastOrNull())
        } finally {
            senderEngine.cancel()
            runCatching { serverJob.cancel() }
            targetDir.deleteRecursively()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testStopWaitingReconnect_stopsAttemptAndKeepsPartFileAndRetryCapability() = kotlinx.coroutines.runBlocking {
        val targetDir = kotlin.io.path.createTempDirectory("stop_wait_target").toFile()
        val tempDir = kotlin.io.path.createTempDirectory("stop_wait_temp").toFile()
        val fakeMonitor = object : com.filetransfer.app.core.platform.network.INetworkMonitor {
            private val state = kotlinx.coroutines.flow.MutableStateFlow(
                com.filetransfer.app.core.platform.network.NetworkState(
                    type = com.filetransfer.app.core.platform.network.NetworkType.WIFI_SAME_LAN,
                    isConnected = true
                )
            )
            override val networkState: kotlinx.coroutines.flow.StateFlow<com.filetransfer.app.core.platform.network.NetworkState> = state
            override fun getCurrentNetworkType() = state.value.type
            override fun getCurrentNetworkState() = state.value
            override fun isOnline() = state.value.isConnected
            override fun startMonitoring() {}
            override fun stopMonitoring() {}
        }
        try {
            val auditor = FakeStorageAuditor(mockAvailableBytes = 500 * 1024 * 1024L)
            val checkStorageUseCase = CheckReceiverStorageUseCase(auditor, auditRepository)
            val transferRepo = com.filetransfer.app.data.repository.TransferRepositoryImpl(
                com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao()
            )
            val relayEngine = com.filetransfer.app.core.transfer.relay.RelayClientEngine(
                sessionDao = null,
                storageAuditor = auditor
            )
            val requestUseCase = com.filetransfer.app.domain.usecase.transfer.RequestConnectionUseCase(
                transferRepository = transferRepo,
                checkReceiverStorageUseCase = checkStorageUseCase,
                auditRepository = auditRepository,
                relayEngine = relayEngine
            )
            val vm = ReceiverViewModel(
                scanQrTokenUseCase = ScanQrTokenUseCase(auditRepository),
                checkReceiverStorageUseCase = checkStorageUseCase,
                requestConnectionUseCase = requestUseCase,
                lanEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine(),
                relayEngine = relayEngine,
                customScope = CoroutineScope(Dispatchers.IO),
                networkMonitor = fakeMonitor
            )
            val unreachablePort = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
            val payload = createValidQrPayload().copy(
                senderIp = "127.0.0.1",
                senderPort = unreachablePort,
                relayUrl = "wss://unused-relay.example.com/v1/stream"
            )
            vm.onQrCodeScanned(payload.toQrString()).join()

            val partFile = java.io.File(tempDir, "${payload.sessionId.take(8)}_0_video.mp4.part").apply {
                writeText("partial-50-percent-bytes")
            }

            vm.requestConnection(targetDir = targetDir, tempDir = tempDir)
            kotlinx.coroutines.delay(50)

            vm.stopWaitingReconnect()
            kotlinx.coroutines.delay(50)

            assertEquals(ReceiverConnectionState.FAILED, vm.uiState.value.connectionState)
            assertTrue("Dừng chờ vẫn phải giữ quyền Tiếp tục nhận", vm.canRetryLastConnection())
            assertTrue("Dừng chờ tuyệt đối không được xóa tệp tạm .part", partFile.exists())
        } finally {
            targetDir.deleteRecursively()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testStopWaitingReconnect_preventsAutoRetryOnWifiRestore_untilManualRetryPressed() = kotlinx.coroutines.runBlocking {
        val totalSize = 300 * 1024L
        val fullPayloadBytes = ByteArray(totalSize.toInt()) { (it % 229).toByte() }
        val expectedSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(fullPayloadBytes)
            .joinToString("") { "%02x".format(it) }
        val attemptCounter = java.util.concurrent.atomic.AtomicInteger(0)

        val dropFirstReader = object : com.filetransfer.app.domain.model.ISourceContentReader {
            override fun openSeekableChannel(source: com.filetransfer.app.domain.model.OutgoingFileSource): com.filetransfer.app.domain.model.SeekableSourceChannel? = null
            override fun openInputStream(source: com.filetransfer.app.domain.model.OutgoingFileSource): java.io.InputStream {
                val attempt = attemptCounter.incrementAndGet()
                return if (attempt == 1) {
                    object : java.io.InputStream() {
                        private var idx = 0
                        override fun read(): Int {
                            val b = ByteArray(1)
                            val n = read(b, 0, 1)
                            return if (n <= 0) -1 else (b[0].toInt() and 0xFF)
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (idx >= 64 * 1024) throw java.io.IOException("Simulated mid-stream drop")
                            val n = minOf(len, 4096, 64 * 1024 - idx)
                            System.arraycopy(fullPayloadBytes, idx, b, off, n)
                            idx += n
                            return n
                        }
                    }
                } else {
                    java.io.ByteArrayInputStream(fullPayloadBytes)
                }
            }
        }

        val port = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
        val senderEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine(sourceReader = dropFirstReader)
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sourceList = listOf(
            com.filetransfer.app.domain.model.OutgoingFileSource(
                id = "src_stop_wait_gate",
                fileName = "stop_wait_gate.bin",
                sizeBytes = totalSize,
                mimeType = "application/octet-stream",
                sha256 = expectedSha,
                uriString = "content://mock/stop_wait_gate.bin"
            )
        )
        val basePayload = createValidQrPayload(fileSize = totalSize)
        val serverJob = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = basePayload.sessionToken,
                sources = sourceList,
                sessionId = basePayload.sessionId,
                expectedSha256 = expectedSha,
                approvalMode = com.filetransfer.app.domain.model.ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000,
                onReady = { ready.complete(Unit) }
            )
        }
        ready.await()

        val monitorState = kotlinx.coroutines.flow.MutableStateFlow(
            com.filetransfer.app.core.platform.network.NetworkState(
                type = com.filetransfer.app.core.platform.network.NetworkType.WIFI_SAME_LAN,
                isConnected = true
            )
        )
        val fakeMonitor = object : com.filetransfer.app.core.platform.network.INetworkMonitor {
            override val networkState = monitorState
            override fun startMonitoring() {}
            override fun stopMonitoring() {}
            override fun getCurrentNetworkState() = monitorState.value
            override fun getCurrentNetworkType() = monitorState.value.type
            override fun isOnline() = monitorState.value.isConnected
        }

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
            customScope = CoroutineScope(Dispatchers.IO),
            networkMonitor = fakeMonitor,
            networkRecoveryDebounceMs = 50L
        )

        val senderCertB64 = com.filetransfer.app.domain.security.SessionSecretDeriver.encodeBase64Url(
            senderEngine.getLocalCertSha256()
        )
        val payload = basePayload.copy(
            senderCertFingerprint = senderCertB64,
            senderIp = "127.0.0.1",
            senderPort = port
        )
        viewModel.onQrCodeScanned(payload.toQrString()).join()

        val targetDir = kotlin.io.path.createTempDirectory("stop_wait_gate_target").toFile()
        val tempDir = kotlin.io.path.createTempDirectory("stop_wait_gate_temp").toFile()
        try {
            val completed = kotlinx.coroutines.CompletableDeferred<File>()
            viewModel.requestConnection(
                targetDir = targetDir,
                tempDir = tempDir,
                onConnected = { file -> completed.complete(file) }
            )

            kotlinx.coroutines.withTimeout(5000L) {
                while (viewModel.uiState.value.connectionState != ReceiverConnectionState.FAILED) {
                    kotlinx.coroutines.delay(20)
                }
            }
            assertEquals(1, attemptCounter.get())

            // Người dùng chủ động bấm Dừng chờ -> tắt Wi-Fi -> bật lại Wi-Fi KHÔNG được tự động tải
            viewModel.stopWaitingReconnect()
            monitorState.value = com.filetransfer.app.core.platform.network.NetworkState(
                type = com.filetransfer.app.core.platform.network.NetworkType.DISCONNECTED,
                isConnected = false
            )
            kotlinx.coroutines.delay(30)
            monitorState.value = com.filetransfer.app.core.platform.network.NetworkState(
                type = com.filetransfer.app.core.platform.network.NetworkType.WIFI_SAME_LAN,
                isConnected = true
            )
            kotlinx.coroutines.delay(150)
            assertEquals("Đã bấm Dừng chờ thì bật lại Wi-Fi không được tự động nối lại", 1, attemptCounter.get())
            assertFalse(completed.isCompleted)

            // Chỉ khi người dùng chủ động bấm Tiếp tục nhận mới nối lại và hoàn tất
            assertTrue(viewModel.retryLastConnection())
            val received = kotlinx.coroutines.withTimeout(8000L) { completed.await() }
            assertEquals(totalSize, received.length())
            assertEquals(expectedSha, com.filetransfer.app.core.security.crypto.Sha256StreamCalculator.calculateFileSha256(received))
        } finally {
            senderEngine.cancel()
            runCatching { serverJob.cancel() }
            targetDir.deleteRecursively()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testRequestConnection_startsAndCompletesForegroundServiceAndController() = kotlinx.coroutines.runBlocking {
        val totalSize = 64 * 1024L
        val fullPayloadBytes = ByteArray(totalSize.toInt()) { (it % 199).toByte() }
        val expectedSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(fullPayloadBytes)
            .joinToString("") { "%02x".format(it) }

        val simpleReader = object : com.filetransfer.app.domain.model.ISourceContentReader {
            override fun openSeekableChannel(source: com.filetransfer.app.domain.model.OutgoingFileSource) = null
            override fun openInputStream(source: com.filetransfer.app.domain.model.OutgoingFileSource) =
                java.io.ByteArrayInputStream(fullPayloadBytes)
        }

        val port = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
        val senderEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine(sourceReader = simpleReader)
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val basePayload = createValidQrPayload(fileSize = totalSize)
        val sourceList = listOf(
            com.filetransfer.app.domain.model.OutgoingFileSource(
                id = "src_srv_1",
                fileName = "service_test.bin",
                sizeBytes = totalSize,
                mimeType = "application/octet-stream",
                sha256 = expectedSha,
                uriString = "content://mock/service_test.bin"
            )
        )
        val serverJob = launch(Dispatchers.IO) {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = basePayload.sessionToken,
                sources = sourceList,
                sessionId = basePayload.sessionId,
                expectedSha256 = expectedSha,
                approvalMode = com.filetransfer.app.domain.model.ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000,
                onReady = { ready.complete(Unit) }
            )
        }
        ready.await()

        var startCount = 0
        var stopCount = 0
        val fakeLauncher = object : com.filetransfer.app.core.platform.service.ITransferForegroundServiceLauncher {
            override fun startService(sessionId: String, documentName: String, totalBytes: Long, isLan: Boolean, isSender: Boolean) {
                assertFalse("Receiver service không được gắn cờ isSender", isSender)
                startCount++
            }
            override fun pauseService() {}
            override fun resumeService() {}
            override fun cancelService() {}
            override fun stopService() { stopCount++ }
        }
        val fakeController = com.filetransfer.app.core.transfer.FakeServiceController()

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
            customScope = CoroutineScope(Dispatchers.IO),
            serviceLauncher = fakeLauncher,
            serviceController = fakeController
        )

        val senderCertB64 = com.filetransfer.app.domain.security.SessionSecretDeriver.encodeBase64Url(
            senderEngine.getLocalCertSha256()
        )
        val payload = basePayload.copy(
            senderCertFingerprint = senderCertB64,
            senderIp = "127.0.0.1",
            senderPort = port
        )
        viewModel.onQrCodeScanned(payload.toQrString()).join()

        val targetDir = kotlin.io.path.createTempDirectory("srv_target").toFile()
        val tempDir = kotlin.io.path.createTempDirectory("srv_temp").toFile()
        try {
            val completed = kotlinx.coroutines.CompletableDeferred<File>()
            viewModel.requestConnection(
                targetDir = targetDir,
                tempDir = tempDir,
                onConnected = { file -> completed.complete(file) }
            )
            kotlinx.coroutines.withTimeout(8000L) { completed.await() }
            assertEquals("Phải khởi động ForegroundService cho máy nhận", 1, startCount)
            assertTrue(fakeController.startSessionCalled)
            assertFalse(fakeController.serviceState.value.isRunning)
            assertTrue(fakeController.serviceState.value.finalSha256?.isNotBlank() == true)

            viewModel.cancelDownload()
            assertTrue("cancelDownload phải dừng service sạch sẽ", stopCount >= 1)
        } finally {
            senderEngine.cancel()
            runCatching { serverJob.cancel() }
            targetDir.deleteRecursively()
            tempDir.deleteRecursively()
        }
    }
}
