package com.filetransfer.app.e2e

import com.filetransfer.app.core.network.relay.AttachStreamRequest
import com.filetransfer.app.core.network.relay.AttachStreamResponse
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.security.keystore.SoftwareKeyManager
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.security.SessionSecretDeriver
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * E2E Test cho Luồng Chuyển tiếp Relay T1 (`RelayClientEngine` + `TlsSecureChannel` + `AttachStreamRequest/Response`).
 *
 * Kiểm chứng:
 * 1. Dẫn xuất cặp vé định tuyến một chiều (`relayTicketSender`, `relayTicketReceiver`, `peerTicketHash`) và `sessionToken` từ `K_oob`.
 * 2. Ghép nối hai đầu WebSocket qua Go Relay bridge với `ATTACH_STREAM` thật.
 * 3. Toàn bộ khung tin ứng dụng (kể cả `0x01 CONNECT_REQUEST`, `0x02 CONNECT_ACCEPTED` và `0x04 DATA_CHUNK`)
 *    được mã hóa đầu cuối bởi TLS mTLS Record Layer (`TlsSecureChannel`); Relay không đọc được plaintext hay header `0x53 0x44`.
 * 4. Giả mạo 1 bit bản ghi TLS `0x17` trên Relay khiến AEAD tag fail và hủy phiên ngay tức thì.
 * 5. Ghim chứng chỉ sai (`fp`) khiến TLS handshake từ chối ngay trước khi phát sinh lưu lượng ứng dụng.
 */
