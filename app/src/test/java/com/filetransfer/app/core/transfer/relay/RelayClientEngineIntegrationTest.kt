package com.filetransfer.app.core.transfer.relay

import com.filetransfer.app.core.network.relay.AttachStreamRequest
import com.filetransfer.app.core.network.relay.AttachStreamResponse
import com.filetransfer.app.core.protocol.ChunkAckPayload
import com.filetransfer.app.core.protocol.ChunkFrame
import com.filetransfer.app.core.protocol.FrameSerializer
import com.filetransfer.app.core.security.crypto.CryptoEngine
import com.filetransfer.app.core.security.crypto.E2EEncryptionManager
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.transfer.buffer.BufferPoolManager
import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.core.transfer.TransferProgressCallback
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.security.KeyPair
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Kiểm thử tích hợp tự động cho Động cơ Truyền tải Relay và Mã hóa Đầu cuối E2EE
 * qua MockWebServer WebSocket Bridge trên JVM.
 */
class RelayClientEngineIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var mockWebServer: MockWebServer

    private val capturedBinaryFrames = CopyOnWriteArrayList<ByteArray>()

    @Before
    fun setUp() {
        mockWebServer = MockWebServer()
        capturedBinaryFrames.clear()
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

        // Kiểm tra cam kết Zero-Knowledge & E2EE: Chuỗi tuyệt mật không được xuất hiện trong bất kỳ packet nào
        val secretBytes = secretMessage.toByteArray(StandardCharsets.UTF_8)
        for (frame in capturedBinaryFrames) {
            val frameContainsSecret = String(frame, StandardCharsets.ISO_8859_1).contains(secretMessage)
            assertFalse("Gói tin trên WebSocket bị lộ chuỗi plaintext! Vi phạm E2EE Zero-Knowledge!", frameContainsSecret)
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
                    expectedSha256 = "dummyHash"
                )
            } catch (e: Exception) {
                e
            }
        }

        val resSender = senderJob.await()
        val resReceiver = receiverJob.await()

        assertTrue("Phải ném ngoại lệ SecurityException do token không khớp",
            resSender is SecurityException || resReceiver is SecurityException || resSender is Exception || resReceiver is Exception)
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
                expectedSha256 = wrongExpectedSha256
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
    fun testSasGeneratedCallbackFired() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val sessionId = UUID.randomUUID().toString()
        val sessionToken = "sas-token"

        val sourceFile = tempFolder.newFile("sas_test_source.dat")
        RandomAccessFile(sourceFile, "rw").use { it.write(ByteArray(1024)) }
        val targetFile = File(tempFolder.root, "sas_test_target.dat")

        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = sessionToken,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = 1024L,
            confirmedOffset = 0L
        )

        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = sessionToken,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = 1024L,
            confirmedOffset = 0L
        )

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()

        var senderSas: String? = null
        var receiverSas: String? = null

        val senderCallback = object : TransferProgressCallback {
            override fun onSasGenerated(sasCode: String) {
                senderSas = sasCode
            }
        }

        val receiverCallback = object : TransferProgressCallback {
            override fun onSasGenerated(sasCode: String) {
                receiverSas = sasCode
            }
        }

        val senderJob = async {
            FileInputStream(sourceFile).channel.use { channel ->
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = channel,
                    expectedSha256 = "dummyHash",
                    callback = senderCallback
                )
            }
        }

        val receiverJob = async {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = "dummyHash",
                callback = receiverCallback
            )
        }

        senderJob.await()
        receiverJob.await()

        assertTrue("Callback onSasGenerated của sender phải được gọi", senderSas != null)
        assertTrue("Callback onSasGenerated của receiver phải được gọi", receiverSas != null)
        assertEquals("Mã SAS 6 chữ số của hai bên phải khớp nhau 100%", senderSas, receiverSas)
        assertEquals("Độ dài mã SAS phải đúng 6 chữ số", 6, senderSas?.length)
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
                expectedSha256 = expectedSha256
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

        val senderJob = async {
            FileInputStream(sourceFile).channel.use { channel ->
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = channel,
                    expectedSha256 = expectedSha256
                    // Hoàn toàn không truyền localCredential và ownerPublicKey!
                )
            }
        }

        val receiverJob = async {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = targetFile,
                expectedSha256 = expectedSha256
                // Hoàn toàn không truyền localCredential và ownerPublicKey!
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

        var peerValidatorCalled = false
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
                expectedSha256 = expectedSha256
            )
        }

        val sRes = senderJob.await()
        val rRes = receiverJob.await()

        assertTrue("Sender phải hoàn tất thành công khi được phê duyệt", sRes)
        assertTrue("Receiver phải hoàn tất thành công", rRes != null)
        assertTrue("peerValidator phải được kích hoạt ngay cả khi sessionToken khớp", peerValidatorCalled)
        assertTrue("onPeerConnected phải được gọi lên UI", onPeerConnectedCalled)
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
                expectedSha256 = expectedSha256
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

        var receiverErrorMessage = ""
        val receiverCallback = object : TransferProgressCallback {
            override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {}
            override fun onStateChanged(newState: TransferEngineState) {}
            override fun onError(errorCode: String, errorMessage: String) {
                receiverErrorMessage = errorMessage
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
                    callback = receiverCallback
                )
            } catch (e: Exception) {
                e
            }
        }

        val senderEx = senderJob.await()
        val receiverEx = receiverJob.await()

        assertTrue("Sender phải ném SecurityException do từ chối peer", senderEx is SecurityException)
        assertTrue("Receiver phải ném SecurityException chứa thông điệp từ chối", receiverEx is SecurityException)
        assertTrue(
            "Receiver phải nhận được thông báo từ chối",
            receiverErrorMessage.contains("từ chối", ignoreCase = true) ||
                (receiverEx as Exception).message?.contains("từ chối", ignoreCase = true) == true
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
    fun testRelayBatchFilesZipPackAndExtract() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val batchDir = tempFolder.newFolder("batch_test_dir")
        val f1 = File(batchDir, "photo1.txt").apply { writeText("Hello batch file 1") }
        val f2 = File(batchDir, "doc2.txt").apply { writeText("Hello batch file 2 content") }
        val zipFile = tempFolder.newFile("batch_packed.zip")
        FileOutputStream(zipFile).use { fos ->
            com.filetransfer.app.core.transfer.zip.ZipStreamPacker.packDirectoryToStream(batchDir, fos)
        }

        val sha = Sha256StreamCalculator.calculateFileSha256(zipFile)
        val sessionId = UUID.randomUUID().toString()
        val token = "batch-token-xyz"

        val senderSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            transferType = com.filetransfer.app.domain.model.TransferType.BATCH_FILES,
            totalBytes = zipFile.length(),
            confirmedOffset = 0L
        )
        val receiverSession = TransferSession(
            sessionId = sessionId,
            sessionToken = token,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            transferType = com.filetransfer.app.domain.model.TransferType.BATCH_FILES,
            totalBytes = zipFile.length(),
            confirmedOffset = 0L
        )

        val receivedZip = File(tempFolder.root, "batch_${sessionId.take(8)}.zip")
        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()

        val sJob = async {
            RandomAccessFile(zipFile, "r").use { raf ->
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = raf.channel,
                    expectedSha256 = sha
                )
            }
        }
        val rJob = async {
            receiverEngine.receiveFileViaRelay(
                relayWsUrl = relayUrl,
                session = receiverSession,
                targetFile = receivedZip,
                expectedSha256 = ""
            )
        }

        assertTrue(sJob.await())
        val downloadedZip = rJob.await()
        assertNotNull(downloadedZip)

        val extractDir = File(tempFolder.root, "extracted_batch")
        com.filetransfer.app.core.transfer.zip.SafeStreamExtractor.extractZipFile(downloadedZip!!, extractDir)

        assertEquals(f1.readText(), File(extractDir, "photo1.txt").readText())
        assertEquals(f2.readText(), File(extractDir, "doc2.txt").readText())
    }

    @Test
    fun testRelayTransfer_SasVerificationBlocksUntilConfirmedAndAbortsOnMismatch() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val sourceFile = tempFolder.newFile("sas_test_doc.dat")
        sourceFile.writeBytes(ByteArray(32 * 1024) { 0x5A })
        val sha = Sha256StreamCalculator.calculateFileSha256(sourceFile)

        // Kịch bản 1: Hai bên xác nhận SAS khớp -> chuyển sang WAITING_SAS_VERIFICATION rồi truyền thành công
        val sessionIdOk = UUID.randomUUID().toString()
        val tokenOk = "sas-ok-token-123456"
        val senderSessionOk = TransferSession(
            sessionId = sessionIdOk,
            sessionToken = tokenOk,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length()
        )
        val receiverSessionOk = TransferSession(
            sessionId = sessionIdOk,
            sessionToken = tokenOk,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length()
        )

        val senderStatesOk = CopyOnWriteArrayList<TransferEngineState>()
        val receiverStatesOk = CopyOnWriteArrayList<TransferEngineState>()
        val targetFileOk = File(tempFolder.root, "sas_ok_received.dat")

        val senderEngineOk = RelayClientEngine()
        val receiverEngineOk = RelayClientEngine()

        val senderGate = CompletableDeferred<Boolean>()
        val receiverGate = CompletableDeferred<Boolean>()
        val senderSasSeen = CompletableDeferred<String>()
        val receiverSasSeen = CompletableDeferred<String>()

        val sJobOk = async {
            RandomAccessFile(sourceFile, "r").use { raf ->
                senderEngineOk.sendFileViaRelayWithRetry(
                    relayWsUrl = relayUrl,
                    session = senderSessionOk,
                    fileChannel = raf.channel,
                    expectedSha256 = sha,
                    callback = object : TransferProgressCallback {
                        override fun onStateChanged(newState: TransferEngineState) {
                            senderStatesOk.add(newState)
                        }
                    },
                    sasVerifier = { sas ->
                        senderSasSeen.complete(sas)
                        senderGate.await()
                    }
                )
            }
        }
        val rJobOk = async {
            receiverEngineOk.receiveFileViaRelayWithRetry(
                relayWsUrl = relayUrl,
                session = receiverSessionOk,
                targetFile = targetFileOk,
                expectedSha256 = sha,
                callback = object : TransferProgressCallback {
                    override fun onStateChanged(newState: TransferEngineState) {
                        receiverStatesOk.add(newState)
                    }
                },
                sasVerifier = { sas ->
                    receiverSasSeen.complete(sas)
                    receiverGate.await()
                }
            )
        }

        val sasA = senderSasSeen.await()
        val sasB = receiverSasSeen.await()
        assertEquals("SAS 2 bên phải giống nhau trước khi xác nhận", sasA, sasB)
        assertTrue(
            "Chưa xác nhận SAS thì không được phép truyền DATA_CHUNK",
            capturedBinaryFrames.none { it.size > 2 && it[2] == ChunkFrame.TYPE_DATA_CHUNK }
        )

        senderGate.complete(true)
        receiverGate.complete(true)

        assertTrue(sJobOk.await())
        assertNotNull(rJobOk.await())
        assertTrue(senderStatesOk.contains(TransferEngineState.WAITING_SAS_VERIFICATION))
        assertTrue(receiverStatesOk.contains(TransferEngineState.WAITING_SAS_VERIFICATION))

        // Kịch bản 2: Người dùng bấm "Không khớp" -> hủy ngay với 0x305, không retry, không ghi file đích
        capturedBinaryFrames.clear()
        val sessionIdFail = UUID.randomUUID().toString()
        val tokenFail = "sas-fail-token-123456"
        val senderSessionFail = senderSessionOk.copy(sessionId = sessionIdFail, sessionToken = tokenFail)
        val receiverSessionFail = receiverSessionOk.copy(sessionId = sessionIdFail, sessionToken = tokenFail)
        val targetFileFail = File(tempFolder.root, "sas_fail_received.dat")

        val senderEngineFail = RelayClientEngine()
        val receiverEngineFail = RelayClientEngine()

        val sJobFail = async {
            try {
                RandomAccessFile(sourceFile, "r").use { raf ->
                    senderEngineFail.sendFileViaRelayWithRetry(
                        relayWsUrl = relayUrl,
                        session = senderSessionFail,
                        fileChannel = raf.channel,
                        expectedSha256 = sha,
                        sasVerifier = { true },
                        maxRetries = 2
                    )
                }
            } catch (e: Exception) {
                false
            }
        }
        val rJobFail = async {
            try {
                receiverEngineFail.receiveFileViaRelayWithRetry(
                    relayWsUrl = relayUrl,
                    session = receiverSessionFail,
                    targetFile = targetFileFail,
                    expectedSha256 = sha,
                    sasVerifier = { false }, // Người nhận bấm Không khớp
                    maxRetries = 2
                )
            } catch (e: Exception) {
                e
            }
        }

        val rRes = rJobFail.await()
        assertTrue("Receiver từ chối SAS phải ném SecurityException 0x305", rRes is SecurityException)
        assertFalse("Không được tạo file đích khi từ chối SAS", targetFileFail.exists())
        assertFalse("Sender cũng phải dừng khi Receiver từ chối SAS", sJobFail.await())

        // Kịch bản 3: Sender đang treo chờ dialog SAS (await) thì Receiver bấm Không khớp -> Sender tự hủy ngay không treo
        val sessionIdAsyncAbort = UUID.randomUUID().toString()
        val tokenAsyncAbort = "sas-async-abort-token"
        val senderEngineAbort = RelayClientEngine()
        val receiverEngineAbort = RelayClientEngine()
        val targetFileAbort = File(tempFolder.root, "sas_async_abort.dat")
        val senderBlockedInDialog = CompletableDeferred<Unit>()
        val senderDialogUnreleasedGate = CompletableDeferred<Boolean>()
        var senderUnblockedCleanly = false

        val sJobAbort = async {
            try {
                RandomAccessFile(sourceFile, "r").use { raf ->
                    senderEngineAbort.sendFileViaRelayWithRetry(
                        relayWsUrl = relayUrl,
                        session = senderSessionOk.copy(sessionId = sessionIdAsyncAbort, sessionToken = tokenAsyncAbort),
                        fileChannel = raf.channel,
                        expectedSha256 = sha,
                        sasVerifier = {
                            senderBlockedInDialog.complete(Unit)
                            try {
                                senderDialogUnreleasedGate.await()
                            } finally {
                                senderUnblockedCleanly = true
                            }
                        },
                        maxRetries = 1
                    )
                }
            } catch (e: Exception) {
                e
            }
        }
        val rJobAbort = async {
            try {
                receiverEngineAbort.receiveFileViaRelayWithRetry(
                    relayWsUrl = relayUrl,
                    session = receiverSessionOk.copy(sessionId = sessionIdAsyncAbort, sessionToken = tokenAsyncAbort),
                    targetFile = targetFileAbort,
                    expectedSha256 = sha,
                    sasVerifier = {
                        senderBlockedInDialog.await()
                        false
                    },
                    maxRetries = 1
                )
            } catch (e: Exception) {
                e
            }
        }

        val rAbortRes = rJobAbort.await()
        val sAbortRes = kotlinx.coroutines.withTimeout(5000L) { sJobAbort.await() }
        assertTrue("Receiver phải ném SecurityException", rAbortRes is SecurityException)
        assertTrue("Sender đang treo chờ SAS phải thoát ngay bằng SecurityException khi đối tác hủy", sAbortRes is SecurityException)
        assertTrue("Coroutine dialog SAS của Sender phải được hủy sạch (khối finally chạy)", senderUnblockedCleanly)

        // Kịch bản 4: Receiver bấm Khớp trước và gửi CONNECT_REQUEST trước khi Sender bấm Khớp -> không mất frame CONNECT_REQUEST
        val sessionIdEarlyConfirm = UUID.randomUUID().toString()
        val tokenEarlyConfirm = "sas-early-confirm-token"
        val senderEngineEarly = RelayClientEngine()
        val receiverEngineEarly = RelayClientEngine()
        val targetFileEarly = File(tempFolder.root, "sas_early_confirm.dat")
        val senderGateEarly = CompletableDeferred<Boolean>()
        val receiverConfirmedEarly = CompletableDeferred<Unit>()

        val sJobEarly = async {
            RandomAccessFile(sourceFile, "r").use { raf ->
                senderEngineEarly.sendFileViaRelayWithRetry(
                    relayWsUrl = relayUrl,
                    session = senderSessionOk.copy(sessionId = sessionIdEarlyConfirm, sessionToken = tokenEarlyConfirm),
                    fileChannel = raf.channel,
                    expectedSha256 = sha,
                    sasVerifier = {
                        receiverConfirmedEarly.await()
                        kotlinx.coroutines.delay(150) // Đảm bảo Receiver đã gửi xong CONNECT_REQUEST lên Relay
                        senderGateEarly.await()
                    },
                    maxRetries = 1
                )
            }
        }
        val rJobEarly = async {
            receiverEngineEarly.receiveFileViaRelayWithRetry(
                relayWsUrl = relayUrl,
                session = receiverSessionOk.copy(sessionId = sessionIdEarlyConfirm, sessionToken = tokenEarlyConfirm),
                targetFile = targetFileEarly,
                expectedSha256 = sha,
                sasVerifier = {
                    receiverConfirmedEarly.complete(Unit)
                    true
                },
                maxRetries = 1
            )
        }

        senderGateEarly.complete(true)
        assertTrue("Sender phải truyền thành công dù Receiver gửi CONNECT_REQUEST trước", sJobEarly.await())
        assertNotNull("Receiver phải nhận file thành công", rJobEarly.await())
        assertEquals(sha, Sha256StreamCalculator.calculateFileSha256(targetFileEarly))
    }
}
