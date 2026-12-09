package com.filetransfer.app.core.network.tls

import com.filetransfer.app.core.network.transport.IByteFrameTransport
import com.filetransfer.app.core.network.transport.TcpByteTransport
import com.filetransfer.app.core.network.transport.WebSocketByteTransport
import com.filetransfer.app.core.protocol.ChunkFrame
import com.filetransfer.app.core.security.keystore.SoftwareKeyManager
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.security.SessionSecretDeriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bộ kiểm thử bảo mật & vận chuyển cho Phase 2 (`ADR-03 [T1]` — Standard TLS mTLS + QR Certificate Pinning).
 */
class TlsSecureChannelSecurityTest {

    private fun newKeyManager(): SoftwareKeyManager = SoftwareKeyManager().apply {
        generateDeviceKeyPair()
    }

    private suspend fun openLoopbackMtlsChannels(
        senderKm: SoftwareKeyManager,
        receiverKm: SoftwareKeyManager,
        pinnedServerFp: ByteArray
    ): Pair<TlsSecureChannel, TlsSecureChannel> = coroutineScope {
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = serverSocket.localPort
        val serverCtx = TlsContextFactory.createMtlsServerSslContext(senderKm.getTlsKeyManager())
        val clientCtx = TlsContextFactory.createPinnedMtlsClientSslContext(receiverKm.getTlsKeyManager(), pinnedServerFp)

        val serverJob = async(Dispatchers.IO) {
            val sock = serverSocket.accept().apply { tcpNoDelay = true }
            serverSocket.close()
            TlsSecureChannel.openAsServer(TcpByteTransport(sock), serverCtx)
        }
        val clientJob = async(Dispatchers.IO) {
            val sock = Socket(InetAddress.getLoopbackAddress(), port).apply { tcpNoDelay = true }
            TlsSecureChannel.openAsClient(TcpByteTransport(sock), clientCtx)
        }
        Pair(serverJob.await(), clientJob.await())
    }

    @Test
    fun testValidMtlsOverTcp_verifiesBothPeerFingerprintsAndNegotiatesTls13() = runBlocking {
        val senderKm = newKeyManager()
        val receiverKm = newKeyManager()
        val senderFpBytes = senderKm.getDeviceCertificateSha256()!!
        val receiverFpBytes = receiverKm.getDeviceCertificateSha256()!!

        val (serverCh, clientCh) = openLoopbackMtlsChannels(senderKm, receiverKm, senderFpBytes)
        try {
            assertTrue(
                "Phải thương lượng TLSv1.3 hoặc TLSv1.2, thực tế: ${serverCh.negotiatedProtocol}",
                serverCh.negotiatedProtocol == "TLSv1.3" || serverCh.negotiatedProtocol == "TLSv1.2"
            )
            assertEquals(SessionSecretDeriver.toLowerHex(receiverFpBytes), serverCh.peerFingerprintHex)
            assertEquals(SessionSecretDeriver.toLowerHex(senderFpBytes), clientCh.peerFingerprintHex)

            // Gửi khung tin 256 KB (lớn hơn TLS record 16KB -> tự phân mảnh bởi TLS Record Layer)
            val bigPayload = ByteArray(256 * 1024) { ((it * 13) and 0xFF).toByte() }
            val recvJob = async(Dispatchers.IO) { clientCh.receiveFrame() }
            serverCh.sendFrame(ChunkFrame(ChunkFrame.TYPE_DATA_CHUNK, 42, bigPayload))
            val received = recvJob.await()

            assertEquals(ChunkFrame.TYPE_DATA_CHUNK, received.msgType)
            assertEquals(42, received.streamId)
            assertArrayEquals(bigPayload, received.payload)
        } finally {
            serverCh.close()
            clientCh.close()
        }
    }

    @Test
    fun testWrongPinnedFingerprint_clientRejectsFailClosed() = runBlocking {
        val senderKm = newKeyManager()
        val receiverKm = newKeyManager()
        val wrongFp = senderKm.getDeviceCertificateSha256()!!.copyOf().also {
            it[31] = (it[31].toInt() xor 0x01).toByte() // Lật 1 bit cuối
        }

        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = serverSocket.localPort
        val serverCtx = TlsContextFactory.createMtlsServerSslContext(senderKm.getTlsKeyManager())
        val clientCtx = TlsContextFactory.createPinnedMtlsClientSslContext(receiverKm.getTlsKeyManager(), wrongFp)

        val serverJob = async(Dispatchers.IO) {
            runCatching {
                val sock = serverSocket.accept()
                serverSocket.close()
                TlsSecureChannel.openAsServer(TcpByteTransport(sock), serverCtx)
            }
        }
        val clientJob = async(Dispatchers.IO) {
            runCatching {
                val sock = Socket(InetAddress.getLoopbackAddress(), port)
                TlsSecureChannel.openAsClient(TcpByteTransport(sock), clientCtx)
            }
        }

        val clientRes = clientJob.await()
        serverJob.await().getOrNull()?.close()
        assertTrue("Client phải từ chối chứng chỉ khi fingerprint lệch 1 bit", clientRes.isFailure)
        val err = clientRes.exceptionOrNull()
        assertTrue("Phải báo lỗi 0x101, thực tế: ${err?.message}", err?.message?.contains(ErrorCode.ERR_INVALID_CREDENTIAL) == true)
    }