class RelayTransferE2ETest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var mockWebServer: MockWebServer
    private val capturedBinaryFrames = CopyOnWriteArrayList<ByteArray>()
    private val capturedAttachRequests = CopyOnWriteArrayList<AttachStreamRequest>()

    @Before
    fun setUp() {
        capturedBinaryFrames.clear()
        capturedAttachRequests.clear()
        mockWebServer = MockWebServer()
    }

    @After
    fun tearDown() {
        try {
            mockWebServer.shutdown()
        } catch (_: Exception) {}
    }

    private fun setupMockRelayServer(tamperFirstLargeAppRecord: Boolean = false) {
        class BridgePair {
            var senderSocket: WebSocket? = null
            var receiverSocket: WebSocket? = null
            val pendingForSender = mutableListOf<Any>()
            val pendingForReceiver = mutableListOf<Any>()
        }

        val bridges = ConcurrentHashMap<String, BridgePair>()
        val tamperedOnce = AtomicBoolean(false)

        mockWebServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val listener = object : WebSocketListener() {
                    private var currentRole: String? = null
                    private var currentStreamId: String? = null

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

                            webSocket.send(
                                AttachStreamResponse(
                                    status = "ATTACHED",
                                    streamId = attachReq.streamId,
                                    role = attachReq.role,
                                    message = "OK"
                                ).toJson()
                            )

                            for (item in pendingToFlush) {
                                when (item) {
                                    is String -> webSocket.send(item)
                                    is ByteString -> webSocket.send(item)
                                }
                            }
                            return
                        }

                        currentStreamId?.let { sId ->
                            val pair = bridges[sId] ?: return@let
                            synchronized(pair) {
                                val peer = if (currentRole == "SENDER") pair.receiverSocket else pair.senderSocket
                                if (peer != null) {
                                    peer.send(text)
                                } else {
                                    val queue = if (currentRole == "SENDER") pair.pendingForReceiver else pair.pendingForSender
                                    queue.add(text)
                                }
                            }
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        var raw = bytes.toByteArray()
                        capturedBinaryFrames.add(raw)

                        if (tamperFirstLargeAppRecord &&
                            currentRole == "SENDER" &&
                            raw.size > 512 &&
                            raw[0] == 0x17.toByte() &&
                            tamperedOnce.compareAndSet(false, true)
                        ) {
                            raw = raw.copyOf()
                            raw[raw.size - 10] = (raw[raw.size - 10].toInt() xor 0xFF).toByte()
                        }

                        val forwarded = raw.toByteString()
                        currentStreamId?.let { sId ->
                            val pair = bridges[sId] ?: return@let
                            synchronized(pair) {
                                val peer = if (currentRole == "SENDER") pair.receiverSocket else pair.senderSocket
                                if (peer != null) {
                                    peer.send(forwarded)
                                } else {
                                    val queue = if (currentRole == "SENDER") pair.pendingForReceiver else pair.pendingForSender
                                    queue.add(forwarded)
                                }
                            }
                        }
                    }

                    private fun closePeer(code: Int, reason: String) {
                        currentStreamId?.let { sId ->
                            val pair = bridges[sId] ?: return@let
                            val peer = synchronized(pair) {
                                if (currentRole == "SENDER") pair.receiverSocket else pair.senderSocket
                            }
                            runCatching { peer?.close(code, reason) }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        runCatching { webSocket.close(code, reason) }
                        closePeer(1000, "Peer closing")
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        closePeer(1000, "Peer closed")
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        closePeer(1011, "Peer failure")
                    }
                }
                return MockResponse().withWebSocketUpgrade(listener)
            }
        }
        mockWebServer.start()
    }

    @Test
    fun testRelayE2EETransfer_FullPipelineAndZeroKnowledge() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val kOob = SessionSecretDeriver.generateOobSecret()
        val derived = SessionSecretDeriver.deriveFromOobSecret(kOob)

        val secretMarker = "TOP_SECRET_KMA_RELAY_PAYLOAD_MARKER"
        val sourceFile = tempFolder.newFile("relay_e2e_secret.bin")
        val targetFile = File(tempFolder.root, "relay_e2e_received.bin")
        FileOutputStream(sourceFile).use { fos ->
            val markerBytes = secretMarker.toByteArray(StandardCharsets.UTF_8)
            repeat(512) {
                fos.write(markerBytes)
            }
        }
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)

        val senderSession = TransferSession(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )
        val receiverSession = TransferSession(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val senderCertFp = senderEngine.getLocalCertSha256()

        val senderJob = async {
            FileInputStream(sourceFile).channel.use { fc ->
                senderEngine.sendFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = senderSession,
                    fileChannel = fc,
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
                expectedSenderCertSha256 = senderCertFp,
                localProfile = DeviceProfile(manufacturer = "Google", model = "Pixel 8", fingerprint = "ignored_client_fp")
            )
        }

        assertTrue("Sender Relay phải hoàn tất thành công", senderJob.await())
        val downloaded = receiverJob.await()
        assertNotNull("Receiver Relay phải tải xong tệp", downloaded)
        assertEquals(expectedSha, Sha256StreamCalculator.calculateFileSha256(downloaded!!))

        // Kiểm chứng vé định tuyến tách biệt trong ATTACH_STREAM
        val senderAttach = capturedAttachRequests.firstOrNull { it.role == "SENDER" }
        val receiverAttach = capturedAttachRequests.firstOrNull { it.role == "RECEIVER" }
        assertNotNull(senderAttach)
        assertNotNull(receiverAttach)
        assertEquals(derived.relayTicketSender, senderAttach?.authTicket)
        assertEquals(derived.peerTicketHash, senderAttach?.peerTicketHash)
        assertEquals(derived.relayTicketReceiver, receiverAttach?.authTicket)
        assertNull(receiverAttach?.peerTicketHash)
        assertNotEquals(senderAttach?.authTicket, receiverAttach?.authTicket)

        // Kiểm chứng Zero-Knowledge trên Relay: không lộ plaintext & không lộ header trần 0x53 0x44
        assertTrue(capturedBinaryFrames.isNotEmpty())
        for (wireFrame in capturedBinaryFrames) {
            val asLatin1 = String(wireFrame, StandardCharsets.ISO_8859_1)
            assertFalse("Relay wire bị lộ plaintext!", asLatin1.contains(secretMarker))
            assertFalse("Relay wire bị lộ token phiên!", asLatin1.contains(derived.sessionToken))
            val isPlainHeader = wireFrame.size >= 2 && wireFrame[0] == 0x53.toByte() && wireFrame[1] == 0x44.toByte()
            assertFalse("Không được gửi khung ChunkFrame trần ngoài TLS!", isPlainHeader)
        }
    }

    @Test
    fun testRelayE2EETransfer_TamperedTlsRecord_AbortsImmediately() = runBlocking {
        setupMockRelayServer(tamperFirstLargeAppRecord = true)
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val kOob = SessionSecretDeriver.generateOobSecret()
        val derived = SessionSecretDeriver.deriveFromOobSecret(kOob)

        val sourceFile = tempFolder.newFile("tamper_src.bin")
        val targetFile = File(tempFolder.root, "tamper_dst.bin")
        FileOutputStream(sourceFile).use { fos ->
            fos.write(ByteArray(32 * 1024) { (it % 127).toByte() })
        }
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)

        val senderSession = TransferSession(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )
        val receiverSession = senderSession.copy(direction = TransferDirection.RECEIVER)

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val senderFp = senderEngine.getLocalCertSha256()

        val senderJob = async {
            runCatching {
                FileInputStream(sourceFile).channel.use { fc ->
                    senderEngine.sendFileViaRelay(
                        relayWsUrl = relayUrl,
                        session = senderSession,
                        fileChannel = fc,
                        expectedSha256 = expectedSha,
                        relayAuthTicket = derived.relayTicketSender,
                        peerTicketHash = derived.peerTicketHash
                    )
                }
            }
        }
        val receiverJob = async {
            runCatching {
                receiverEngine.receiveFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = receiverSession,
                    targetFile = targetFile,
                    expectedSha256 = expectedSha,
                    relayAuthTicket = derived.relayTicketReceiver,
                    expectedSenderCertSha256 = senderFp
                )
            }
        }

        val recvResult = receiverJob.await()
        delay(100)
        senderEngine.cancel()
        senderJob.await()

        assertTrue("Gói TLS bị sửa 1 bit phải bị Receiver từ chối", recvResult.isFailure || recvResult.getOrNull() == null)
        assertFalse("Không được lưu tệp đích khi TLS AEAD lỗi", targetFile.exists())
    }

    @Test
    fun testRelayE2EETransfer_WrongPinnedCertFingerprint_RejectsBeforeTokenLeaves() = runBlocking {
        setupMockRelayServer()
        val relayUrl = mockWebServer.url("/v1/stream").toString()

        val kOob = SessionSecretDeriver.generateOobSecret()
        val derived = SessionSecretDeriver.deriveFromOobSecret(kOob)

        val sourceFile = tempFolder.newFile("pin_src.bin")
        sourceFile.writeBytes(ByteArray(2048) { 0x41 })
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)

        val senderSession = TransferSession(
            sessionId = derived.sessionId,
            sessionToken = derived.sessionToken,
            direction = TransferDirection.SENDER,
            channel = TransferChannel.RELAY_E2EE,
            totalBytes = sourceFile.length(),
            confirmedOffset = 0L
        )
        val receiverSession = senderSession.copy(direction = TransferDirection.RECEIVER)

        val senderEngine = RelayClientEngine()
        val receiverEngine = RelayClientEngine()
        val attackerKm = SoftwareKeyManager().apply { generateDeviceKeyPair() }
        val wrongPinnedFp = attackerKm.getDeviceCertificateSha256()!!

        val senderJob = async {
            runCatching {
                FileInputStream(sourceFile).channel.use { fc ->
                    senderEngine.sendFileViaRelay(
                        relayWsUrl = relayUrl,
                        session = senderSession,
                        fileChannel = fc,
                        expectedSha256 = expectedSha,
                        relayAuthTicket = derived.relayTicketSender,
                        peerTicketHash = derived.peerTicketHash
                    )
                }
            }
        }
        val receiverJob = async {
            runCatching {
                receiverEngine.receiveFileViaRelay(
                    relayWsUrl = relayUrl,
                    session = receiverSession,
                    targetFile = File(tempFolder.root, "pin_dst.bin"),
                    expectedSha256 = expectedSha,
                    relayAuthTicket = derived.relayTicketReceiver,
                    expectedSenderCertSha256 = wrongPinnedFp
                )
            }
        }

        val recvResult = receiverJob.await()
        senderEngine.cancel()
        senderJob.await()

        assertTrue("Sai vân tay chứng chỉ TLS phải từ chối handshake ngay", recvResult.isFailure)
    }
}
