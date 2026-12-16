package com.filetransfer.app.e2e

import com.filetransfer.app.core.network.relay.AttachStreamRequest
import com.filetransfer.app.core.network.relay.AttachStreamResponse
import com.filetransfer.app.core.network.tls.TlsSocketFactory
import com.filetransfer.app.core.platform.storage.StatFsStorageAuditor
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.security.keystore.SoftwareKeyManager
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.data.local.db.dao.InMemoryAuditLogDao
import com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao
import com.filetransfer.app.data.repository.AuditRepositoryImpl
import com.filetransfer.app.data.repository.TransferRepositoryImpl
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.security.SessionSecretDeriver
import com.filetransfer.app.domain.usecase.transfer.CheckReceiverStorageUseCase
import com.filetransfer.app.domain.usecase.transfer.RequestConnectionUseCase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 5 E2E Regression Suite (`ADR-02`, `ADR-03 [T1]`, `ADR-08 [8B]`, `ADR-09`, `ADR-11 [11A]`):
 * 1. LAN TCP unreachable -> tự động fallback sang Relay với phiên TLS mTLS mới hoàn toàn + không lưu token xuống DB.
 * 2. LAN từ chối thủ công (`0x102`) hoặc sai chứng chỉ TLS (`0x101`) -> TUYỆT ĐỐI KHÔNG fallback sang Relay.
 * 3. TOCTOU Manifest size != QR totalBytes -> hủy fail-closed (`0x306`) trước `REQUEST_STREAM`, không fallback.
 * 4. ADR-11 [11A]: Post-manifest `FileRiskInspector` chặn tệp `.apk` trên Relay trước `REQUEST_STREAM`.
 */
