package com.filetransfer.app.core.storage.saf

import com.filetransfer.app.core.network.relay.AttachStreamRequest
import com.filetransfer.app.core.network.relay.AttachStreamResponse
import com.filetransfer.app.core.network.tls.TlsSocketFactory
import com.filetransfer.app.core.platform.device.DeviceIdentityManager
import com.filetransfer.app.core.platform.storage.StatFsStorageAuditor
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.data.local.db.dao.InMemoryAuditLogDao
import com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao
import com.filetransfer.app.data.repository.AuditRepositoryImpl
import com.filetransfer.app.data.repository.TransferRepositoryImpl
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.usecase.transfer.CancelTransferSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.CheckReceiverStorageUseCase
import com.filetransfer.app.domain.usecase.transfer.CreateSenderSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.ManageApprovalModeUseCase
import com.filetransfer.app.domain.usecase.transfer.RequestConnectionUseCase
import com.filetransfer.app.presentation.viewmodel.SenderViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Kiểm chứng tách biệt thư mục temp/ vs completed/ và dọn dẹp cache outgoing_shares (P0-2 & P0-3).
 */
class StorageSeparationAndCleanupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDummyFile(dir: File, name: String, sizeBytes: Int): File {
        val file = File(dir, name)
        FileOutputStream(file).use { fos ->
            val buf = ByteArray(1024) { (it % 251).toByte() }
            var written = 0
            while (written < sizeBytes) {
                val toWrite = minOf(buf.size, sizeBytes - written)
                fos.write(buf, 0, toWrite)
                written += toWrite
            }
        }
        return file
    }

    @Test
    fun testLanTransferSeparatesTempAndCompletedDirectories(): Unit = runBlocking {
        val sourceDir = tempFolder.newFolder("src")
        val tempDir = tempFolder.newFolder("temp")
        val completedDir = tempFolder.newFolder("completed")

        val sourceFile = createDummyFile(sourceDir, "verified_doc.pdf", 96 * 1024)
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)

        val port = TlsSocketFactory.findAvailablePort()
        val token = "sep-token-001"
        val sessionId = "sep-session-001"

        val senderEngine = LanTransferEngine()
        val receiverEngine = LanTransferEngine()
        val ready = CompletableDeferred<Unit>()

        val senderJob = async(Dispatchers.IO) {
            ready.complete(Unit)
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                file = sourceFile,
                sessionId = sessionId,
                expectedSha256 = expectedSha,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000
            )
        }

        ready.await()
        delay(100)

        val result = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = token,
            sessionId = sessionId,
            targetDirectory = completedDir,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256(),
            tempDirectory = tempDir
        )

        assertTrue("Truyền tệp phải thành công", result.isSuccess)
        val finalFile = result.getOrThrow()
        assertEquals(completedDir.absolutePath, finalFile.parentFile?.absolutePath)
        assertTrue(finalFile.exists())
        assertEquals(expectedSha, Sha256StreamCalculator.calculateFileSha256(finalFile))
        assertTrue("Thư mục temp phải trống sau khi promote sang completed", tempDir.listFiles()?.isEmpty() == true)

        senderJob.await()
    }

    @Test
    fun testLanChecksumFailureKeepsCompletedCleanAndWipesTemp(): Unit = runBlocking {
        val sourceDir = tempFolder.newFolder("src_bad")
        val tempDir = tempFolder.newFolder("temp_bad")
        val completedDir = tempFolder.newFolder("completed_bad")

        val sourceFile = createDummyFile(sourceDir, "tampered.bin", 32 * 1024)
        val wrongSha = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"

        val port = TlsSocketFactory.findAvailablePort()
        val token = "sep-bad-token"
        val sessionId = "sep-bad-session"

        val senderEngine = LanTransferEngine()
        val receiverEngine = LanTransferEngine()
        val ready = CompletableDeferred<Unit>()

        val senderJob = async(Dispatchers.IO) {
            ready.complete(Unit)
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                file = sourceFile,
                sessionId = sessionId,
                expectedSha256 = wrongSha,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 4000
            )
        }

        ready.await()
        delay(100)

        val result = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = token,
            sessionId = sessionId,
            targetDirectory = completedDir,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256(),
            tempDirectory = tempDir
        )

        assertTrue("Checksum sai phải thất bại", result.isFailure)
        assertTrue("Thư mục completed tuyệt đối không được chứa file lỗi hoặc .tmp", completedDir.listFiles()?.isEmpty() == true)
        assertTrue("Thư mục temp phải được wipe sạch sau lỗi checksum", tempDir.listFiles()?.isEmpty() == true)

        senderEngine.cancel()
        senderJob.cancel()
    }

    @Test
    fun testSenderViewModelCleansAllStagedOutgoingShareFilesOnStop(): Unit = runBlocking {
        val cacheRoot = tempFolder.newFolder("cache")
        val outgoingDir = File(cacheRoot, "outgoing_shares").apply { mkdirs() }
        val staged1 = createDummyFile(outgoingDir, "secret_a.pdf", 4096)
        val staged2 = createDummyFile(outgoingDir, "secret_b.png", 4096)

        val transferRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val identity = DeviceIdentityManager().apply {
            setOverrideProfile(DeviceProfile("Google", "Pixel", "fp_test"))
        }

        val vm = SenderViewModel(
            createSenderSessionUseCase = CreateSenderSessionUseCase(transferRepo, identity, auditRepo),
            manageApprovalModeUseCase = ManageApprovalModeUseCase(transferRepo, auditRepo),
            cancelTransferSessionUseCase = CancelTransferSessionUseCase(transferRepository = transferRepo, auditRepository = auditRepo),
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        vm.registerStagedCacheFile(staged1, outgoingDir)
        vm.registerStagedCacheFile(staged2, outgoingDir)
        vm.onFilesSelected(listOf(staged1, staged2))

        vm.startSharingSession(senderIp = "127.0.0.1", senderPort = 8889).join()
        assertTrue(vm.uiState.value.isSharing)

        vm.stopSharingSession().join()

        assertFalse("Bản sao tạm staged1 phải bị xóa", staged1.exists())
        assertFalse("Bản sao tạm staged2 phải bị xóa", staged2.exists())
        assertTrue("Thư mục outgoing_shares phải trống hoàn toàn", outgoingDir.listFiles()?.isEmpty() == true)
        assertTrue("selectedFiles của staged cache phải được dọn sạch", vm.uiState.value.selectedFiles.isEmpty())
    }

    private fun startMockRelayServer(): MockWebServer {
        class BridgePair {
            var senderSocket: WebSocket? = null
            var receiverSocket: WebSocket? = null
            val pendingForSender = mutableListOf<Any>()
            val pendingForReceiver = mutableListOf<Any>()
        }

        val bridges = ConcurrentHashMap<String, BridgePair>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    private var role: String? = null
                    private var streamId: String? = null

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (role == null && text.contains("ATTACH_STREAM")) {
                            val req = AttachStreamRequest.fromJson(text)
                            role = req.role
                            streamId = req.streamId
                            val pair = bridges.computeIfAbsent(req.streamId) { BridgePair() }
                            val pending = mutableListOf<Any>()
                            synchronized(pair) {
                                if (req.role == "SENDER") {
                                    pair.senderSocket = webSocket
                                    pending.addAll(pair.pendingForSender)
                                    pair.pendingForSender.clear()
                                } else {
                                    pair.receiverSocket = webSocket
                                    pending.addAll(pair.pendingForReceiver)
                                    pair.pendingForReceiver.clear()
                                }
                            }
                            webSocket.send(AttachStreamResponse("ATTACHED", req.streamId, req.role, "OK").toJson())
                            pending.forEach {
                                if (it is String) webSocket.send(it) else if (it is ByteString) webSocket.send(it)
                            }
                            return
                        }
                        streamId?.let { sId ->
                            val pair = bridges[sId] ?: return@let
                            synchronized(pair) {
                                val peer = if (role == "SENDER") pair.receiverSocket else pair.senderSocket
                                if (peer != null) peer.send(text)
                                else (if (role == "SENDER") pair.pendingForReceiver else pair.pendingForSender).add(text)
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        streamId?.let { sId ->
                            val pair = bridges[sId] ?: return@let
                            synchronized(pair) {
                                val peer = if (role == "SENDER") pair.receiverSocket else pair.senderSocket
                                if (peer != null) peer.send(bytes)
                                else (if (role == "SENDER") pair.pendingForReceiver else pair.pendingForSender).add(bytes)
                            }
                        }
                    }
                })
            }
        }
        server.start()
        return server
    }

    @Test
    fun testRelayTransferSeparatesTempAndCompletedDirectories(): Unit = runBlocking {
        val server = startMockRelayServer()
        try {
            val relayUrl = server.url("/v1/stream").toString()
            val srcDir = tempFolder.newFolder("relay_src")
            val tempDir = tempFolder.newFolder("relay_temp")
            val completedDir = tempFolder.newFolder("relay_completed")

            val sourceFile = createDummyFile(srcDir, "relay_doc.bin", 64 * 1024)
            val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
            val sessionId = UUID.randomUUID().toString()
            val token = "relay-sep-token"

            val senderSession = TransferSession(
                sessionId = sessionId,
                sessionToken = token,
                direction = TransferDirection.SENDER,
                channel = TransferChannel.RELAY_E2EE,
                totalBytes = sourceFile.length(),
                confirmedOffset = 0L
            )
            val receiverSession = senderSession.copy(direction = TransferDirection.RECEIVER)
            val targetFile = File(completedDir, "relay_doc.bin")

            val senderEngine = RelayClientEngine()
            val receiverEngine = RelayClientEngine()
            val expectedSenderFp = senderEngine.getLocalCertSha256()

            val sJob = async {
                RandomAccessFile(sourceFile, "r").use { raf ->
                    senderEngine.sendFileViaRelay(relayUrl, senderSession, raf.channel, expectedSha)
                }
            }
            val rJob = async {
                receiverEngine.receiveFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = receiverSession,
                    targetFile = targetFile,
                    expectedSha256 = expectedSha,
                    expectedSenderCertSha256 = expectedSenderFp,
                    tempDirectory = tempDir
                )
            }

            assertTrue(sJob.await())
            val finalFile = rJob.await()
            assertNotNull(finalFile)
            assertEquals(completedDir.absolutePath, finalFile!!.parentFile?.absolutePath)
            assertEquals(expectedSha, Sha256StreamCalculator.calculateFileSha256(finalFile))
            assertTrue("Thư mục temp Relay phải trống sau khi promote sang completed", tempDir.listFiles()?.isEmpty() == true)
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun testRelayBatchZipSlipRejectedAndCleanedUp(): Unit = runBlocking {
        val server = startMockRelayServer()
        try {
            val relayUrl = server.url("/v1/stream").toString()
            val safeFile = tempFolder.newFile("safe_relay.txt").apply { writeText("ok") }
            val evilFile = tempFolder.newFile("evil_relay.sh").apply { writeText("rm -rf /") }
            val sources = listOf(
                com.filetransfer.app.domain.model.OutgoingFileSource.fromFile(safeFile).copy(
                    fileName = "safe.txt",
                    sha256 = Sha256StreamCalculator.calculateFileSha256(safeFile)
                ),
                com.filetransfer.app.domain.model.OutgoingFileSource.fromFile(evilFile).copy(
                    fileName = "../../evil_escape.sh",
                    sha256 = Sha256StreamCalculator.calculateFileSha256(evilFile)
                )
            )
            val totalMaliciousBytes = sources.sumOf { it.sizeBytes }

            val tempDir = tempFolder.newFolder("relay_zipslip_temp")
            val completedDir = tempFolder.newFolder("relay_zipslip_completed")

            val sessionId = UUID.randomUUID().toString()
            val token = "relay-zipslip-token"
            val senderSession = TransferSession(
                sessionId = sessionId,
                sessionToken = token,
                direction = TransferDirection.SENDER,
                channel = TransferChannel.RELAY_E2EE,
                transferType = TransferType.BATCH_FILES,
                totalBytes = totalMaliciousBytes,
                confirmedOffset = 0L
            )

            val transferRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
            val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
            val auditor = StatFsStorageAuditor(context = null).apply {
                simulateStorage(availableBytes = 1024L * 1024L * 1024L, totalBytes = 2L * 1024L * 1024L * 1024L)
            }
            val senderEngine = RelayClientEngine()
            val receiverEngine = RelayClientEngine()

            val useCase = RequestConnectionUseCase(
                transferRepository = transferRepo,
                checkReceiverStorageUseCase = CheckReceiverStorageUseCase(auditor, auditRepo),
                auditRepository = auditRepo,
                relayEngine = receiverEngine
            )

            val qrPayload = SessionQrPayload(
                sessionId = sessionId,
                sessionToken = token,
                senderIp = "127.0.0.1",
                channel = TransferChannel.RELAY_E2EE,
                transferType = TransferType.BATCH_FILES,
                totalBytes = totalMaliciousBytes,
                itemCount = 2,
                relayUrl = relayUrl,
                fileName = "malicious_batch",
                senderCertFingerprint = com.filetransfer.app.domain.security.SessionSecretDeriver.encodeBase64Url(senderEngine.getLocalCertSha256())
            )

            val sJob = async {
                runCatching {
                    senderEngine.sendFileViaRelay(
                        relayWsUrl = relayUrl,
                        session = senderSession,
                        expectedSha256 = "",
                        sources = sources
                    )
                }
            }
            val rJob = async {
                useCase.execute(
                    payload = qrPayload,
                    myProfile = DeviceProfile("Google", "Pixel", "fp_recv"),
                    targetDirectory = completedDir,
                    lanEngine = LanTransferEngine(),
                    tempDirectory = tempDir
                )
            }

            val result = rJob.await()
            sJob.await()

            assertTrue("Path Traversal qua Relay batch phải trả Result.failure chứ không được nuốt lỗi", result.isFailure)
            assertTrue("completedDir phải trống sau khi chặn Path Traversal", completedDir.listFiles()?.isEmpty() == true)
            assertTrue("tempDir phải được wipe sạch sau khi chặn Path Traversal", tempDir.listFiles()?.isEmpty() == true)
            assertEquals(SessionStatus.FAILED, transferRepo.getSessionById(sessionId)?.status)
            val logs = auditRepo.getLogsBySession(sessionId).first()
            assertTrue("Phải ghi nhận SECURITY_ALERT khi phát hiện Path Traversal", logs.any { it.eventType == AuditEventType.SECURITY_ALERT })
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun testStopSharingSessionDoesNotWipeNewlyStagedFileForNextSession(): Unit = runBlocking {
        val cacheRoot = tempFolder.newFolder("cache_race")
        val outgoingDir = File(cacheRoot, "outgoing_shares").apply { mkdirs() }
        val oldSubDir = File(outgoingDir, "sub_old").apply { mkdirs() }
        val newSubDir = File(outgoingDir, "sub_new").apply { mkdirs() }
        val oldFile = createDummyFile(oldSubDir, "report.pdf", 8192)
        val newFile = createDummyFile(newSubDir, "report.pdf", 4096)

        val transferRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val identity = DeviceIdentityManager().apply {
            setOverrideProfile(DeviceProfile("Google", "Pixel", "fp_race"))
        }

        val vm = SenderViewModel(
            createSenderSessionUseCase = CreateSenderSessionUseCase(transferRepo, identity, auditRepo),
            manageApprovalModeUseCase = ManageApprovalModeUseCase(transferRepo, auditRepo),
            cancelTransferSessionUseCase = CancelTransferSessionUseCase(transferRepository = transferRepo, auditRepository = auditRepo),
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        vm.registerStagedCacheFile(oldFile, outgoingDir)
        vm.onFilesSelected(listOf(oldFile))
        vm.startSharingSession(senderIp = "127.0.0.1", senderPort = 8889).join()

        var newlySelectedDone = false
        val stopJob = vm.stopSharingSession(onStopped = {
            vm.registerStagedCacheFile(newFile, outgoingDir)
            vm.onFilesSelected(listOf(newFile))
            newlySelectedDone = true
        })
        stopJob.join()

        assertTrue(newlySelectedDone)
        assertFalse("Bản sao tạm của phiên cũ phải bị xóa", oldFile.exists())
        assertTrue("Bản sao tạm vừa chọn cho phiên mới tuyệt đối không được bị xóa nhầm", newFile.exists())
        assertEquals(listOf(newFile), vm.uiState.value.selectedFiles)
    }

    @Test
    fun testTempFilesWithSameNameDoNotCollideAcrossSessions(): Unit = runBlocking {
        val tempDir = tempFolder.newFolder("shared_temp")
        val completedDir = tempFolder.newFolder("shared_completed")
        val srcDir = tempFolder.newFolder("shared_src")

        // Tạo sẵn file .tmp đang tải dở của phiên A trong tempDir
        val sessionATemp = File(tempDir, "sessA111_duplicate.bin.tmp").apply {
            writeBytes(ByteArray(2048) { 0x11 })
        }

        // Chạy phiên B nhận một file khác nhưng cùng tên "duplicate.bin"
        val sourceB = createDummyFile(srcDir, "duplicate.bin", 48 * 1024)
        val expectedShaB = Sha256StreamCalculator.calculateFileSha256(sourceB)
        val port = TlsSocketFactory.findAvailablePort()
        val token = "tok-dup-b"
        val sessionIdB = "sessB222-full-id"

        val senderEngine = LanTransferEngine()
        val receiverEngine = LanTransferEngine()
        val ready = CompletableDeferred<Unit>()

        val senderJob = async(Dispatchers.IO) {
            ready.complete(Unit)
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                file = sourceB,
                sessionId = sessionIdB,
                expectedSha256 = expectedShaB,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000
            )
        }
        ready.await()
        delay(100)

        val resultB = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = token,
            sessionId = sessionIdB,
            targetDirectory = completedDir,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256(),
            tempDirectory = tempDir
        )

        assertTrue(resultB.isSuccess)
        assertEquals(expectedShaB, Sha256StreamCalculator.calculateFileSha256(resultB.getOrThrow()))
        assertTrue("File tạm .tmp của phiên A phải được bảo toàn nguyên vẹn khi phiên B dùng chung tên file", sessionATemp.exists())
        assertEquals(2048L, sessionATemp.length())
        senderJob.await()
    }
}
