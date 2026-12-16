package com.filetransfer.app.core.transfer.relay

import com.filetransfer.app.core.network.relay.AttachStreamRequest
import com.filetransfer.app.core.network.relay.AttachStreamResponse
import com.filetransfer.app.core.protocol.ChunkFrame
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.core.transfer.TransferProgressCallback
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.security.SessionSecretDeriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Kiểm thử tích hợp tự động cho Động cơ Truyền tải Relay và Mã hóa Đầu cuối E2EE
 * qua MockWebServer WebSocket Bridge trên JVM.
 */
class RelayClientEngineIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var mockWebServer: MockWebServer

    private val capturedBinaryFrames = CopyOnWriteArrayList<ByteArray>()
    private val capturedAttachRequests = CopyOnWriteArrayList<AttachStreamRequest>()

    @Before
    fun setUp() {
        mockWebServer = MockWebServer()
        capturedBinaryFrames.clear()
        capturedAttachRequests.clear()
    }

    @After
    fun tearDown() {
        try {
            mockWebServer.shutdown()
        } catch (_: Exception) {}
    }

    /**
     * Thiết lập Dispatcher cho MockWebServer để đóng vai trò In-Memory Relay Server
     * ghép cặp hai kết nối Sender và Receiver qua cùng một streamId.
     */
    private fun setupMockRelayServer() {
        class BridgePair {
            var senderSocket: WebSocket? = null
            var receiverSocket: WebSocket? = null
            val pendingForSender = mutableListOf<Any>()
            val pendingForReceiver = mutableListOf<Any>()
        }

        val bridges = ConcurrentHashMap<String, BridgePair>()

        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val listener = object : WebSocketListener() {
                    private var currentSocket: WebSocket? = null
                    private var currentRole: String? = null
                    private var currentStreamId: String? = null

                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        currentSocket = webSocket
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (currentRole == null && text.contains("ATTACH_STREAM")) {
                            val attachReq = AttachStreamRequest.fromJson(text)
                            capturedAttachRequests.add(attachReq)
                            currentRole = attachReq.role
                            currentStreamId = attachReq.streamId

                            val pair = bridges.computeIfAbsent(attachReq.streamId) { BridgePair() }
                            val pendingToFlush = mutableListOf<Any>()

                            synchronized(pair) {
                                if (attachReq.role == "SENDER") {
                                    pair.senderSocket = webSocket
                                    pendingToFlush.addAll(pair.pendingForSender)
                                    pair.pendingForSender.clear()
                                } else {
                                    pair.receiverSocket = webSocket
                                    pendingToFlush.addAll(pair.pendingForReceiver)
                                    pair.pendingForReceiver.clear()
                                }
                            }

                            // Phản hồi ATTACHED
                            val resp = AttachStreamResponse(
                                status = "ATTACHED",
                                streamId = attachReq.streamId,
                                role = attachReq.role,
                                message = "OK"
                            )
                            webSocket.send(resp.toJson())

                            for (item in pendingToFlush) {
                                if (item is String) {
                                    webSocket.send(item)
                                } else if (item is ByteString) {
                                    webSocket.send(item)
                                }
                            }
                            return
                        }

                        // Chuyển tiếp text sang socket đối diện
                        currentStreamId?.let { sId ->
                            val pair = bridges[sId] ?: return@let
                            synchronized(pair) {
                                val peer = if (currentRole == "SENDER") pair.receiverSocket else pair.senderSocket
                                if (peer != null) {
                                    peer.send(text)
                                } else {
                                    val pendingList = if (currentRole == "SENDER") pair.pendingForReceiver else pair.pendingForSender
                                    pendingList.add(text)
                                }
                            }
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val byteArray = bytes.toByteArray()
                        capturedBinaryFrames.add(byteArray)

                        // Chuyển tiếp binary sang socket đối diện
                        currentStreamId?.let { sId ->
                            val pair = bridges[sId] ?: return@let
                            synchronized(pair) {
                                val peer = if (currentRole == "SENDER") pair.receiverSocket else pair.senderSocket
                                if (peer != null) {
                                    peer.send(bytes)
                                } else {
                                    val pendingList = if (currentRole == "SENDER") pair.pendingForReceiver else pair.pendingForSender
                                    pendingList.add(bytes)
                                }
                            }
                        }
                    }

                    private fun closePeerIfCurrent(code: Int, reason: String) {
                        currentStreamId?.let { sId ->
                            val pair = bridges[sId] ?: return@let
                            val peer = synchronized(pair) {
                                val isCurrent = if (currentRole == "SENDER") {
                                    pair.senderSocket === currentSocket
                                } else {
                                    pair.receiverSocket === currentSocket
                                }
                                if (!isCurrent) return@synchronized null
                                if (currentRole == "SENDER") pair.senderSocket = null else pair.receiverSocket = null
                                val target = if (currentRole == "SENDER") pair.receiverSocket else pair.senderSocket
                                if (currentRole == "SENDER") pair.receiverSocket = null else pair.senderSocket = null
                                target
                            }
                            runCatching { peer?.close(code, reason) }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        runCatching { webSocket.close(code, reason) }
                        closePeerIfCurrent(1000, "Peer closing")
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        closePeerIfCurrent(1000, "Peer closed")
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        closePeerIfCurrent(1011, "Peer failure")
                    }
                }

                return MockResponse().withWebSocketUpgrade(listener)
            }
        }

        mockWebServer.start()
    }

    @Test
    fun testSuccessfulFileTransferThroughRelayWithE2EE() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val sessionToken = "relay-e2ee-secret-token"
        val sessionId = UUID.randomUUID().toString()

        // 1. Tạo tệp nguồn 128KB với dữ liệu ngẫu nhiên
        val sourceFile = tempFolder.newFile("source_secret_document.dat")
        val sourceData = ByteArray(128 * 1024) { (it % 251).toByte() }
        val secretMessage = "filetransfer_SUPER_CONFIDENTIAL_KEY_DATA_2026"
        System.arraycopy(secretMessage.toByteArray(), 0, sourceData, 100, secretMessage.length)

        RandomAccessFile(sourceFile, "rw").use { it.write(sourceData) }

        val expectedSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "received_secret_document.dat")

        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = sessionToken,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )

        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = sessionToken,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        val senderStates = mutableListOf<TransferEngineState>()
        val receiverStates = mutableListOf<TransferEngineState>()

        val senderCallback = object : TransferProgressCallback {
            override fun onStateChanged(newState: TransferEngineState) {
                senderStates.add(newState)
            }
        }

        val receiverCallback = object : TransferProgressCallback {
            override fun onStateChanged(newState: TransferEngineState) {
                receiverStates.add(newState)
            }
        }

        // Chạy đồng thời Sender và Receiver
        val senderJob = async {
            FileInputStream(sourceFile).channel.use { channel ->
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = channel,
                    expectedSha256 = expectedSha256,
                    callback = senderCallback
                )
            }
        }

        val receiverJob = async {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = expectedSha256,
                expectedSenderCertSha256 = expectedSenderFp,
                callback = receiverCallback
            )
        }

        val senderResult = senderJob.await()
        val receiverResult = receiverJob.await()

        assertTrue("Bên gửi phải hoàn tất thành công", senderResult)
        assertTrue("Bên nhận phải hoàn tất thành công", receiverResult != null)
        assertTrue("Tệp đích phải tồn tại", targetFile.exists())
        assertEquals("Kích thước tệp phải bằng nhau", sourceFile.length(), targetFile.length())

        val actualSha256 = Sha256StreamCalculator.calculateFileSha256(targetFile)
        assertEquals("Mã băm SHA-256 phải khớp 100%", expectedSha256, actualSha256)

        // Kiểm tra cam kết Zero-Knowledge & TLS E2EE: Không có plaintext hay frame 0x53 0x44 trần trên WebSocket
        assertTrue("Phải ghi nhận bản ghi TLS nhị phân qua Relay", capturedBinaryFrames.isNotEmpty())
        for (frame in capturedBinaryFrames) {
            val frameContainsSecret = String(frame, StandardCharsets.ISO_8859_1).contains(secretMessage)
            assertFalse("Gói tin trên WebSocket bị lộ chuỗi plaintext! Vi phạm E2EE Zero-Knowledge!", frameContainsSecret)
            val isRawProtocolMagic = frame.size >= 2 && frame[0] == 0x53.toByte() && frame[1] == 0x44.toByte()
            assertFalse("Không được gửi khung tin giao thức trần (0x53 0x44) ngoài lớp TLS!", isRawProtocolMagic)
        }
    }

    @Test
    fun testPeerInvalidSessionTokenRejected() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val sessionId = UUID.randomUUID().toString()
        val correctToken = "valid-token-123456"
        val wrongToken = "invalid-token-654321"

        val sourceFile = tempFolder.newFile("test_source.dat")
        RandomAccessFile(sourceFile, "rw").use { it.write(ByteArray(1024)) }
        val targetFile = File(tempFolder.root, "test_target.dat")

        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = correctToken,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = 1024L,
            confirmedOffset = 0L
        )

        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = wrongToken,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = 1024L,
            confirmedOffset = 0L
        )

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        val senderJob = async {
            try {
                FileInputStream(sourceFile).channel.use { channel ->
                    senderEngine.sendFileViaRelay(
                        relayWsUrl = relayUrl,
                        session = senderSession,
                        fileChannel = channel,
                        expectedSha256 = "dummyHash"
                    )
                }
            } catch (e: Exception) {
                e
            }
        }

        val receiverJob = async {
            try {
                receiverEngine.receiveFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = receiverSession,
                    targetFile = targetFile,
                    expectedSha256 = "dummyHash",
                    expectedSenderCertSha256 = expectedSenderFp
                )
            } catch (e: Exception) {
                e
            }
        }

        val resSender = senderJob.await()
        val resReceiver = receiverJob.await()

        assertTrue("Sender phải ném DomainError.InvalidCredential (0x101)", resSender is DomainError.InvalidCredential)
        assertTrue("Receiver phải nhận từ chối 0x101", resReceiver is DomainError.InvalidCredential || resReceiver is Exception)
    }

    @Test
    fun testChecksumMismatchTriggersSafeFileDeleter() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val sessionId = UUID.randomUUID().toString()
        val sessionToken = "corrupt-token"

        val sourceFile = tempFolder.newFile("source_corrupted.dat")
        val sourceData = ByteArray(32 * 1024) { 0x55.toByte() }
        RandomAccessFile(sourceFile, "rw").use { it.write(sourceData) }

        val wrongExpectedSha256 = "0000000000000000000000000000000000000000000000000000000000000000"
        val targetFile = File(tempFolder.root, "corrupted_target.dat")

        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = sessionToken,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )

        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = sessionToken,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        val senderJob = async {
            FileInputStream(sourceFile).channel.use { channel ->
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = channel,
                    expectedSha256 = wrongExpectedSha256
                )
            }
        }

        val receiverJob = async {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = wrongExpectedSha256,
                expectedSenderCertSha256 = expectedSenderFp
            )
        }

        val senderSuccess = senderJob.await()
        val receiverSuccess = receiverJob.await()

        assertNull("Bên nhận phải từ chối khi sai SHA-256", receiverSuccess)
        assertFalse("Bên gửi phải ghi nhận thất bại từ verify result", senderSuccess)
        assertFalse("Tệp đích chính thức không được phép tồn tại", targetFile.exists())

        // Tệp tạm .part phải bị SafeFileDeleter tiêu hủy
        val partFile = File(tempFolder.root, "${targetFile.name}.part")
        assertFalse("Tệp .part phải bị tiêu hủy hoàn toàn", partFile.exists())
    }

    @Test
    fun testRetryMechanismWhenRelayTemporarilyDown() = runBlocking {
        // Đặt URL tới cổng không ai lắng nghe
        val deadUrl = "ws://127.0.0.1:49999/v1/stream"
        val sessionId = UUID.randomUUID().toString()

        val sourceFile = tempFolder.newFile("dummy.dat")
        RandomAccessFile(sourceFile, "rw").use { it.write(ByteArray(100)) }

        val session = TransferSession(
            sessionId = sessionId,
            sessionToken = "retry-token",
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = 100L,
            confirmedOffset = 0L
        )

        val engine = RelayClientEngine()
        var retryCount = 0
        val callback = object : TransferProgressCallback {
            override fun onError(errorCode: String, message: String) {
                if (errorCode == "0x201") retryCount++
            }
        }

        assertThrows(Exception::class.java) {
            runBlocking {
                FileInputStream(sourceFile).channel.use { channel ->
                    engine.sendFileViaRelayWithRetry(
                        relayWsUrl = deadUrl,
                        session = session,
                        fileChannel = channel,
                        expectedSha256 = "dummyHash",
                        callback = callback,
                        maxRetries = 2
                    )
                }
            }
        }

        assertTrue("Phải kích hoạt thử lại ít nhất 2 lần", retryCount >= 2)
    }

    @Test
    fun testDerivedOobTicketsBindRelayStreamWithoutBlockingSasDialog() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val kOob = SessionSecretDeriver.generateOobSecret()
        val derived = SessionSecretDeriver.deriveFromOobSecret(kOob)

        val sourceFile = tempFolder.newFile("verify_code_source.dat")
        RandomAccessFile(sourceFile, "rw").use { it.write(ByteArray(1024) { 0x33 }) }
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "verify_code_target.dat")

        val senderSession = TransferSession(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = 1024L,
            confirmedOffset = 0L
        )
        val receiverSession = TransferSession(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = 1024L,
            confirmedOffset = 0L
        )

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val senderFp = senderEngine.getLocalCertSha256()

        val senderJob = async {
            FileInputStream(sourceFile).channel.use { channel ->
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = channel,
                    expectedSha256 = expectedSha,
                    relayAuthTicket = derived.relayTicketSender,
                    peerTicketHash = derived.peerTicketHash
                )
            }
        }
        val receiverJob = async {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = expectedSha,
                relayAuthTicket = derived.relayTicketReceiver,
                expectedSenderCertSha256 = senderFp
            )
        }

        assertTrue(senderJob.await())
        assertNotNull(receiverJob.await())
        assertEquals(expectedSha, Sha256StreamCalculator.calculateFileSha256(targetFile))

        // ADR-08 [8B]: Xác minh cặp vé một chiều được gửi đúng trong ATTACH_STREAM
        val senderAttach = capturedAttachRequests.firstOrNull { it.role == "SENDER" }
        val receiverAttach = capturedAttachRequests.firstOrNull { it.role == "RECEIVER" }
        assertNotNull(senderAttach)
        assertNotNull(receiverAttach)
        assertEquals(derived.relayTicketSender, senderAttach?.authTicket)
        assertEquals(derived.peerTicketHash, senderAttach?.peerTicketHash)
        assertEquals(derived.relayTicketReceiver, receiverAttach?.authTicket)
        assertNull(receiverAttach?.peerTicketHash)
        assertNotEquals("Vé Sender và Receiver không được phép trùng nhau", senderAttach?.authTicket, receiverAttach?.authTicket)
    }

    @Test
    fun testResumeFromCheckpointOnRetry() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val sessionId = UUID.randomUUID().toString()
        val sessionToken = "token_resume"

        val totalSize = 128 * 1024 // 128KB
        val sourceFile = tempFolder.newFile("resume_source.dat")
        val sourceData = ByteArray(totalSize) { (it % 199).toByte() }
        RandomAccessFile(sourceFile, "rw").use { it.write(sourceData) }

        val expectedSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "resume_target.dat")

        // Giả lập receiver đã có 64KB đầu tiên trong tệp .part trước khi bị ngắt kết nối
        val halfSize = 64 * 1024
        val partFile = File(tempFolder.root, "${targetFile.name}.part")
        RandomAccessFile(partFile, "rw").use {
            it.write(sourceData, 0, halfSize)
        }

        // Fake DAO lưu mốc confirmedOffset = 64KB
        val fakeDao = object : com.filetransfer.app.data.local.db.dao.TransferSessionDao {
            var offset = halfSize.toLong()
            override suspend fun insertSession(session: com.filetransfer.app.data.local.db.entity.TransferSessionEntity): Long = 1L
            override fun observeSessionById(sessionId: String): kotlinx.coroutines.flow.Flow<com.filetransfer.app.data.local.db.entity.TransferSessionEntity?> = kotlinx.coroutines.flow.emptyFlow()
            override suspend fun findByToken(token: String): com.filetransfer.app.data.local.db.entity.TransferSessionEntity? = null
            override suspend fun updateCheckpoint(sessionId: String, offset: Long): Int {
                this.offset = offset
                return 1
            }
            override suspend fun updateApprovalMode(sessionId: String, mode: String): Int = 1
            override suspend fun updatePeerInfo(sessionId: String, peerModel: String, peerFingerprint: String): Int = 1
            override suspend fun updateSessionFile(sessionId: String, filePath: String): Int = 1
            override suspend fun updateSessionManifest(sessionId: String, manifestJson: String): Int = 1
            override suspend fun updateSessionStatus(sessionId: String, status: String, completedAt: Long?, errorCode: String?): Int = 1
            override suspend fun getSessionById(sessionId: String): com.filetransfer.app.data.local.db.entity.TransferSessionEntity? {
                return com.filetransfer.app.data.local.db.entity.TransferSessionEntity(
                    sessionId = sessionId,
                    sessionToken = "token_resume",
                    direction = "OUTGOING",
                    channel = "RELAY_E2EE",
                    peerDeviceModel = "TestModel",
                    peerFingerprint = "fp_peer",
                    status = "TRANSFERRING",
                    totalBytes = totalSize.toLong(),
                    confirmedOffset = offset,
                    tempFilePath = "/tmp/resume.part",
                    startedAt = 0L
                )
            }
            override fun getActiveSessions(): kotlinx.coroutines.flow.Flow<List<com.filetransfer.app.data.local.db.entity.TransferSessionEntity>> = kotlinx.coroutines.flow.emptyFlow()
            override fun getAllSessions(): kotlinx.coroutines.flow.Flow<List<com.filetransfer.app.data.local.db.entity.TransferSessionEntity>> = kotlinx.coroutines.flow.emptyFlow()
            override suspend fun deleteSession(sessionId: String): Int = 1
            override suspend fun updateSessionChannel(sessionId: String, channel: String): Int = 1
            override suspend fun updateRelayClientId(sessionId: String, relayClientId: String): Int = 1
            override suspend fun markExportedToDownloads(sessionId: String, exported: Boolean): Int = 1
            override suspend fun closeSessionWithOutcome(sessionId: String, status: String, completedAt: Long?, closeReason: String?, errorCode: String?): Int = 1
        }

        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = sessionToken,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = totalSize.toLong(),
            confirmedOffset = 0L // Tham số session ban đầu là 0L, nhưng DAO có 64KB
        )

        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = sessionToken,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = totalSize.toLong(),
            confirmedOffset = 0L
        )

        val senderEngine = RelayClientEngine(sessionDao = fakeDao)
        val receiverEngine = RelayClientEngine(sessionDao = fakeDao)
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        val senderJob = async {
            FileInputStream(sourceFile).channel.use { channel ->
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = channel,
                    expectedSha256 = expectedSha256
                )
            }
        }

        val receiverJob = async {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = expectedSha256,
                expectedSenderCertSha256 = expectedSenderFp
            )
        }

        val sRes = senderJob.await()
        val rRes = receiverJob.await()

        assertTrue("Sender phải hoàn tất thành công", sRes)
        assertTrue("Receiver phải hoàn tất thành công", rRes != null)
        assertTrue("Tệp đích phải tồn tại", targetFile.exists())
        assertEquals("Kích thước tệp hoàn chỉnh phải là 128KB", totalSize.toLong(), targetFile.length())
        assertEquals("Mã băm hoàn chỉnh phải khớp 100%", expectedSha256, Sha256StreamCalculator.calculateFileSha256(targetFile))
    }

    @Test
    fun testSuccessfulFileTransferThroughRelayWithoutTeamCredentials() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val token = "e2ee-session-token-stage3-999"
        val sessionId = UUID.randomUUID().toString()

        val sourceFile = tempFolder.newFile("source_stage3_relay.dat")
        val sourceData = ByteArray(64 * 1024) { (it % 256).toByte() }
        RandomAccessFile(sourceFile, "rw").use { it.write(sourceData) }

        val expectedSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "received_stage3_relay.dat")

        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )

        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        val senderJob = async {
            FileInputStream(sourceFile).channel.use { channel ->
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = channel,
                    expectedSha256 = expectedSha256
                )
            }
        }

        val receiverJob = async {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = expectedSha256,
                expectedSenderCertSha256 = expectedSenderFp
            )
        }

        val sRes = senderJob.await()
        val rRes = receiverJob.await()

        assertTrue("Sender không dùng Team credential phải hoàn tất thành công", sRes)
        assertTrue("Receiver không dùng Team credential phải hoàn tất thành công", rRes != null)
        assertTrue("Tệp đích nhận qua Relay phải tồn tại", targetFile.exists())
        assertEquals(sourceFile.length(), targetFile.length())
        assertEquals(expectedSha256, Sha256StreamCalculator.calculateFileSha256(targetFile))
    }

    @Test
    fun testPeerValidatorAndOnPeerConnectedCalledInRelaySessionTokenMode() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val token = "secret-token-xyz-123"
        val sessionId = UUID.randomUUID().toString()

        val sourceFile = tempFolder.newFile("pv_source.dat")
        val content = "Peer validator and onPeerConnected test content".toByteArray()
        FileOutputStream(sourceFile).use { it.write(content) }
        val expectedSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "pv_target.dat")

        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )

        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()
        val expectedReceiverFpHex = receiverEngine.getLocalCertSha256().joinToString("") { "%02x".format(it) }

        var peerValidatorCalled = false
        var validatorReceivedFp = ""
        var onPeerConnectedCalled = false
        var connectedPeerFingerprint = ""

        val senderJob = async {
            FileInputStream(sourceFile).channel.use { channel ->
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = channel,
                    expectedSha256 = expectedSha256,
                    peerValidator = { authPayload ->
                        peerValidatorCalled = true
                        validatorReceivedFp = authPayload.deviceFingerprint
                        true // Approve
                    },
                    onPeerConnected = { peerProfile ->
                        onPeerConnectedCalled = true
                        connectedPeerFingerprint = peerProfile.fingerprint
                    }
                )
            }
        }

        val receiverJob = async {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = expectedSha256,
                expectedSenderCertSha256 = expectedSenderFp
            )
        }

        val sRes = senderJob.await()
        val rRes = receiverJob.await()

        assertTrue("Sender phải hoàn tất thành công khi được phê duyệt", sRes)
        assertTrue("Receiver phải hoàn tất thành công", rRes != null)
        assertTrue("peerValidator phải được kích hoạt ngay cả khi sessionToken khớp", peerValidatorCalled)
        assertTrue("onPeerConnected phải được gọi lên UI", onPeerConnectedCalled)
        assertNotEquals("Không được phép còn chuỗi giả định 'receiver_fp'", "receiver_fp", connectedPeerFingerprint)
        assertEquals("Fingerprint truyền vào peerValidator phải là dấu vân tay mTLS thật của Receiver", expectedReceiverFpHex, validatorReceivedFp)
        assertEquals("Fingerprint truyền vào onPeerConnected phải là dấu vân tay mTLS thật của Receiver", expectedReceiverFpHex, connectedPeerFingerprint)
    }

    @Test
    fun testReceiveFileViaRelayUsesManifestFileSizeInsteadOfSessionTotalBytes() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val token = "token-batch-diff-size"
        val sessionId = UUID.randomUUID().toString()

        val sourceFile = tempFolder.newFile("manifest_size_source.zip")
        val content = "Simulated compressed batch zip stream".toByteArray()
        FileOutputStream(sourceFile).use { it.write(content) }
        val compressedLength = sourceFile.length() // e.g. 37 bytes
        val uncompressedRawSum = 2_000_000L // Giả lập tổng thô từ QR code lớn hơn rất nhiều!
        val expectedSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "manifest_size_target.zip")

        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = compressedLength, // Sender gửi payload nén thực tế
            confirmedOffset = 0L
        )

        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = uncompressedRawSum, // Receiver mang session.totalBytes từ QR lớn hơn
            confirmedOffset = 0L
        )

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        val senderJob = async {
            FileInputStream(sourceFile).channel.use { channel ->
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = channel,
                    expectedSha256 = expectedSha256
                )
            }
        }

        val receiverJob = async {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = expectedSha256,
                expectedSenderCertSha256 = expectedSenderFp
            )
        }

        val sRes = senderJob.await()
        val rRes = receiverJob.await()

        assertTrue("Sender phải hoàn tất", sRes)
        assertTrue("Receiver phải hoàn tất dựa trên manifest.fileSize mà không bị treo deadlock", rRes != null)
        assertTrue(targetFile.exists())
        assertEquals(compressedLength, targetFile.length())
    }

    @Test
    fun testRelayPeerRejectionSendsErrorAlertToReceiver() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val token = "reject-token-123"
        val sessionId = UUID.randomUUID().toString()

        val sourceFile = tempFolder.newFile("rej_source.dat")
        FileOutputStream(sourceFile).use { it.write("secret content".toByteArray()) }
        val targetFile = File(tempFolder.root, "rej_target.dat")

        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )

        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        var receiverErrorMessage = ""
        val receiverCallback = object : TransferProgressCallback {
            override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {}
            override fun onStateChanged(newState: TransferEngineState) {}
            override fun onError(errorCode: String, message: String) {
                receiverErrorMessage = message
            }
        }

        val senderJob = async {
            try {
                FileInputStream(sourceFile).channel.use { channel ->
                    senderEngine.sendFileViaRelay(
                        relayWsUrl = relayUrl,
                        session = senderSession,
                        fileChannel = channel,
                        expectedSha256 = "",
                        peerValidator = { false } // REJECT!
                    )
                }
            } catch (e: Exception) {
                e
            }
        }

        val receiverJob = async {
            try {
                receiverEngine.receiveFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = receiverSession,
                    targetFile = targetFile,
                    expectedSha256 = "",
                    expectedSenderCertSha256 = expectedSenderFp,
                    callback = receiverCallback
                )
            } catch (e: Exception) {
                e
            }
        }

        val senderEx = senderJob.await()
        val receiverEx = receiverJob.await()

        assertTrue("Sender phải ném DomainError.DeviceRejected (0x102)", senderEx is DomainError.DeviceRejected)
        assertTrue("Receiver phải ném DomainError.DeviceRejected (0x102)", receiverEx is DomainError.DeviceRejected)
        assertTrue(
            "Receiver phải nhận được thông báo từ chối",
            receiverErrorMessage.contains("từ chối", ignoreCase = true) ||
                (receiverEx as Exception).message?.contains("0x102", ignoreCase = true) == true
        )
    }

    @Test
    fun testVerifyRelayCapability_attached_returnsTrue() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()
        val engine = RelayClientEngine()

        val result = engine.verifyRelayCapability(relayUrl, timeoutMs = 2000L)
        assertTrue("Relay trả ATTACHED phải xác nhận khả dụng", result)
    }

    @Test
    fun testVerifyRelayCapability_unreachableOrError_returnsFalse() = runBlocking {
        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        webSocket.send(AttachStreamResponse(status = "ERROR", message = "Quá tải").toJson())
                    }
                })
            }
        }
        val errorUrl = mockWebServer.url("/v1/stream").toString()
        val engine = RelayClientEngine()

        assertFalse("Relay trả ERROR phải bị từ chối", engine.verifyRelayCapability(errorUrl, timeoutMs = 1500L))
        assertFalse("Relay URL không tồn tại phải trả false", engine.verifyRelayCapability("ws://127.0.0.1:1/v1/stream", timeoutMs = 500L))
    }

    @Test
    fun testSelectAvailableRelay_skipsDeadAndSelectsBackup() = runBlocking {
        setupMockRelayServer()
        val liveBackupUrl = mockWebServer.url("/v1/stream").toString()
        val deadPrimaryUrl = "ws://127.0.0.1:1/v1/stream"
        val engine = RelayClientEngine()

        val selected = engine.selectAvailableRelay(
            candidates = listOf(deadPrimaryUrl, liveBackupUrl),
            timeoutMs = 1500L
        )
        assertEquals("Phải tự động fallback chọn URL dự phòng đang sống", liveBackupUrl, selected)
    }

    @Test
    fun testRelayBatchFilesSequentialStream() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val batchDir = tempFolder.newFolder("batch_test_dir")
        val f1 = File(batchDir, "photo1.txt").apply { writeText("Hello batch file 1") }
        val f2 = File(batchDir, "doc2.txt").apply { writeText("Hello batch file 2 content") }
        val sha1 = Sha256StreamCalculator.calculateFileSha256(f1)
        val sha2 = Sha256StreamCalculator.calculateFileSha256(f2)
        val sources = listOf(
            com.filetransfer.app.domain.model.OutgoingFileSource.fromFile(f1).copy(sha256 = sha1),
            com.filetransfer.app.domain.model.OutgoingFileSource.fromFile(f2).copy(sha256 = sha2)
        )
        val totalBatchBytes = sources.sumOf { it.sizeBytes }

        val sessionId = UUID.randomUUID().toString()
        val token = "batch-token-xyz"

        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            transferType = com.filetransfer.app.domain.model.TransferType.BATCH_FILES,
            totalBytes = totalBatchBytes,
            confirmedOffset = 0L
        )
        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            transferType = com.filetransfer.app.domain.model.TransferType.BATCH_FILES,
            totalBytes = totalBatchBytes,
            confirmedOffset = 0L
        )

        val completedRoot = tempFolder.newFolder("completed_batch")
        val targetBatchDir = File(completedRoot, "batch_${sessionId.take(8)}")
        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        val sJob = async {
            senderEngine.sendFileViaRelay(
                relayWsUrl = relayUrl,
                session = senderSession,
                expectedSha256 = "",
                sources = sources
            )
        }
        val rJob = async {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetBatchDir,
                expectedSha256 = "",
                expectedTotalBytes = totalBatchBytes,
                expectedSenderCertSha256 = expectedSenderFp
            )
        }

        assertTrue(sJob.await())
        val downloadedDir = rJob.await()
        assertNotNull(downloadedDir)
        assertTrue(downloadedDir!!.isDirectory)

        assertEquals(f1.readText(), File(downloadedDir, "photo1.txt").readText())
        assertEquals(f2.readText(), File(downloadedDir, "doc2.txt").readText())
    }

    @Test
    fun testRelayTransfer_wrongPinnedSenderCertRejectedFailClosedWithoutRetry() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val sourceFile = tempFolder.newFile("pin_mismatch_source.dat")
        sourceFile.writeBytes(ByteArray(8 * 1024) { 0x42 })
        val sha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "pin_mismatch_target.dat")

        val sessionId = UUID.randomUUID().toString()
        val token = "pin-mismatch-token"
        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length()
        )
        val receiverSession = senderSession.copy(direction = TransferDirection.RECEIVER)

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val wrongPinnedFp = ByteArray(32) { 0xAA.toByte() } // Giả lập Active MitM đổi chứng chỉ Sender
        var retryEvents = 0

        val sJob = async {
            runCatching {
                RandomAccessFile(sourceFile, "r").use { raf ->
                    senderEngine.sendFileViaRelay(
                        relayWsUrl = relayUrl,
                        session = senderSession,
                        fileChannel = raf.channel,
                        expectedSha256 = sha
                    )
                }
            }
        }
        val rJob = async {
            runCatching {
                receiverEngine.receiveFileViaRelayWithRetry(
                    relayWsUrl = relayUrl,
                    session = receiverSession,
                    targetFile = targetFile,
                    expectedSha256 = sha,
                    expectedSenderCertSha256 = wrongPinnedFp,
                    callback = object : TransferProgressCallback {
                        override fun onStateChanged(newState: TransferEngineState) {
                            if (newState == TransferEngineState.RECONNECTING) retryEvents++
                        }
                    },
                    maxRetries = 2
                )
            }
        }

        val rResult = withTimeout(10_000L) { rJob.await() }
        val sResult = withTimeout(10_000L) { sJob.await() }

        assertTrue("Receiver phải từ chối chứng chỉ không khớp pin", rResult.isFailure)
        val rErr = rResult.exceptionOrNull()
        assertTrue(
            "Lỗi phải mang mã 0x101 (InvalidCredential), nhận: $rErr",
            rErr is DomainError.InvalidCredential ||
                rErr?.cause is DomainError.InvalidCredential ||
                rErr?.message?.contains(ErrorCode.ERR_INVALID_CREDENTIAL) == true
        )
        assertEquals("Lỗi pin chứng chỉ tuyệt đối không được retry", 0, retryEvents)
        assertFalse("Không được tạo file đích khi TLS pin thất bại", targetFile.exists())
        assertTrue("Sender cũng phải đóng phiên sạch", sResult.isFailure)
    }

    @Test
    fun testRelayTransfer_tamperedTlsCiphertextOnRelayRejectedAndWipesPartFile() = runBlocking {
        // Giả lập Go Relay độc hại sửa 1 bit trên gói dữ liệu TLS thứ 8 (sau khi handshake xong)
        class TamperBridge {
            var senderSocket: WebSocket? = null
            var receiverSocket: WebSocket? = null
            val pendingForSender = mutableListOf<ByteString>()
            val pendingForReceiver = mutableListOf<ByteString>()
            val senderToReceiverCount = AtomicInteger(0)
        }
        val bridges = ConcurrentHashMap<String, TamperBridge>()

        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    private var role: String? = null
                    private var streamId: String? = null

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (role == null && text.contains("ATTACH_STREAM")) {
                            val req = AttachStreamRequest.fromJson(text)
                            role = req.role
                            streamId = req.streamId
                            val b = bridges.computeIfAbsent(req.streamId) { TamperBridge() }
                            val flush = mutableListOf<ByteString>()
                            synchronized(b) {
                                if (req.role == "SENDER") {
                                    b.senderSocket = webSocket
                                    flush.addAll(b.pendingForSender)
                                    b.pendingForSender.clear()
                                } else {
                                    b.receiverSocket = webSocket
                                    flush.addAll(b.pendingForReceiver)
                                    b.pendingForReceiver.clear()
                                }
                            }
                            webSocket.send(AttachStreamResponse("ATTACHED", req.streamId, req.role, "OK").toJson())
                            flush.forEach { webSocket.send(it) }
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val b = bridges[streamId ?: return] ?: return
                        val outBytes = if (role == "SENDER" && b.senderToReceiverCount.incrementAndGet() == 5) {
                            // Lật 1 bit trong bản ghi TLS AEAD đang gửi cho Receiver
                            val copy = bytes.toByteArray()
                            copy[copy.size - 3] = (copy[copy.size - 3].toInt() xor 0xFF).toByte()
                            copy.toByteString()
                        } else {
                            bytes
                        }
                        synchronized(b) {
                            val peer = if (role == "SENDER") b.receiverSocket else b.senderSocket
                            if (peer != null) {
                                peer.send(outBytes)
                            } else {
                                if (role == "SENDER") b.pendingForReceiver.add(outBytes) else b.pendingForSender.add(outBytes)
                            }
                        }
                    }

                    private fun closePeer() {
                        val b = bridges[streamId ?: return] ?: return
                        val peer = synchronized(b) { if (role == "SENDER") b.receiverSocket else b.senderSocket }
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
        mockWebServer.start()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val sourceFile = tempFolder.newFile("tamper_tls_src.dat")
        sourceFile.writeBytes(ByteArray(192 * 1024) { (it % 251).toByte() })
        val sha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "tamper_tls_dst.dat")
        val partFile = File(tempFolder.root, "${targetFile.name}.part")

        val sessionId = UUID.randomUUID().toString()
        val token = "tamper-tls-token"
        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length()
        )
        val receiverSession = senderSession.copy(direction = TransferDirection.RECEIVER)

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        val sJob = async {
            runCatching {
                RandomAccessFile(sourceFile, "r").use { raf ->
                    senderEngine.sendFileViaRelay(relayUrl, senderSession, raf.channel, sha)
                }
            }
        }
        val rJob = async {
            runCatching {
                receiverEngine.receiveFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = receiverSession,
                    targetFile = targetFile,
                    expectedSha256 = sha,
                    expectedSenderCertSha256 = expectedSenderFp
                )
            }
        }

        val rResult = withTimeout(10_000L) { rJob.await() }
        withTimeout(10_000L) { sJob.await() }

        assertTrue("Receiver phải phát hiện 1-bit tamper trên TLS record và hủy phiên", rResult.isFailure)
        assertFalse("File đích không được phép tồn tại sau khi bị sửa bit", targetFile.exists())
        assertFalse("File tạm .part phải bị xóa sạch (Anti-Forensics)", partFile.exists())
    }

    @Test
    fun testRelayTransfer_revokeReceiverSendsTlsCmdRevokeAndAbortsReceiver() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val sourceFile = tempFolder.newFile("revoke_relay_src.dat")
        sourceFile.writeBytes(ByteArray(8 * 1024) { 0x19 })
        val sha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "revoke_relay_dst.dat")

        val sessionId = UUID.randomUUID().toString()
        val token = "revoke-relay-token"
        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length()
        )
        val receiverSession = senderSession.copy(direction = TransferDirection.RECEIVER)

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()
        val validatorEntered = CompletableDeferred<String>()
        val holdApprovalGate = CompletableDeferred<Boolean>()

        val sJob = async {
            runCatching {
                RandomAccessFile(sourceFile, "r").use { raf ->
                    senderEngine.sendFileViaRelay(
                        relayWsUrl = relayUrl,
                        session = senderSession,
                        fileChannel = raf.channel,
                        expectedSha256 = sha,
                        peerValidator = { auth ->
                            validatorEntered.complete(auth.deviceFingerprint)
                            holdApprovalGate.await()
                        }
                    )
                }
            }
        }
        val rJob = async {
            runCatching {
                receiverEngine.receiveFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = receiverSession,
                    targetFile = targetFile,
                    expectedSha256 = sha,
                    expectedSenderCertSha256 = expectedSenderFp
                )
            }
        }

        // Chờ Receiver vượt qua TLS mTLS và vào hàng đợi phê duyệt, sau đó Sender bấm Revoke
        val verifiedReceiverFp = withTimeout(5_000L) { validatorEntered.await() }
        val revoked = senderEngine.revokeReceiver(verifiedReceiverFp)
        assertTrue("revokeReceiver phải khớp dấu vân tay mTLS thật và gửi CMD_REVOKE", revoked)
        holdApprovalGate.complete(false)

        val rResult = withTimeout(5_000L) { rJob.await() }
        withTimeout(5_000L) { sJob.await() }

        assertTrue("Receiver phải dừng ngay khi bị thu hồi", rResult.isFailure)
        assertTrue(
            "Lỗi Receiver phải là DomainError.SessionRevoked (0x106), nhận: ${rResult.exceptionOrNull()}",
            rResult.exceptionOrNull() is DomainError.SessionRevoked
        )
        assertFalse("Không được tạo file đích khi bị thu hồi", targetFile.exists())
    }

    @Test
    fun testSelectAvailableRelay_returnsFastPriorityWinnerWithoutWaitingForSlowCandidate() = runBlocking {
        setupMockRelayServer()
        val fastLocalUrl = mockWebServer.url("/v1/stream").toString()

        val slowRemoteServer = MockWebServer()
        slowRemoteServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                Thread.sleep(4_000L)
                return MockResponse().setResponseCode(503)
            }
        }
        slowRemoteServer.start()
        try {
            val slowUrl = slowRemoteServer.url("/v1/stream").toString()
            val engine = RelayClientEngine()

            assertEquals(
                com.filetransfer.app.core.constant.AppConstants.Timeout.RELAY_PREFLIGHT_TIMEOUT_MS,
                engine.resolvePreflightTimeoutMs("ws://192.168.1.5:8080/v1/stream")
            )
            assertEquals(
                com.filetransfer.app.core.constant.AppConstants.Timeout.RELAY_REMOTE_PREFLIGHT_TIMEOUT_MS,
                engine.resolvePreflightTimeoutMs("wss://file-transfer-spe2.onrender.com/v1/stream")
            )

            val startMs = System.currentTimeMillis()
            val selected = engine.selectAvailableRelay(listOf(fastLocalUrl, slowUrl))
            val elapsedMs = System.currentTimeMillis() - startMs

            assertEquals(fastLocalUrl, selected)
            assertTrue("Ưu tiên LAN/local phải trả về nhanh (< 1500ms), thực tế ${elapsedMs}ms", elapsedMs < 1500L)
        } finally {
            runCatching { slowRemoteServer.shutdown() }
        }
    }

    private fun runRelayPauseResumeScenario(
        pauseFromSender: Boolean,
        resumeFromSender: Boolean
    ) = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()
        val sourceFile = tempFolder.newFile("relay_pause_${pauseFromSender}_${resumeFromSender}.dat")
        sourceFile.writeBytes(ByteArray(1024 * 1024) { (it % 251).toByte() })
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "relay_pause_dst_${pauseFromSender}_${resumeFromSender}.dat")

        val sessionId = UUID.randomUUID().toString()
        val token = "relay-pause-resume-token"
        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length()
        )
        val receiverSession = senderSession.copy(direction = TransferDirection.RECEIVER)

        val midStreamReached = CompletableDeferred<Unit>()
        val pacedReader = object : com.filetransfer.app.domain.model.ISourceContentReader {
            override fun openSeekableChannel(
                source: com.filetransfer.app.domain.model.OutgoingFileSource
            ): com.filetransfer.app.domain.model.SeekableSourceChannel? = null

            override fun openInputStream(
                source: com.filetransfer.app.domain.model.OutgoingFileSource
            ): java.io.InputStream? {
                val file = source.localFile ?: return null
                val raw = FileInputStream(file)
                var readCalls = 0
                return object : java.io.FilterInputStream(raw) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (readCalls == 1) midStreamReached.complete(Unit)
                        if (readCalls >= 1) Thread.sleep(35L)
                        readCalls++
                        return super.read(b, off, len)
                    }
                }
            }
        }

        val senderEngine = RelayClientEngine(sourceReader = pacedReader)
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        val senderPaused = CompletableDeferred<Unit>()
        val receiverPaused = CompletableDeferred<Unit>()
        val senderResumedAfterPause = CompletableDeferred<Unit>()
        val receiverResumedAfterPause = CompletableDeferred<Unit>()
        val receiverStates = CopyOnWriteArrayList<TransferEngineState>()

        val sources = listOf(
            com.filetransfer.app.domain.model.OutgoingFileSource.fromFile(sourceFile).copy(sha256 = expectedSha)
        )

        val senderJob = async(kotlinx.coroutines.Dispatchers.IO) {
            senderEngine.sendFileViaRelay(
                relayWsUrl = relayUrl,
                session = senderSession,
                expectedSha256 = expectedSha,
                sources = sources,
                callback = object : TransferProgressCallback {
                    override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {}
                    override fun onCompleted(transferId: String, finalSha256: String) {}
                    override fun onError(errorCode: String, message: String) {}
                    override fun onStateChanged(newState: TransferEngineState) {
                        if (newState == TransferEngineState.PAUSED) {
                            senderPaused.complete(Unit)
                        } else if (newState == TransferEngineState.TRANSFERRING && senderPaused.isCompleted) {
                            senderResumedAfterPause.complete(Unit)
                        }
                    }
                }
            )
        }

        val receiverJob = async(kotlinx.coroutines.Dispatchers.IO) {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = expectedSha,
                expectedSenderCertSha256 = expectedSenderFp,
                callback = object : TransferProgressCallback {
                    override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {}
                    override fun onCompleted(transferId: String, finalSha256: String) {}
                    override fun onError(errorCode: String, message: String) {}
                    override fun onStateChanged(newState: TransferEngineState) {
                        receiverStates.add(newState)
                        if (newState == TransferEngineState.PAUSED) {
                            receiverPaused.complete(Unit)
                        } else if (newState == TransferEngineState.TRANSFERRING && receiverPaused.isCompleted) {
                            receiverResumedAfterPause.complete(Unit)
                        }
                    }
                }
            )
        }

        withTimeout(5_000L) { midStreamReached.await() }
        if (pauseFromSender) senderEngine.pause() else receiverEngine.pause()

        withTimeout(5_000L) {
            senderPaused.await()
            receiverPaused.await()
        }
        kotlinx.coroutines.delay(350L)
        assertEquals(TransferEngineState.PAUSED, senderEngine.getState())
        assertEquals(TransferEngineState.PAUSED, receiverEngine.getState())

        if (resumeFromSender) senderEngine.resume() else receiverEngine.resume()

        withTimeout(5_000L) {
            senderResumedAfterPause.await()
            receiverResumedAfterPause.await()
        }

        val sOk = withTimeout(10_000L) { senderJob.await() }
        val rFile = withTimeout(10_000L) { receiverJob.await() }

        assertTrue("Sender Relay phải hoàn tất sau khi resume", sOk)
        assertNotNull("Receiver Relay phải nhận đủ file sau khi resume", rFile)
        assertEquals(sourceFile.length(), targetFile.length())
        assertEquals(expectedSha, Sha256StreamCalculator.calculateFileSha256(targetFile))
        val bouncedBackToPaused = receiverStates
            .dropWhile { it != TransferEngineState.PAUSED }
            .dropWhile { it == TransferEngineState.PAUSED }
            .any { it == TransferEngineState.PAUSED }
        assertFalse("Receiver Relay không được bị echo CMD_PAUSE giật ngược về PAUSED", bouncedBackToPaused)
    }

    @Test
    fun testRelayPauseAndResume_receiverPauseAndResume_noEchoLoop() {
        runRelayPauseResumeScenario(pauseFromSender = false, resumeFromSender = false)
    }

    @Test
    fun testRelayPauseAndResume_senderPauseAndResume_unblocksReceiver() {
        runRelayPauseResumeScenario(pauseFromSender = true, resumeFromSender = true)
    }

    @Test
    fun testRelayRetry_sessionExpiredIsNonRetryable_andRetryKeepsReconnectingState() = runBlocking {
        assertTrue(
            "SessionExpired (0x103) không được phép retry lặp",
            RelayClientEngine.isNonRetryableSecurityRejection(DomainError.SessionExpired)
        )
        assertTrue(
            "Lỗi chứa ERR_SESSION_EXPIRED không được phép retry lặp",
            RelayClientEngine.isNonRetryableSecurityRejection(java.io.IOException("${ErrorCode.ERR_SESSION_EXPIRED}: Hết hạn"))
        )

        mockWebServer.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    webSocket.send("""{"status":"ATTACHED","streamId":"retry-ui-sid","role":"RECEIVER"}""")
                    webSocket.close(1001, "Simulated drop during handshake")
                }
            })
        )
        mockWebServer.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    webSocket.send("""{"status":"ATTACHED","streamId":"retry-ui-sid","role":"RECEIVER"}""")
                    webSocket.close(1001, "Simulated drop on retry 1")
                }
            })
        )

        val relayUrl = mockWebServer.url("/v1/stream").toString()
        val receiverEngine = RelayClientEngine()
        val targetFile = File(tempFolder.root, "retry_state_target.dat")
        val senderCertFp = ByteArray(32) { 0x11 }
        val session = TransferSession(
            sessionId = "retry-ui-sid",
            sessionToken = "retry-ui-token",
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = 1024L
        )
        val states = java.util.Collections.synchronizedList(mutableListOf<TransferEngineState>())

        val result = runCatching {
            withTimeout(10_000L) {
                receiverEngine.receiveFileViaRelayWithRetry(
                    relayWsUrl = relayUrl,
                    session = session,
                    targetFile = targetFile,
                    expectedSha256 = "abc",
                    expectedSenderCertSha256 = senderCertFp,
                    callback = object : TransferProgressCallback {
                        override fun onStateChanged(newState: TransferEngineState) {
                            states.add(newState)
                        }
                    },
                    maxRetries = 1
                )
            }
        }

        assertTrue(result.isFailure)
        val firstReconnectIdx = states.indexOf(TransferEngineState.RECONNECTING)
        assertTrue("Phải vào trạng thái RECONNECTING trước khi retry", firstReconnectIdx >= 0)
        val afterReconnect = states.drop(firstReconnectIdx)
        assertFalse(
            "Không được giật ngược về CONNECTING khi đang ở vòng retry tự động: $states",
            afterReconnect.contains(TransferEngineState.CONNECTING)
        )
        val failedIdx = states.indexOf(TransferEngineState.FAILED)
        assertTrue("Phải phát trạng thái FAILED sau khi hết retry", failedIdx > firstReconnectIdx)
    }

    @Test
    fun testRelayRetry_transientBusyRetriesBeforeFailing_andEmitsFailedBeforeFinalError() = runBlocking {
        mockWebServer.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    webSocket.send("""{"status":"BUSY","streamId":"busy-sid","role":"RECEIVER","message":"Kênh đang bận"}""")
                    webSocket.close(1000, "Busy")
                }
            })
        )
        mockWebServer.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    webSocket.send("""{"status":"ATTACHED","streamId":"busy-sid","role":"RECEIVER"}""")
                    webSocket.close(1001, "Simulated drop after transient busy")
                }
            })
        )

        val relayUrl = mockWebServer.url("/v1/stream").toString()
        val receiverEngine = RelayClientEngine()
        val targetFile = File(tempFolder.root, "busy_retry_target.dat")
        val senderCertFp = ByteArray(32) { 0x22 }
        val session = TransferSession(
            sessionId = "busy-sid",
            sessionToken = "busy-token",
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = 1024L
        )
        val timeline = java.util.Collections.synchronizedList(mutableListOf<String>())

        val result = runCatching {
            withTimeout(10_000L) {
                receiverEngine.receiveFileViaRelayWithRetry(
                    relayWsUrl = relayUrl,
                    session = session,
                    targetFile = targetFile,
                    expectedSha256 = "abc",
                    expectedSenderCertSha256 = senderCertFp,
                    callback = object : TransferProgressCallback {
                        override fun onStateChanged(newState: TransferEngineState) {
                            timeline.add("STATE:${newState.name}")
                        }
                        override fun onError(errorCode: String, message: String) {
                            timeline.add("ERROR:$errorCode")
                        }
                    },
                    maxRetries = 1
                )
            }
        }

        assertTrue(result.isFailure)
        assertTrue("BUSY ở lần 0 phải được retry sang RECONNECTING: $timeline", timeline.contains("STATE:RECONNECTING"))
        val finalFailedIdx = timeline.lastIndexOf("STATE:FAILED")
        val finalErrorIdx = timeline.lastIndexOf("ERROR:${ErrorCode.ERR_RELAY_UNAVAILABLE}")
        assertTrue("STATE:FAILED phải phát trước ERROR cuối cùng để giữ nút Tiếp tục nhận: $timeline", finalFailedIdx >= 0 && finalFailedIdx < finalErrorIdx)
    }

    @Test
    fun testRelayPauseAndResume_senderPauseBlocksReceiverResume_untilSenderResumes() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()
        val sourceFile = tempFolder.newFile("relay_sender_pause_lock.bin")
        sourceFile.writeBytes(ByteArray(1024 * 1024) { (it % 251).toByte() })
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "relay_sender_pause_lock_target.bin")

        val midStreamReached = CompletableDeferred<Unit>()
        val pacedReader = object : com.filetransfer.app.domain.model.ISourceContentReader {
            override fun openSeekableChannel(
                source: com.filetransfer.app.domain.model.OutgoingFileSource
            ): com.filetransfer.app.domain.model.SeekableSourceChannel? = null

            override fun openInputStream(
                source: com.filetransfer.app.domain.model.OutgoingFileSource
            ): java.io.InputStream? {
                val file = source.localFile ?: return null
                val raw = FileInputStream(file)
                var readCalls = 0
                return object : java.io.FilterInputStream(raw) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (readCalls == 1) midStreamReached.complete(Unit)
                        if (readCalls >= 1) Thread.sleep(35L)
                        readCalls++
                        return super.read(b, off, len)
                    }
                }
            }
        }

        val senderEngine = RelayClientEngine(sourceReader = pacedReader)
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        val senderSession = TransferSession(
            sessionId = UUID.randomUUID().toString(),
            sessionToken = "relay-sender-pause-lock-token",
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            expectedSha256 = expectedSha
        )
        val receiverSession = senderSession.copy(direction = TransferDirection.RECEIVER)
        val sources = listOf(
            com.filetransfer.app.domain.model.OutgoingFileSource.fromFile(sourceFile).copy(sha256 = expectedSha)
        )

        val receiverPaused = CompletableDeferred<Unit>()
        val pauseOriginFlags = CopyOnWriteArrayList<Boolean>()

        val senderJob = async(kotlinx.coroutines.Dispatchers.IO) {
            senderEngine.sendFileViaRelay(
                relayWsUrl = relayUrl,
                session = senderSession,
                expectedSha256 = expectedSha,
                sources = sources
            )
        }

        val receiverJob = async(kotlinx.coroutines.Dispatchers.IO) {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = expectedSha,
                expectedSenderCertSha256 = expectedSenderFp,
                callback = object : TransferProgressCallback {
                    override fun onStateChanged(newState: TransferEngineState) {
                        if (newState == TransferEngineState.PAUSED) {
                            receiverPaused.complete(Unit)
                        }
                    }
                    override fun onPauseOriginChanged(isPausedBySender: Boolean) {
                        pauseOriginFlags.add(isPausedBySender)
                    }
                }
            )
        }

        withTimeout(5_000L) { midStreamReached.await() }
        senderEngine.pause()
        withTimeout(5_000L) { receiverPaused.await() }
        assertTrue("Receiver Relay phải nhận isPausedBySender = true", pauseOriginFlags.lastOrNull() == true)

        // Receiver gọi resume() khi người gửi đang khóa -> phải giữ nguyên PAUSED
        receiverEngine.resume()
        kotlinx.coroutines.delay(400L)
        assertEquals(TransferEngineState.PAUSED, senderEngine.getState())
        assertEquals(TransferEngineState.PAUSED, receiverEngine.getState())

        // Người gửi mở khóa -> cả hai hoàn tất
        senderEngine.resume()
        val sOk = withTimeout(10_000L) { senderJob.await() }
        val rFile = withTimeout(10_000L) { receiverJob.await() }
        assertTrue(sOk)
        assertNotNull(rFile)
        assertEquals(expectedSha, Sha256StreamCalculator.calculateFileSha256(targetFile))
    }

    @Test
    fun testSendFileViaRelay_whenBackpressureFullAndReceiverCloses_exitsDeadlockImmediately() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()
        val sourceFile = tempFolder.newFile("relay_backpressure_deadlock.bin")
        sourceFile.writeBytes(ByteArray(6 * 1024 * 1024) { (it % 251).toByte() })
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "relay_backpressure_target.bin")

        val senderEngine = RelayClientEngine()
        // Không gửi CHUNK_ACK để buộc Sender chạm ngưỡng MAX_INFLIGHT_BYTES (4 MB) và vào waitForBackpressure
        val receiverEngine = RelayClientEngine(checkpointThresholdBytes = 100L * 1024L * 1024L)
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        val senderSession = TransferSession(
            sessionId = UUID.randomUUID().toString(),
            sessionToken = "relay-backpressure-token",
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            expectedSha256 = expectedSha
        )
        val receiverSession = senderSession.copy(direction = TransferDirection.RECEIVER)
        val sources = listOf(
            com.filetransfer.app.domain.model.OutgoingFileSource.fromFile(sourceFile).copy(sha256 = expectedSha)
        )

        val senderJob = async(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    expectedSha256 = expectedSha,
                    sources = sources
                )
            }
        }

        val receiverJob = async(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                receiverEngine.receiveFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = receiverSession,
                    targetFile = targetFile,
                    expectedSha256 = expectedSha,
                    expectedSenderCertSha256 = expectedSenderFp
                )
            }
        }

        withTimeout(8_000L) {
            while (capturedBinaryFrames.size < 65) {
                kotlinx.coroutines.delay(25L)
            }
        }
        // Đợi ngắn để chắc chắn Sender đã rơi vào vòng chờ waitForBackpressure
        kotlinx.coroutines.delay(250L)

        // Ngắt cầu Relay mô phỏng Receiver rớt mạng
        mockWebServer.shutdown()

        val senderOutcome = withTimeout(4_000L) { senderJob.await() }
        assertTrue(
            "Sender phải thoát khỏi waitForBackpressure ngay bằng ngoại lệ mất kết nối thay vì treo vĩnh viễn",
            senderOutcome.isFailure
        )
        runCatching { withTimeout(2_000L) { receiverJob.await() } }
        Unit
    }

    @Test
    fun testSendFileViaRelay_with300sTtl_appliesSocketReadTimeoutBeforeReaderJobStarts() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()
        val sourceFile = tempFolder.newFile("relay_timeout_phase.bin")
        sourceFile.writeBytes(ByteArray(64 * 1024) { (it % 199).toByte() })
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetFile = File(tempFolder.root, "relay_timeout_phase_target.bin")

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        var timeoutDuringPeerValidator: Long? = null
        var timeoutAtTransferringStart: Long? = null

        val senderSession = TransferSession(
            sessionId = UUID.randomUUID().toString(),
            sessionToken = "relay-phase-timeout-token",
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            expectedSha256 = expectedSha
        )
        val receiverSession = senderSession.copy(direction = TransferDirection.RECEIVER)
        val sources = listOf(
            com.filetransfer.app.domain.model.OutgoingFileSource.fromFile(sourceFile).copy(sha256 = expectedSha)
        )

        val senderJob = async(kotlinx.coroutines.Dispatchers.IO) {
            senderEngine.sendFileViaRelay(
                relayWsUrl = relayUrl,
                session = senderSession,
                expectedSha256 = expectedSha,
                ttlSeconds = 300,
                sources = sources,
                peerValidator = {
                    timeoutDuringPeerValidator = senderEngine.activeTransportReadTimeoutMsForTest()
                    true
                },
                callback = object : TransferProgressCallback {
                    override fun onStateChanged(newState: TransferEngineState) {
                        if (newState == TransferEngineState.TRANSFERRING && timeoutAtTransferringStart == null) {
                            timeoutAtTransferringStart = senderEngine.activeTransportReadTimeoutMsForTest()
                        }
                    }
                }
            )
        }
        val receiverJob = async(kotlinx.coroutines.Dispatchers.IO) {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = expectedSha,
                expectedSenderCertSha256 = expectedSenderFp
            )
        }

        assertTrue(withTimeout(8_000L) { senderJob.await() })
        assertNotNull(withTimeout(8_000L) { receiverJob.await() })
        assertEquals(
            "Khi kiểm duyệt CONNECT_REQUEST phải dùng RELAY_HANDSHAKE_TIMEOUT_MS thay vì 300s",
            com.filetransfer.app.core.constant.AppConstants.Timeout.RELAY_HANDSHAKE_TIMEOUT_MS,
            timeoutDuringPeerValidator
        )
        assertEquals(
            "Ngay khi bước vào TRANSFERRING (đồng thời lúc launch readerJob) phải hạ về SOCKET_READ_TIMEOUT_MS (15s)",
            com.filetransfer.app.core.constant.AppConstants.Timeout.SOCKET_READ_TIMEOUT_MS.toLong(),
            timeoutAtTransferringStart
        )
    }

    @Test
    fun testRelayRetry_singletonAfterCancel_andOfflineFreezeDoesNotBurnRetries() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val sourceFile = tempFolder.newFile("offline_freeze_source.dat")
        val sourceData = ByteArray(128 * 1024) { (it % 233).toByte() }
        RandomAccessFile(sourceFile, "rw").use { it.write(sourceData) }
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        // Giả lập phiên 1 trên singleton bị hủy trước khi chạy phiên 2
        receiverEngine.cancel()

        val sessionId = UUID.randomUUID().toString()
        val token = "offline-freeze-token"
        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length()
        )
        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length()
        )

        val online = java.util.concurrent.atomic.AtomicBoolean(false)
        val networkReadyGate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val targetFile = File(tempFolder.root, "offline_freeze_target.dat")

        val senderJob = async(kotlinx.coroutines.Dispatchers.IO) {
            FileInputStream(sourceFile).channel.use { ch ->
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = ch,
                    expectedSha256 = expectedSha
                )
            }
        }
        val receiverJob = async(kotlinx.coroutines.Dispatchers.IO) {
            receiverEngine.receiveFileViaRelayWithRetry(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = expectedSha,
                relayClientId = "test-client-id-1234",
                expectedSenderCertSha256 = expectedSenderFp,
                maxRetries = 1,
                isNetworkOnline = { online.get() },
                awaitNetworkReady = { networkReadyGate.await() }
            )
        }

        kotlinx.coroutines.delay(100L)
        online.set(true)
        networkReadyGate.complete(true)

        assertTrue(withTimeout(8_000L) { senderJob.await() })
        val received = withTimeout(8_000L) { receiverJob.await() }
        assertNotNull(received)
        assertEquals(expectedSha, Sha256StreamCalculator.calculateFileSha256(received!!))
    }

    @Test
    fun testRelayBatch5Files_senderDisconnectMidThirdFile_autoReconnectsAndResumesWithoutDroppingToZero() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val srcDir = tempFolder.newFolder("relay_batch5_src")
        fun writeDeterministic(name: String, sizeBytes: Int, seed: Int): File {
            val f = File(srcDir, name)
            FileOutputStream(f).use { fos ->
                val buf = ByteArray(8192)
                var rem = sizeBytes
                var idx = seed
                while (rem > 0) {
                    for (i in buf.indices) buf[i] = ((idx + i) and 0xFF).toByte()
                    val n = minOf(buf.size, rem)
                    fos.write(buf, 0, n)
                    rem -= n
                    idx += n
                }
            }
            return f
        }

        val files = listOf(
            writeDeterministic("anh-phong-canh-66-1.jpg", 179 * 1024, 1),
            writeDeterministic("images.jpeg", 11 * 1024 + 100, 7),
            writeDeterministic("VID_20261114_205636.mp4", 2600 * 1024, 19),
            writeDeterministic("VID_20261114_205701.mp4", 900 * 1024, 53),
            writeDeterministic("images (1).jpeg", 25 * 1024 + 800, 91)
        )
        val expectedShas = files.map { Sha256StreamCalculator.calculateFileSha256(it) }
        val sources = files.mapIndexed { idx, f ->
            com.filetransfer.app.domain.model.OutgoingFileSource.fromFile(f).copy(sha256 = expectedShas[idx])
        }
        val totalBytes = sources.sumOf { it.sizeBytes }

        val sessionId = UUID.randomUUID().toString()
        val token = "batch5-relay-resume-token"
        val senderDao = com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao()
        val receiverDao = com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao()
        receiverDao.insertSession(
            com.filetransfer.app.data.local.db.entity.TransferSessionEntity(
                sessionId = sessionId,
                sessionToken = "",
                direction = "RECEIVER",
                channel = "RELAY_E2EE",
                transferType = "BATCH_FILES",
                totalBytes = totalBytes,
                confirmedOffset = 0L,
                status = "HANDSHAKING",
                startedAt = System.currentTimeMillis()
            )
        )

        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            transferType = com.filetransfer.app.domain.model.TransferType.BATCH_FILES,
            totalBytes = totalBytes,
            confirmedOffset = 0L
        )
        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            transferType = com.filetransfer.app.domain.model.TransferType.BATCH_FILES,
            totalBytes = totalBytes,
            confirmedOffset = 0L
        )

        val completedRoot = tempFolder.newFolder("relay_batch5_completed")
        val tempRoot = tempFolder.newFolder("relay_batch5_temp")
        val targetBatchDir = File(completedRoot, "batch_${sessionId.take(8)}")

        val disconnectedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val senderDisconnectTriggered = CompletableDeferred<Unit>()
        val receiverMidThirdReady = CompletableDeferred<Unit>()
        lateinit var senderEngine: RelayClientEngine
        val gatingSourceReader = object : com.filetransfer.app.domain.model.ISourceContentReader {
            override fun openInputStream(source: com.filetransfer.app.domain.model.OutgoingFileSource): java.io.InputStream? {
                val base = com.filetransfer.app.domain.model.LocalFileSourceContentReader.openInputStream(source) ?: return null
                if (disconnectedOnce.get() || source.fileName != "VID_20261114_205636.mp4") return base
                return object : java.io.FilterInputStream(base) {
                    private var readBytes = 0L
                    private var pausedForThrottle = false
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (!pausedForThrottle && readBytes >= 600 * 1024L) {
                            pausedForThrottle = true
                            // Đợi Receiver thực sự nhận và báo tiến trình vượt 500KB vào tệp #3
                            runCatching {
                                kotlinx.coroutines.runBlocking {
                                    withTimeout(3_000L) { receiverMidThirdReady.await() }
                                }
                            }
                        }
                        if (!disconnectedOnce.get() && readBytes >= 1_100_000L) {
                            if (disconnectedOnce.compareAndSet(false, true)) {
                                Thread.sleep(150)
                                senderEngine.resetConnectionForNetworkChange(forceWhenActive = true)
                                senderDisconnectTriggered.complete(Unit)
                                Thread.sleep(500)
                            }
                        }
                        val n = super.read(b, off, len)
                        if (n > 0) readBytes += n
                        return n
                    }
                }
            }

            override fun openSeekableChannel(source: com.filetransfer.app.domain.model.OutgoingFileSource): com.filetransfer.app.domain.model.SeekableSourceChannel? {
                return if (!disconnectedOnce.get() && source.fileName == "VID_20261114_205636.mp4") null
                else com.filetransfer.app.domain.model.LocalFileSourceContentReader.openSeekableChannel(source)
            }
        }
        senderEngine = RelayClientEngine(sessionDao = senderDao, sourceReader = gatingSourceReader)
        val receiverEngine = RelayClientEngine(sessionDao = receiverDao)
        val expectedSenderFp = senderEngine.getLocalCertSha256()

        val progressEventsBeforeDisconnect = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val progressEventsAfterDisconnect = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val reconnectingObserved = java.util.concurrent.atomic.AtomicBoolean(false)

        val rJob = async(kotlinx.coroutines.Dispatchers.IO) {
            receiverEngine.receiveFileViaRelayWithRetry(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetBatchDir,
                expectedSha256 = "",
                relayClientId = "batch5-client-id",
                expectedSenderCertSha256 = expectedSenderFp,
                expectedTotalBytes = totalBytes,
                tempDirectory = tempRoot,
                maxRetries = 5,
                handshakeTimeoutMs = 3_000L,
                backoffDelays = listOf(150L, 150L, 150L, 150L, 150L),
                callback = object : TransferProgressCallback {
                    override fun onStateChanged(newState: TransferEngineState) {
                        if (disconnectedOnce.get() && newState == TransferEngineState.RECONNECTING) {
                            reconnectingObserved.set(true)
                        }
                    }

                    override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {
                        if (!disconnectedOnce.get()) {
                            progressEventsBeforeDisconnect.add(bytesTransferred)
                            if (bytesTransferred >= 500_000L && !receiverMidThirdReady.isCompleted) {
                                receiverMidThirdReady.complete(Unit)
                            }
                        } else {
                            progressEventsAfterDisconnect.add(bytesTransferred)
                        }
                    }
                }
            )
        }

        // Lần 1 phía gửi: chạy cho tới khi bị ngắt giữa tệp #3
        val sJob1 = async(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    expectedSha256 = "",
                    sources = sources
                )
            }
        }
        withTimeout(15_000L) {
            senderDisconnectTriggered.await()
            sJob1.await()
        }

        // Lần 2 phía gửi: mô phỏng máy ảo bật lại Wi-Fi và nối lại Relay với confirmedOffset = 0L ban đầu
        val sJob2 = async(kotlinx.coroutines.Dispatchers.IO) {
            senderEngine.sendFileViaRelay(
                relayWsUrl = relayUrl,
                session = senderSession,
                expectedSha256 = "",
                sources = sources,
                initialConnectState = TransferEngineState.RECONNECTING
            )
        }

        val downloadedDir = withTimeout(20_000L) { rJob.await() }
        assertTrue("Phiên gửi lần 2 phải hoàn tất", withTimeout(10_000L) { sJob2.await() })
        assertNotNull(downloadedDir)
        assertTrue(reconnectingObserved.get())

        val minProgressAfterReconnect = progressEventsAfterDisconnect.minOrNull() ?: 0L
        val firstFilesSum = files[0].length() + files[1].length()
        assertTrue(
            "Thanh tiến trình sau khi tự nối lại phải tiếp tục từ giữa tệp #3 (>= 500KB, > 2 ảnh đầu $firstFilesSum), thực tế minAfter=$minProgressAfterReconnect",
            minProgressAfterReconnect >= 500_000L && minProgressAfterReconnect > firstFilesSum
        )

        files.forEachIndexed { idx, src ->
            val outFile = File(downloadedDir!!, src.name)
            assertTrue("Thiếu tệp ${src.name}", outFile.exists())
            assertEquals("SHA-256 tệp ${src.name} phải khớp 100%", expectedShas[idx], Sha256StreamCalculator.calculateFileSha256(outFile))
        }
    }
}