class ReconnectFallbackAndRevokeE2ETest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var mockRelayServer: MockWebServer
    private val relayAttachCounter = AtomicInteger(0)

    @Before
    fun setUp() {
        relayAttachCounter.set(0)
        mockRelayServer = startMockRelayServer()
    }

    @After
    fun tearDown() {
        runCatching { mockRelayServer.shutdown() }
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
                            relayAttachCounter.incrementAndGet()
                            val req = AttachStreamRequest.fromJson(text)
                            role = req.role
                            streamId = req.streamId
                            val pair = bridges.computeIfAbsent(req.streamId) { BridgePair() }
                            val flush = mutableListOf<Any>()
                            synchronized(pair) {
                                if (req.role == "SENDER") {
                                    pair.senderSocket = webSocket
                                    flush.addAll(pair.pendingForSender)
                                    pair.pendingForSender.clear()
                                } else {
                                    pair.receiverSocket = webSocket
                                    flush.addAll(pair.pendingForReceiver)
                                    pair.pendingForReceiver.clear()
                                }
                            }
                            webSocket.send(AttachStreamResponse("ATTACHED", req.streamId, req.role, "OK").toJson())
                            flush.forEach {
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

                    private fun closePeer() {
                        val sId = streamId ?: return
                        val pair = bridges[sId] ?: return
                        val peer = synchronized(pair) { if (role == "SENDER") pair.receiverSocket else pair.senderSocket }
                        runCatching { peer?.close(1000, "Peer closed") }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        runCatching { webSocket.close(code, reason) }
                        closePeer()
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        closePeer()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        closePeer()
                    }
                })
            }
        }
        server.start()
        return server
    }

    private fun createTestFile(dir: File, name: String, sizeBytes: Int): File {
        val f = File(dir, name)
        FileOutputStream(f).use { fos ->
            val buf = ByteArray(1024) { (it * 31 % 251).toByte() }
            var remaining = sizeBytes
            while (remaining > 0) {
                val n = minOf(buf.size, remaining)
                fos.write(buf, 0, n)
                remaining -= n
            }
        }
        return f
    }

    private fun createAuditor(): StatFsStorageAuditor =
        StatFsStorageAuditor(context = null).apply {
            simulateStorage(availableBytes = 1024L * 1024L * 1024L, totalBytes = 2L * 1024L * 1024L * 1024L)
        }

    @Test
    fun testLanUnreachable_automaticallyFallsBackToRelayWithFreshTlsMtlsSession() = runBlocking {
        val srcDir = tempFolder.newFolder("fallback_src")
        val completedDir = tempFolder.newFolder("fallback_completed")
        val tempDir = tempFolder.newFolder("fallback_temp")

        val sourceFile = createTestFile(srcDir, "confidential_contract.pdf", 64 * 1024)
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val relayUrl = mockRelayServer.url("/v1/stream").toString()

        // Dùng chung một SoftwareKeyManager cho Sender để chứng chỉ LAN & Relay nhất quán với QR `fp`
        val senderKeyManager = SoftwareKeyManager()
        val senderRelayEngine = RelayClientEngine(keyManager = senderKeyManager)
        val receiverRelayEngine = RelayClientEngine()
        val senderCertFp = senderRelayEngine.getLocalCertSha256()

        val kOob = SessionSecretDeriver.generateOobSecret()
        val derived = SessionSecretDeriver.deriveFromOobSecret(kOob)
        val deadLanPort = TlsSocketFactory.findAvailablePort() // Không có LAN server lắng nghe -> ECONNREFUSED

        val qrPayload = SessionQrPayload(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            oobSecret = SessionSecretDeriver.encodeBase64Url(kOob),
            senderCertFingerprint = SessionSecretDeriver.encodeBase64Url(senderCertFp),
            senderIp = "127.0.0.1",
            senderPort = deadLanPort,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = sourceFile.length(),
            itemCount = 1,
            senderDeviceModel = "Pixel 9 Pro",
            relayUrl = relayUrl,
            relayTicketReceiver = derived.relayTicketReceiver
        )

        val senderSession = TransferSession(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = sourceFile.length(),
            tempFilePath = sourceFile.name
        )

        val transferRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val useCase = RequestConnectionUseCase(
            transferRepository = transferRepo,
            checkReceiverStorageUseCase = CheckReceiverStorageUseCase(createAuditor(), auditRepo),
            auditRepository = auditRepo,
            relayEngine = receiverRelayEngine
        )

        val sJob = async(Dispatchers.IO) {
            RandomAccessFile(sourceFile, "r").use { raf ->
                senderRelayEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = raf.channel,
                    expectedSha256 = expectedSha,
                    relayAuthTicket = derived.relayTicketSender,
                    peerTicketHash = derived.peerTicketHash
                )
            }
        }

        val rJob = async(Dispatchers.IO) {
            useCase.execute(
                payload = qrPayload,
                myProfile = DeviceProfile("Samsung", "Galaxy S24", "ignored_self_reported"),
                targetDirectory = completedDir,
                lanEngine = LanTransferEngine(),
                tempDirectory = tempDir
            )
        }

        val rResult = withTimeout(10_000L) { rJob.await() }
        val sResult = withTimeout(10_000L) { sJob.await() }

        assertTrue("Sender Relay phải truyền thành công", sResult)
        assertTrue("Receiver phải fallback sang Relay và tải thành công: ${rResult.exceptionOrNull()}", rResult.isSuccess)
        val downloadedFile = rResult.getOrThrow()
        assertEquals("SHA-256 phải khớp 100%", expectedSha, Sha256StreamCalculator.calculateFileSha256(downloadedFile))
        assertTrue("Phải kết nối sang Relay sau khi LAN không khả dụng", relayAttachCounter.get() >= 2)

        // Kiểm tra DB không lưu sessionToken thô (ADR-02) và cập nhật kênh RELAY_E2EE + COMPLETED
        val persisted = transferRepo.getSessionById(derived.sessionId)
        assertEquals("", persisted?.sessionToken)
        assertEquals(TransferChannel.RELAY_E2EE, persisted?.channel)
        assertEquals(SessionStatus.COMPLETED, persisted?.status)
    }

    @Test
    fun testLanManualRejectionAndPinMismatch_doNotFallbackToRelay() = runBlocking {
        val srcDir = tempFolder.newFolder("no_fb_src")
        val completedDir = tempFolder.newFolder("no_fb_completed")
        val tempDir = tempFolder.newFolder("no_fb_temp")
        val sourceFile = createTestFile(srcDir, "restricted.pdf", 16 * 1024)
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val relayUrl = mockRelayServer.url("/v1/stream").toString()

        // --- Kịch bản A: Người gửi từ chối thủ công trên LAN (0x102) -> KHÔNG fallback sang Relay ---
        val portA = TlsSocketFactory.findAvailablePort()
        val senderLanA = LanTransferEngine()
        val readyA = CompletableDeferred<Unit>()
        val kOobA = SessionSecretDeriver.generateOobSecret()
        val derivedA = SessionSecretDeriver.deriveFromOobSecret(kOobA)

        val sJobA = async(Dispatchers.IO) {
            readyA.complete(Unit)
            senderLanA.startSenderServer(
                port = portA,
                sessionToken = derivedA.sessionToken,
                file = sourceFile,
                sessionId = derivedA.sessionId,
                expectedSha256 = expectedSha,
                approvalMode = ApprovalMode.MANUAL_APPROVAL,
                serverTimeoutMs = 5000,
                onDeviceApproval = { false } // Người gửi bấm Từ chối!
            )
        }
        readyA.await()
        delay(100)

        val transferRepoA = TransferRepositoryImpl(InMemoryTransferSessionDao())
        val auditRepoA = AuditRepositoryImpl(InMemoryAuditLogDao())
        val useCaseA = RequestConnectionUseCase(
            transferRepository = transferRepoA,
            checkReceiverStorageUseCase = CheckReceiverStorageUseCase(createAuditor(), auditRepoA),
            auditRepository = auditRepoA,
            relayEngine = RelayClientEngine()
        )
        val qrA = SessionQrPayload(
            sessionId = derivedA.sessionId,
            sessionToken = derivedA.sessionToken,
            oobSecret = SessionSecretDeriver.encodeBase64Url(kOobA),
            senderCertFingerprint = SessionSecretDeriver.encodeBase64Url(senderLanA.getLocalCertSha256()),
            senderIp = "127.0.0.1",
            senderPort = portA,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = sourceFile.length(),
            relayUrl = relayUrl,
            relayTicketReceiver = derivedA.relayTicketReceiver
        )

        val resA = withTimeout(10_000L) {
            useCaseA.execute(qrA, DeviceProfile("Google", "Pixel", "fpA"), completedDir, LanTransferEngine(), tempDirectory = tempDir)
        }
        senderLanA.cancel()
        runCatching { sJobA.cancel() }

        assertTrue("Từ chối thủ công phải trả Result.failure", resA.isFailure)
        assertEquals("TUYỆT ĐỐI không được fallback sang Relay khi bị từ chối 0x102", 0, relayAttachCounter.get())
        assertEquals(SessionStatus.CANCELLED, transferRepoA.getSessionById(derivedA.sessionId)?.status)

        // --- Kịch bản B: Sai chứng chỉ TLS ghim trong QR (0x101) -> KHÔNG fallback sang Relay ---
        val portB = TlsSocketFactory.findAvailablePort()
        val senderLanB = LanTransferEngine()
        val readyB = CompletableDeferred<Unit>()
        val kOobB = SessionSecretDeriver.generateOobSecret()
        val derivedB = SessionSecretDeriver.deriveFromOobSecret(kOobB)

        val sJobB = async(Dispatchers.IO) {
            readyB.complete(Unit)
            senderLanB.startSenderServer(
                port = portB,
                sessionToken = derivedB.sessionToken,
                file = sourceFile,
                sessionId = derivedB.sessionId,
                expectedSha256 = expectedSha,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000
            )
        }
        readyB.await()
        delay(100)

        val transferRepoB = TransferRepositoryImpl(InMemoryTransferSessionDao())
        val auditRepoB = AuditRepositoryImpl(InMemoryAuditLogDao())
        val useCaseB = RequestConnectionUseCase(
            transferRepository = transferRepoB,
            checkReceiverStorageUseCase = CheckReceiverStorageUseCase(createAuditor(), auditRepoB),
            auditRepository = auditRepoB,
            relayEngine = RelayClientEngine()
        )
        val wrongFp = ByteArray(32) { 0x55 }
        val qrB = SessionQrPayload(
            sessionId = derivedB.sessionId,
            sessionToken = derivedB.sessionToken,
            oobSecret = SessionSecretDeriver.encodeBase64Url(kOobB),
            senderCertFingerprint = SessionSecretDeriver.encodeBase64Url(wrongFp),
            senderIp = "127.0.0.1",
            senderPort = portB,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = sourceFile.length(),
            relayUrl = relayUrl,
            relayTicketReceiver = derivedB.relayTicketReceiver
        )

        val resB = withTimeout(10_000L) {
            useCaseB.execute(qrB, DeviceProfile("Google", "Pixel", "fpB"), completedDir, LanTransferEngine(), tempDirectory = tempDir)
        }
        senderLanB.cancel()
        runCatching { sJobB.cancel() }

        assertTrue("Sai pin chứng chỉ TLS phải trả Result.failure", resB.isFailure)
        assertEquals("TUYỆT ĐỐI không được fallback sang Relay khi lỗi TLS pin 0x101", 0, relayAttachCounter.get())
        val logsB = auditRepoB.getLogsBySession(derivedB.sessionId).first()
        assertTrue("Phải ghi SECURITY_ALERT khi lỗi chứng chỉ TLS", logsB.any { it.eventType == AuditEventType.SECURITY_ALERT })
    }

    @Test
    fun testLanToctouManifestSizeMismatch_abortedFailClosedWith0x306AndNoFallback() = runBlocking {
        val srcDir = tempFolder.newFolder("toctou_src")
        val completedDir = tempFolder.newFolder("toctou_completed")
        val tempDir = tempFolder.newFolder("toctou_temp")

        // File thực tế lớn 40KB nhưng QR khai báo chỉ 1KB -> TOCTOU attack!
        val actualFile = createTestFile(srcDir, "bait_and_switch.bin", 40 * 1024)
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(actualFile)
        val port = TlsSocketFactory.findAvailablePort()
        val senderLan = LanTransferEngine()
        val ready = CompletableDeferred<Unit>()
        val kOob = SessionSecretDeriver.generateOobSecret()
        val derived = SessionSecretDeriver.deriveFromOobSecret(kOob)

        val sJob = async(Dispatchers.IO) {
            ready.complete(Unit)
            senderLan.startSenderServer(
                port = port,
                sessionToken = derived.sessionToken,
                file = actualFile,
                sessionId = derived.sessionId,
                expectedSha256 = expectedSha,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000
            )
        }
        ready.await()
        delay(100)

        val transferRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val useCase = RequestConnectionUseCase(
            transferRepository = transferRepo,
            checkReceiverStorageUseCase = CheckReceiverStorageUseCase(createAuditor(), auditRepo),
            auditRepository = auditRepo,
            relayEngine = RelayClientEngine()
        )
        val qrPayload = SessionQrPayload(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            oobSecret = SessionSecretDeriver.encodeBase64Url(kOob),
            senderCertFingerprint = SessionSecretDeriver.encodeBase64Url(senderLan.getLocalCertSha256()),
            senderIp = "127.0.0.1",
            senderPort = port,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = 1024L, // Khác 40960 bytes thực tế!
            relayUrl = mockRelayServer.url("/v1/stream").toString(),
            relayTicketReceiver = derived.relayTicketReceiver
        )

        val result = withTimeout(10_000L) {
            useCase.execute(qrPayload, DeviceProfile("Google", "Pixel", "fp"), completedDir, LanTransferEngine(), tempDirectory = tempDir)
        }
        senderLan.cancel()
        runCatching { sJob.cancel() }

        assertTrue("TOCTOU sai lệch kích thước Manifest vs QR phải bị hủy", result.isFailure)
        val cause = result.exceptionOrNull()?.cause ?: result.exceptionOrNull()
        assertTrue(
            "Lỗi phải là DomainError.ManifestMismatch (0x306), nhận: $cause",
            cause is DomainError.ManifestMismatch || cause?.message?.contains(ErrorCode.ERR_MANIFEST_MISMATCH) == true
        )
        assertEquals("TOCTOU 0x306 không được fallback sang Relay", 0, relayAttachCounter.get())
        assertTrue("completedDir phải trống", completedDir.listFiles()?.isEmpty() == true)
        assertTrue("tempDir phải trống", tempDir.listFiles()?.isEmpty() == true)
    }

    @Test
    fun testRelayPostManifestFileRiskInspector_blocksApkBeforeRequestStream() = runBlocking {
        val srcDir = tempFolder.newFolder("risk_src")
        val completedDir = tempFolder.newFolder("risk_completed")
        val tempDir = tempFolder.newFolder("risk_temp")

        val apkFile = createTestFile(srcDir, "malicious_update.apk", 16 * 1024)
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(apkFile)
        val relayUrl = mockRelayServer.url("/v1/stream").toString()

        val senderRelay = RelayClientEngine()
        val receiverRelay = RelayClientEngine()
        val kOob = SessionSecretDeriver.generateOobSecret()
        val derived = SessionSecretDeriver.deriveFromOobSecret(kOob)

        val senderSession = TransferSession(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = apkFile.length(),
            tempFilePath = apkFile.name,
            manifestJson = """[{"relativePath":"${apkFile.name}","fileSize":${apkFile.length()},"mimeType":"application/vnd.android.package-archive","sha256":"$expectedSha"}]"""
        )

        // ADR-11 [11A]: QR v2 hoàn toàn KHÔNG có fileName
        val qrPayload = SessionQrPayload(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            oobSecret = SessionSecretDeriver.encodeBase64Url(kOob),
            senderCertFingerprint = SessionSecretDeriver.encodeBase64Url(senderRelay.getLocalCertSha256()),
            senderIp = "127.0.0.1",
            channel = TransferChannel.RELAY_E2EE,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = apkFile.length(),
            relayUrl = relayUrl,
            relayTicketReceiver = derived.relayTicketReceiver,
            fileName = "" // Ẩn tên tệp khỏi QR
        )

        val transferRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val useCase = RequestConnectionUseCase(
            transferRepository = transferRepo,
            checkReceiverStorageUseCase = CheckReceiverStorageUseCase(createAuditor(), auditRepo),
            auditRepository = auditRepo,
            relayEngine = receiverRelay
        )

        var inspectedRiskyFiles: List<String> = emptyList()

        val sJob = async(Dispatchers.IO) {
            runCatching {
                RandomAccessFile(apkFile, "r").use { raf ->
                    senderRelay.sendFileViaRelay(
                        relayWsUrl = relayUrl,
                        session = senderSession,
                        fileChannel = raf.channel,
                        expectedSha256 = expectedSha,
                        relayAuthTicket = derived.relayTicketSender,
                        peerTicketHash = derived.peerTicketHash
                    )
                }
            }
        }

        val rJob = async(Dispatchers.IO) {
            useCase.execute(
                payload = qrPayload,
                myProfile = DeviceProfile("Google", "Pixel", "fp"),
                targetDirectory = completedDir,
                lanEngine = LanTransferEngine(),
                tempDirectory = tempDir,
                onManifestRiskCheck = { riskyNames ->
                    inspectedRiskyFiles = riskyNames
                    false // Người dùng từ chối tải tệp .apk nguy hiểm!
                }
            )
        }

        val rResult = withTimeout(10_000L) { rJob.await() }
        withTimeout(10_000L) { sJob.await() }

        assertTrue("Phải dừng tải khi người dùng từ chối cảnh báo FileRiskInspector", rResult.isFailure)
        assertEquals("FileRiskInspector phải phát hiện đúng tên tệp .apk từ SESSION_MANIFEST", listOf("malicious_update.apk"), inspectedRiskyFiles)
        assertTrue("completedDir phải hoàn toàn trống (chưa từng gửi REQUEST_STREAM)", completedDir.listFiles()?.isEmpty() == true)
        assertTrue("tempDir phải hoàn toàn trống", tempDir.listFiles()?.isEmpty() == true)
    }

    @Test
    fun testLanUnreachableWithoutRelay_failsWithoutServerBindError0x203() = runBlocking {
        val completedDir = tempFolder.newFolder("no_relay_completed")
        val tempDir = tempFolder.newFolder("no_relay_temp")
        val senderKeyManager = SoftwareKeyManager().apply { generateDeviceKeyPair() }
        val senderCertFp = senderKeyManager.getDeviceCertificateSha256()!!
        val kOob = SessionSecretDeriver.generateOobSecret()
        val derived = SessionSecretDeriver.deriveFromOobSecret(kOob)
        val deadLanPort = TlsSocketFactory.findAvailablePort()

        val qrPayload = SessionQrPayload(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            oobSecret = SessionSecretDeriver.encodeBase64Url(kOob),
            senderCertFingerprint = SessionSecretDeriver.encodeBase64Url(senderCertFp),
            senderIp = "127.0.0.1",
            senderPort = deadLanPort,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = 1024L,
            itemCount = 1,
            senderDeviceModel = "Pixel 9",
            relayUrl = "",
            relayTicketReceiver = derived.relayTicketReceiver
        )

        val transferRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val useCase = RequestConnectionUseCase(
            transferRepository = transferRepo,
            checkReceiverStorageUseCase = CheckReceiverStorageUseCase(createAuditor(), auditRepo),
            auditRepository = auditRepo,
            relayEngine = RelayClientEngine()
        )

        val reportedCodes = mutableListOf<String>()
        val result = useCase.execute(
            payload = qrPayload,
            myProfile = DeviceProfile("Google", "Pixel", "fp"),
            targetDirectory = completedDir,
            lanEngine = LanTransferEngine(),
            tempDirectory = tempDir,
            callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {}
                override fun onCompleted(transferId: String, finalSha256: String) {}
                override fun onError(errorCode: String, message: String) { reportedCodes.add(errorCode) }
                override fun onStateChanged(newState: com.filetransfer.app.core.transfer.TransferEngineState) {}
            }
        )

        assertTrue(result.isFailure)
        assertFalse("Receiver TCP connect unreachable không được gán mã ERR_SERVER_BIND_ERROR (0x203)", reportedCodes.contains(ErrorCode.ERR_SERVER_BIND_ERROR))
        assertTrue(result.exceptionOrNull()?.message?.contains("Wi-Fi", ignoreCase = true) == true)
    }

    @Test
    fun testLanReconnect3Times_thenFallbackToRelay_resumesFromSharedTempFileAndVerifiesSha256() = runBlocking {
        val srcDir = tempFolder.newFolder("shared_tmp_src")
        val completedDir = tempFolder.newFolder("shared_tmp_completed")
        val tempDir = tempFolder.newFolder("shared_tmp_temp")

        val totalSize = 600 * 1024
        val sourceFile = createTestFile(srcDir, "cross_channel_resume.bin", totalSize)
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val relayUrl = mockRelayServer.url("/v1/stream").toString()

        val senderKeyManager = SoftwareKeyManager()
        val senderRelayEngine = RelayClientEngine(keyManager = senderKeyManager)
        val receiverRelayEngine = RelayClientEngine()
        val senderCertFp = senderRelayEngine.getLocalCertSha256()

        val kOob = SessionSecretDeriver.generateOobSecret()
        val derived = SessionSecretDeriver.deriveFromOobSecret(kOob)
        val deadLanPort = TlsSocketFactory.findAvailablePort()

        // Giả lập trước đó phiên đã nhận 256 KB trên LAN (.tmp) và lưu confirmedOffset = 256 KB
        val resumedOffset = 256 * 1024L
        val legacyLanTemp = File(tempDir, "${derived.sessionId.take(8)}_cross_channel_resume.bin.tmp")
        RandomAccessFile(sourceFile, "r").use { srcRaf ->
            val buf = ByteArray(resumedOffset.toInt())
            srcRaf.readFully(buf)
            legacyLanTemp.writeBytes(buf)
        }

        val transferRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
        transferRepo.createSession(
            TransferSession(
                sessionId = derived.sessionId,
                sessionToken = "",
                direction = TransferDirection.RECEIVER,
                channel = TransferChannel.DIRECT_LAN,
                transferType = TransferType.SINGLE_FILE,
                totalBytes = totalSize.toLong(),
                confirmedOffset = resumedOffset,
                status = SessionStatus.FAILED
            )
        )

        val qrPayload = SessionQrPayload(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            oobSecret = SessionSecretDeriver.encodeBase64Url(kOob),
            senderCertFingerprint = SessionSecretDeriver.encodeBase64Url(senderCertFp),
            senderIp = "127.0.0.1",
            senderPort = deadLanPort,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = totalSize.toLong(),
            itemCount = 1,
            senderDeviceModel = "Pixel 9 Pro",
            relayUrl = relayUrl,
            relayTicketReceiver = derived.relayTicketReceiver
        )

        val senderSession = TransferSession(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = totalSize.toLong(),
            tempFilePath = sourceFile.name
        )

        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val useCase = RequestConnectionUseCase(
            transferRepository = transferRepo,
            checkReceiverStorageUseCase = CheckReceiverStorageUseCase(createAuditor(), auditRepo),
            auditRepository = auditRepo,
            relayEngine = receiverRelayEngine,
            reconnectPolicy = com.filetransfer.app.domain.usecase.transfer.ReconnectPolicy(
                maxLanReconnectAttempts = 3,
                lanReconnectProbeTimeoutMs = 200,
                lanReconnectDelayMs = 10L
            )
        )

        val sJob = async(Dispatchers.IO) {
            RandomAccessFile(sourceFile, "r").use { raf ->
                senderRelayEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = raf.channel,
                    expectedSha256 = expectedSha,
                    relayAuthTicket = derived.relayTicketSender,
                    peerTicketHash = derived.peerTicketHash
                )
            }
        }

        val channelHistory = java.util.Collections.synchronizedList(mutableListOf<TransferChannel>())
        val rResult = withTimeout(10_000L) {
            useCase.execute(
                payload = qrPayload,
                myProfile = DeviceProfile("Google", "Pixel 8", "recv_fp"),
                targetDirectory = completedDir,
                lanEngine = LanTransferEngine(),
                tempDirectory = tempDir,
                isLanReconnect = true,
                callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                    override fun onChannelChanged(channel: TransferChannel) {
                        channelHistory.add(channel)
                    }
                }
            )
        }

        assertTrue("Phải fallback sang Relay thành công sau 3 lần thử LAN", rResult.isSuccess)
        val received = rResult.getOrThrow()
        assertEquals(totalSize.toLong(), received.length())
        assertEquals(expectedSha, Sha256StreamCalculator.calculateFileSha256(received))
        assertEquals(TransferChannel.RELAY_E2EE, channelHistory.lastOrNull())
        val dbSession = transferRepo.getSessionById(derived.sessionId)
        assertEquals(TransferChannel.RELAY_E2EE, dbSession?.channel)
        assertTrue("Phải sinh và lưu relayClientId vào DB", !dbSession?.relayClientId.isNullOrBlank())
        assertTrue(withTimeout(5_000L) { sJob.await() })
    }

    @Test
    fun testLanDisconnectMidTransfer_retriesLanThenFallsBackToRelayAndResumesWithoutWipingTemp() = runBlocking {
        val srcDir = tempFolder.newFolder("lan_stall_src")
        val completedDir = tempFolder.newFolder("lan_stall_completed")
        val tempDir = tempFolder.newFolder("lan_stall_temp")
        val totalSize = 1024 * 1024
        val sourceFile = createTestFile(srcDir, "lan_stall_resume.bin", totalSize)
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)

        val relayUrl = mockRelayServer.url("/v1/stream").toString()
        val sharedSenderKm = SoftwareKeyManager()
        lateinit var senderLanEngine: LanTransferEngine
        val lanGateReader = object : com.filetransfer.app.domain.model.ISourceContentReader {
            override fun openInputStream(source: com.filetransfer.app.domain.model.OutgoingFileSource): java.io.InputStream? {
                val base = com.filetransfer.app.domain.model.LocalFileSourceContentReader.openInputStream(source) ?: return null
                return object : java.io.FilterInputStream(base) {
                    private var readBytes = 0L
                    private var cancelled = false
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (!cancelled && readBytes >= 256 * 1024L) {
                            cancelled = true
                            Thread.sleep(300)
                            senderLanEngine.cancel()
                            Thread.sleep(500)
                        }
                        val n = super.read(b, off, len)
                        if (n > 0) readBytes += n
                        return n
                    }
                }
            }
            override fun openSeekableChannel(source: com.filetransfer.app.domain.model.OutgoingFileSource): com.filetransfer.app.domain.model.SeekableSourceChannel? = null
        }
        senderLanEngine = LanTransferEngine(keyManager = sharedSenderKm, sourceReader = lanGateReader)
        val senderRelayEngine = RelayClientEngine(keyManager = sharedSenderKm)
        val receiverRelayEngine = RelayClientEngine()

        val kOob = SessionSecretDeriver.generateOobSecret()
        val derived = SessionSecretDeriver.deriveFromOobSecret(kOob)
        val port = TlsSocketFactory.findAvailablePort()
        val senderCertSha = senderLanEngine.getLocalCertSha256()

        val qrPayload = SessionQrPayload(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            oobSecret = SessionSecretDeriver.encodeBase64Url(kOob),
            senderCertFingerprint = SessionSecretDeriver.encodeBase64Url(senderCertSha),
            senderIp = "127.0.0.1",
            senderPort = port,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = totalSize.toLong(),
            senderDeviceModel = "Sender-LAN-Drop",
            relayUrl = relayUrl,
            relayTicketSender = derived.relayTicketSender,
            relayTicketReceiver = derived.relayTicketReceiver,
            peerTicketHash = derived.peerTicketHash
        )

        val transferRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val useCase = RequestConnectionUseCase(
            transferRepository = transferRepo,
            checkReceiverStorageUseCase = CheckReceiverStorageUseCase(createAuditor(), auditRepo),
            auditRepository = auditRepo,
            relayEngine = receiverRelayEngine,
            reconnectPolicy = com.filetransfer.app.domain.usecase.transfer.ReconnectPolicy(
                maxLanReconnectAttempts = 3,
                lanReconnectProbeTimeoutMs = 200,
                lanReconnectDelayMs = 10L
            )
        )

        // Lần đầu chạy LAN thật trên localhost, ngắt Sender giữa chừng sau khi gửi > 256KB
        val lanStartedJob = async(Dispatchers.IO) {
            runCatching {
                senderLanEngine.startSenderServer(
                    port = port,
                    sessionToken = derived.sessionToken,
                    file = sourceFile,
                    sessionId = derived.sessionId,
                    expectedSha256 = expectedSha,
                    approvalMode = ApprovalMode.AUTO_ACCEPT
                )
            }
        }
        delay(120)

        val senderRelayJob = async(Dispatchers.IO) {
            val senderSession = TransferSession(
                sessionId = derived.sessionId,
                sessionToken = derived.sessionToken,
                direction = TransferDirection.SENDER,
                channel = TransferChannel.RELAY_E2EE,
                transferType = TransferType.SINGLE_FILE,
                totalBytes = totalSize.toLong(),
                tempFilePath = sourceFile.name
            )
            RandomAccessFile(sourceFile, "r").use { raf ->
                senderRelayEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = raf.channel,
                    expectedSha256 = expectedSha,
                    relayAuthTicket = derived.relayTicketSender,
                    peerTicketHash = derived.peerTicketHash
                )
            }
        }

        val stateHistory = java.util.Collections.synchronizedList(mutableListOf<com.filetransfer.app.core.transfer.TransferEngineState>())
        val channelHistory = java.util.Collections.synchronizedList(mutableListOf<TransferChannel>())
        val rResult = withTimeout(15_000L) {
            useCase.execute(
                payload = qrPayload,
                myProfile = DeviceProfile("Google", "Pixel 8", "recv_fp_stall"),
                targetDirectory = completedDir,
                lanEngine = LanTransferEngine(),
                tempDirectory = tempDir,
                isLanReconnect = false,
                isManualRetry = false,
                callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                    override fun onStateChanged(newState: com.filetransfer.app.core.transfer.TransferEngineState) {
                        stateHistory.add(newState)
                    }
                    override fun onChannelChanged(channel: TransferChannel) {
                        channelHistory.add(channel)
                    }
                }
            )
        }

        lanStartedJob.await()
        assertTrue("Phải tự thử lại LAN rồi fallback sang Relay thành công sau khi ngắt giữa chừng", rResult.isSuccess)
        val received = rResult.getOrThrow()
        assertEquals(totalSize.toLong(), received.length())
        assertEquals(expectedSha, Sha256StreamCalculator.calculateFileSha256(received))
        assertTrue("Phải đi qua trạng thái RECONNECTING trước khi fallback Relay", stateHistory.contains(com.filetransfer.app.core.transfer.TransferEngineState.RECONNECTING))
        assertEquals(TransferChannel.RELAY_E2EE, channelHistory.lastOrNull())
        assertTrue(withTimeout(5_000L) { senderRelayJob.await() })
    }

    @Test
    fun testManualRetryFromRelay_whenLanIsReachable_reprobesAndSwitchesBackToDirectLan() = runBlocking {
        val srcDir = tempFolder.newFolder("reprobe_lan_src")
        val completedDir = tempFolder.newFolder("reprobe_lan_completed")
        val tempDir = tempFolder.newFolder("reprobe_lan_temp")
        val totalSize = 64 * 1024
        val sourceFile = createTestFile(srcDir, "reprobe_lan.bin", totalSize)
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)

        val relayUrl = mockRelayServer.url("/v1/stream").toString()
        val senderLanEngine = LanTransferEngine(keyManager = SoftwareKeyManager())
        val receiverRelayEngine = RelayClientEngine()

        val kOob = SessionSecretDeriver.generateOobSecret()
        val derived = SessionSecretDeriver.deriveFromOobSecret(kOob)
        val port = TlsSocketFactory.findAvailablePort()
        val senderCertSha = senderLanEngine.getLocalCertSha256()

        val qrPayload = SessionQrPayload(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            oobSecret = SessionSecretDeriver.encodeBase64Url(kOob),
            senderCertFingerprint = SessionSecretDeriver.encodeBase64Url(senderCertSha),
            senderIp = "127.0.0.1",
            senderPort = port,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = totalSize.toLong(),
            senderDeviceModel = "Sender-LAN-Back",
            relayUrl = relayUrl,
            relayTicketSender = derived.relayTicketSender,
            relayTicketReceiver = derived.relayTicketReceiver,
            peerTicketHash = derived.peerTicketHash
        )

        val transferRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
        // Giả lập phiên trước đó đã fallback sang Relay và rớt giữa chừng
        transferRepo.createSession(
            TransferSession(
                sessionId = derived.sessionId,
                sessionToken = "",
                direction = TransferDirection.RECEIVER,
                channel = TransferChannel.RELAY_E2EE,
                transferType = TransferType.SINGLE_FILE,
                totalBytes = totalSize.toLong(),
                confirmedOffset = 0L,
                status = SessionStatus.FAILED
            )
        )
        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val useCase = RequestConnectionUseCase(
            transferRepository = transferRepo,
            checkReceiverStorageUseCase = CheckReceiverStorageUseCase(createAuditor(), auditRepo),
            auditRepository = auditRepo,
            relayEngine = receiverRelayEngine,
            reconnectPolicy = com.filetransfer.app.domain.usecase.transfer.ReconnectPolicy(
                maxLanReconnectAttempts = 2,
                lanReconnectProbeTimeoutMs = 500,
                lanReconnectDelayMs = 10L,
                lanFastReprobeTimeoutMs = 1500
            )
        )

        val ready = CompletableDeferred<Unit>()
        val lanServerJob = async(Dispatchers.IO) {
            runCatching {
                senderLanEngine.startSenderServer(
                    port = port,
                    sessionToken = derived.sessionToken,
                    file = sourceFile,
                    sessionId = derived.sessionId,
                    expectedSha256 = expectedSha,
                    approvalMode = ApprovalMode.AUTO_ACCEPT,
                    onReady = { ready.complete(Unit) }
                )
            }
        }
        ready.await()

        val channelHistory = java.util.Collections.synchronizedList(mutableListOf<TransferChannel>())
        val res = withTimeout(10_000L) {
            useCase.execute(
                payload = qrPayload,
                myProfile = DeviceProfile("Google", "Pixel 8", "recv_fp_reprobe"),
                targetDirectory = completedDir,
                lanEngine = LanTransferEngine(),
                tempDirectory = tempDir,
                isLanReconnect = false,
                isManualRetry = true,
                callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                    override fun onChannelChanged(channel: TransferChannel) {
                        channelHistory.add(channel)
                    }
                }
            )
        }

        assertTrue("Phải dò nhanh LAN thành công và chuyển về DIRECT_LAN", res.isSuccess)
        assertEquals(TransferChannel.DIRECT_LAN, channelHistory.lastOrNull())
        assertEquals("Không được chạm lại Relay khi LAN reprobe đã thông", 0, relayAttachCounter.get())
        assertEquals(expectedSha, Sha256StreamCalculator.calculateFileSha256(res.getOrThrow()))
        senderLanEngine.cancel()
        runCatching { lanServerJob.cancel() }
        Unit
    }

    @Test
    fun testSenderCancelsDuringRelayTransfer_propagatesCancelledStateAndSessionStatus() = runBlocking {
        val srcDir = tempFolder.newFolder("relay_cancel_src")
        val completedDir = tempFolder.newFolder("relay_cancel_completed")
        val tempDir = tempFolder.newFolder("relay_cancel_temp")
        val totalSize = 512 * 1024
        val sourceFile = createTestFile(srcDir, "relay_cancel.bin", totalSize)
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)

        val relayUrl = mockRelayServer.url("/v1/stream").toString()
        val sharedSenderKm = SoftwareKeyManager()
        lateinit var senderRelayEngine: RelayClientEngine
        val throttledReader = object : com.filetransfer.app.domain.model.ISourceContentReader {
            override fun openInputStream(source: com.filetransfer.app.domain.model.OutgoingFileSource): java.io.InputStream? {
                val base = com.filetransfer.app.domain.model.LocalFileSourceContentReader.openInputStream(source) ?: return null
                return object : java.io.FilterInputStream(base) {
                    private var bytesRead = 0L
                    private var revoked = false
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (!revoked && bytesRead >= 64 * 1024L) {
                            revoked = true
                            Thread.sleep(150)
                            senderRelayEngine.cancel()
                            Thread.sleep(300)
                        }
                        val n = super.read(b, off, len)
                        if (n > 0) bytesRead += n
                        return n
                    }
                }
            }
            override fun openSeekableChannel(source: com.filetransfer.app.domain.model.OutgoingFileSource): com.filetransfer.app.domain.model.SeekableSourceChannel? = null
        }
        senderRelayEngine = RelayClientEngine(keyManager = sharedSenderKm, sourceReader = throttledReader)
        val receiverRelayEngine = RelayClientEngine()

        val kOob = SessionSecretDeriver.generateOobSecret()
        val derived = SessionSecretDeriver.deriveFromOobSecret(kOob)
        val senderCertSha = senderRelayEngine.getLocalCertSha256()

        val qrPayload = SessionQrPayload(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            oobSecret = SessionSecretDeriver.encodeBase64Url(kOob),
            senderCertFingerprint = SessionSecretDeriver.encodeBase64Url(senderCertSha),
            senderIp = "",
            senderPort = 0,
            channel = TransferChannel.RELAY_E2EE,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = totalSize.toLong(),
            senderDeviceModel = "Sender-Relay-Cancel",
            relayUrl = relayUrl,
            relayTicketSender = derived.relayTicketSender,
            relayTicketReceiver = derived.relayTicketReceiver,
            peerTicketHash = derived.peerTicketHash
        )

        val transferRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val useCase = RequestConnectionUseCase(
            transferRepository = transferRepo,
            checkReceiverStorageUseCase = CheckReceiverStorageUseCase(createAuditor(), auditRepo),
            auditRepository = auditRepo,
            relayEngine = receiverRelayEngine
        )

        val senderRelayJob = async(Dispatchers.IO) {
            runCatching {
                senderRelayEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = TransferSession(
                        sessionId = derived.sessionId,
                        sessionToken = derived.sessionToken,
                        direction = TransferDirection.SENDER,
                        channel = TransferChannel.RELAY_E2EE,
                        transferType = TransferType.SINGLE_FILE,
                        totalBytes = totalSize.toLong()
                    ),
                    expectedSha256 = expectedSha,
                    sources = listOf(com.filetransfer.app.domain.model.OutgoingFileSource.fromFile(sourceFile)),
                    relayAuthTicket = derived.relayTicketSender,
                    peerTicketHash = derived.peerTicketHash
                )
            }
        }

        val stateHistory = java.util.Collections.synchronizedList(mutableListOf<com.filetransfer.app.core.transfer.TransferEngineState>())
        val rResult = withTimeout(12_000L) {
            useCase.execute(
                payload = qrPayload,
                myProfile = DeviceProfile("Google", "Pixel 8", "recv_fp_cancel"),
                targetDirectory = completedDir,
                lanEngine = LanTransferEngine(),
                tempDirectory = tempDir,
                callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                    override fun onStateChanged(newState: com.filetransfer.app.core.transfer.TransferEngineState) {
                        stateHistory.add(newState)
                    }
                }
            )
        }

        senderRelayJob.await()
        assertTrue("Receiver phải kết thúc với lỗi hủy phiên", rResult.isFailure)
        assertTrue(
            "Lỗi trả về phải là CancellationException để UI không hiện màn hình Retry",
            rResult.exceptionOrNull() is kotlinx.coroutines.CancellationException
        )
        assertEquals(
            "Trạng thái cuối cùng báo lên UI phải là CANCELLED",
            com.filetransfer.app.core.transfer.TransferEngineState.CANCELLED,
            stateHistory.lastOrNull()
        )
        assertEquals(
            "DB phải ghi nhận SessionStatus.CANCELLED thay vì FAILED",
            SessionStatus.CANCELLED,
            transferRepo.getSessionById(derived.sessionId)?.status
        )
    }
}