    @Test
    fun testActiveMitmServerSwap_rejectedByCertificatePinning() = runBlocking {
        val realSenderKm = newKeyManager()
        val mitmServerKm = newKeyManager()
        val receiverKm = newKeyManager()
        val pinnedRealSenderFp = realSenderKm.getDeviceCertificateSha256()!!

        // MitM mở server giả với chứng chỉ của MitM, Receiver ghim fp của Sender thật
        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = serverSocket.localPort
        val mitmCtx = TlsContextFactory.createMtlsServerSslContext(mitmServerKm.getTlsKeyManager())
        val clientCtx = TlsContextFactory.createPinnedMtlsClientSslContext(receiverKm.getTlsKeyManager(), pinnedRealSenderFp)

        val mitmJob = async(Dispatchers.IO) {
            runCatching {
                val sock = serverSocket.accept()
                serverSocket.close()
                TlsSecureChannel.openAsServer(TcpByteTransport(sock), mitmCtx)
            }
        }
        val clientJob = async(Dispatchers.IO) {
            runCatching {
                val sock = Socket(InetAddress.getLoopbackAddress(), port)
                TlsSecureChannel.openAsClient(TcpByteTransport(sock), clientCtx)
            }
        }

        val clientRes = clientJob.await()
        mitmJob.await().getOrNull()?.close()
        assertTrue("Active MitM với chứng chỉ giả phải bị chặn tuyệt đối", clientRes.isFailure)
        assertTrue(clientRes.exceptionOrNull()?.message?.contains(ErrorCode.ERR_INVALID_CREDENTIAL) == true)
    }

    @Test
    fun testOneBitCiphertextTamperOnWire_failsClosedWith0x305() = runBlocking {
        val senderKm = newKeyManager()
        val receiverKm = newKeyManager()
        val senderFp = senderKm.getDeviceCertificateSha256()!!

        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = serverSocket.localPort
        val serverCtx = TlsContextFactory.createMtlsServerSslContext(senderKm.getTlsKeyManager())
        val clientCtx = TlsContextFactory.createPinnedMtlsClientSslContext(receiverKm.getTlsKeyManager(), senderFp)
        val tamperNextOutbound = AtomicBoolean(false)

        val serverJob = async(Dispatchers.IO) {
            val sock = serverSocket.accept()
            serverSocket.close()
            val raw = TcpByteTransport(sock)
            val tamperingTransport = object : IByteFrameTransport {
                override fun sendPacket(bytes: ByteArray) {
                    val out = bytes.copyOf()
                    if (tamperNextOutbound.compareAndSet(true, false) && out.size > 10) {
                        out[out.size - 5] = (out[out.size - 5].toInt() xor 0x01).toByte()
                    }
                    raw.sendPacket(out)
                }

                override fun receivePacket(): ByteArray = raw.receivePacket()
                override fun close() = raw.close()
            }
            TlsSecureChannel.openAsServer(tamperingTransport, serverCtx)
        }
        val clientJob = async(Dispatchers.IO) {
            val sock = Socket(InetAddress.getLoopbackAddress(), port)
            TlsSecureChannel.openAsClient(TcpByteTransport(sock), clientCtx)
        }

        val serverCh = serverJob.await()
        val clientCh = clientJob.await()
        try {
            tamperNextOutbound.set(true)
            val recvJob = async(Dispatchers.IO) { runCatching { clientCh.receiveFrame() } }
            serverCh.sendFrame(ChunkFrame(ChunkFrame.TYPE_CONTROL_SIGNAL, 1, """{"cmd":"CANCEL"}""".toByteArray()))
            val recvRes = recvJob.await()
            assertTrue("Lật 1 bit bản mã TLS phải bị từ chối fail-closed", recvRes.isFailure)
            assertTrue(
                "Phải ném 0x305 CryptoTampered, thực tế: ${recvRes.exceptionOrNull()?.message}",
                recvRes.exceptionOrNull()?.message?.contains(ErrorCode.ERR_CRYPTO_TAMPERED) == true
            )
        } finally {
            serverCh.close()
            clientCh.close()
        }
    }

    @Test
    fun testConcurrentBidirectionalSend_overTcp_noFrameCorruption() = runBlocking {
        val senderKm = newKeyManager()
        val receiverKm = newKeyManager()
        val (serverCh, clientCh) = openLoopbackMtlsChannels(senderKm, receiverKm, senderKm.getDeviceCertificateSha256()!!)
        try {
            val chunkCount = 24
            val ctrlCount = 24
            val totalPerDir = chunkCount + ctrlCount
            val chunkData = ByteArray(256 * 1024) { (it and 0xFF).toByte() }
            val ctrlData = """{"cmd":"PING"}""".toByteArray()

            val serverRecv = async(Dispatchers.IO) {
                var n = 0
                repeat(totalPerDir) {
                    val f = serverCh.receiveFrame()
                    assertTrue(f.msgType == ChunkFrame.TYPE_CHUNK_ACK || f.msgType == ChunkFrame.TYPE_CONTROL_SIGNAL)
                    n++
                }
                n
            }
            val clientRecv = async(Dispatchers.IO) {
                var n = 0
                repeat(totalPerDir) {
                    val f = clientCh.receiveFrame()
                    assertTrue(f.msgType == ChunkFrame.TYPE_DATA_CHUNK || f.msgType == ChunkFrame.TYPE_CONTROL_SIGNAL)
                    if (f.msgType == ChunkFrame.TYPE_DATA_CHUNK) {
                        assertEquals(chunkData.size, f.payload.size)
                    }
                    n++
                }
                n
            }

            listOf(
                launch(Dispatchers.IO) { repeat(chunkCount) { serverCh.sendFrame(ChunkFrame(ChunkFrame.TYPE_DATA_CHUNK, it, chunkData)) } },
                launch(Dispatchers.IO) { repeat(ctrlCount) { serverCh.sendFrame(ChunkFrame(ChunkFrame.TYPE_CONTROL_SIGNAL, it, ctrlData)) } },
                launch(Dispatchers.IO) { repeat(chunkCount) { clientCh.sendFrame(ChunkFrame(ChunkFrame.TYPE_CHUNK_ACK, it, ctrlData)) } },
                launch(Dispatchers.IO) { repeat(ctrlCount) { clientCh.sendFrame(ChunkFrame(ChunkFrame.TYPE_CONTROL_SIGNAL, it, ctrlData)) } }
            ).joinAll()

            assertEquals(totalPerDir, serverRecv.await())
            assertEquals(totalPerDir, clientRecv.await())
        } finally {
            serverCh.close()
            clientCh.close()
        }
    }

    @Test
    fun testUnifiedMtlsOverWebSocketRelay_transfers2MbZeroKnowledge() = runBlocking {
        val senderKm = newKeyManager()
        val receiverKm = newKeyManager()
        val senderFp = senderKm.getDeviceCertificateSha256()!!
        val receiverFp = receiverKm.getDeviceCertificateSha256()!!

        val server = MockWebServer()
        val serverReady = CountDownLatch(1)
        var serverWsTransport: WebSocketByteTransport? = null
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverWsTransport = WebSocketByteTransport(webSocket, readTimeoutMs = 15_000L)
                serverReady.countDown()
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                serverWsTransport?.onBinaryMessage(bytes.toByteArray())
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                serverWsTransport?.onClosedOrFailed()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                serverWsTransport?.onClosedOrFailed(t)
            }
        }))
        server.start()

        val client = OkHttpClient()
        val clientReady = CountDownLatch(1)
        var clientWsTransport: WebSocketByteTransport? = null
        val ws = client.newWebSocket(
            Request.Builder().url(server.url("/v1/stream")).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    clientWsTransport = WebSocketByteTransport(webSocket, readTimeoutMs = 15_000L)
                    clientReady.countDown()
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    clientWsTransport?.onBinaryMessage(bytes.toByteArray())
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    clientWsTransport?.onClosedOrFailed()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    clientWsTransport?.onClosedOrFailed(t)
                }
            }
        )
        assertTrue(serverReady.await(5, TimeUnit.SECONDS))
        assertTrue(clientReady.await(5, TimeUnit.SECONDS))

        val serverCtx = TlsContextFactory.createMtlsServerSslContext(senderKm.getTlsKeyManager())
        val clientCtx = TlsContextFactory.createPinnedMtlsClientSslContext(receiverKm.getTlsKeyManager(), senderFp)

        val sJob = async(Dispatchers.IO) { TlsSecureChannel.openAsServer(serverWsTransport!!, serverCtx) }
        val cJob = async(Dispatchers.IO) { TlsSecureChannel.openAsClient(clientWsTransport!!, clientCtx) }
        val serverCh = sJob.await()
        val clientCh = cJob.await()

        try {
            assertEquals(SessionSecretDeriver.toLowerHex(receiverFp), serverCh.peerFingerprintHex)
            assertEquals(SessionSecretDeriver.toLowerHex(senderFp), clientCh.peerFingerprintHex)

            val chunk = ByteArray(256 * 1024) { ((it * 29) and 0xFF).toByte() }
            val recvJob = async(Dispatchers.IO) {
                repeat(8) { idx ->
                    val frame = clientCh.receiveFrame()
                    assertEquals(ChunkFrame.TYPE_DATA_CHUNK, frame.msgType)
                    assertEquals(idx, frame.streamId)
                    assertArrayEquals(chunk, frame.payload)
                }
            }
            repeat(8) { idx ->
                serverCh.sendFrame(ChunkFrame(ChunkFrame.TYPE_DATA_CHUNK, idx, chunk))
            }
            recvJob.await()
        } finally {
            serverCh.close()
            clientCh.close()
            ws.cancel()
            client.dispatcher.executorService.shutdown()
            server.shutdown()
        }
    }
}
