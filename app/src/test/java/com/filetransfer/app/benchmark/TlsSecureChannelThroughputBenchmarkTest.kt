package com.filetransfer.app.benchmark

import com.filetransfer.app.core.network.tls.TlsContextFactory
import com.filetransfer.app.core.network.tls.TlsSecureChannel
import com.filetransfer.app.core.network.transport.TcpByteTransport
import com.filetransfer.app.core.protocol.ChunkFrame
import com.filetransfer.app.core.security.keystore.SoftwareKeyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.system.measureTimeMillis

/**
 * Đo kiểm thông lượng truyền tải thực tế qua [TlsSecureChannel] + [TcpByteTransport] trên loopback TCP
 * với payload 50 MB (chunks 256 KB) để ghi nhận số liệu thực nghiệm thay cho ước lượng.
 */
class TlsSecureChannelThroughputBenchmarkTest {

    @Test
    fun benchmarkTlsSecureChannel_50MB_LoopbackTcpThroughput() = runBlocking {
        val totalBytes = 50L * 1024L * 1024L
        val chunkSize = 256 * 1024
        val chunkCount = (totalBytes / chunkSize).toInt()
        val payload = ByteArray(chunkSize) { (it and 0x7F).toByte() }

        val senderKm = SoftwareKeyManager().apply { generateDeviceKeyPair() }
        val receiverKm = SoftwareKeyManager().apply { generateDeviceKeyPair() }
        val senderFp = senderKm.getDeviceCertificateSha256()!!

        val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = serverSocket.localPort
        val serverCtx = TlsContextFactory.createMtlsServerSslContext(senderKm.getTlsKeyManager())
        val clientCtx = TlsContextFactory.createPinnedMtlsClientSslContext(receiverKm.getTlsKeyManager(), senderFp)

        val serverJob = async(Dispatchers.IO) {
            val sock = serverSocket.accept().apply { tcpNoDelay = true }
            serverSocket.close()
            TlsSecureChannel.openAsServer(TcpByteTransport(sock), serverCtx)
        }
        val clientJob = async(Dispatchers.IO) {
            val sock = Socket(InetAddress.getLoopbackAddress(), port).apply { tcpNoDelay = true }
            TlsSecureChannel.openAsClient(TcpByteTransport(sock), clientCtx)
        }

        val serverCh = serverJob.await()
        val clientCh = clientJob.await()

        var receivedBytes = 0L
        val elapsedMs = measureTimeMillis {
            val receiverTask = async(Dispatchers.IO) {
                repeat(chunkCount) {
                    val frame = clientCh.receiveFrame()
                    receivedBytes += frame.payload.size.toLong()
                }
            }
            val senderTask = async(Dispatchers.IO) {
                repeat(chunkCount) { seq ->
                    serverCh.sendFrame(
                        ChunkFrame(
                            msgType = ChunkFrame.TYPE_DATA_CHUNK,
                            streamId = seq,
                            payload = payload
                        )
                    )
                }
            }
            senderTask.await()
            receiverTask.await()
        }.coerceAtLeast(1L)

        val throughputMbPerSec = (totalBytes.toDouble() / (1024.0 * 1024.0)) / (elapsedMs.toDouble() / 1000.0)
        println(
            "[BENCHMARK] TlsSecureChannel 50MB loopback (${serverCh.negotiatedProtocol}): " +
                "${"%.2f".format(throughputMbPerSec)} MB/s (${elapsedMs} ms)"
        )

        serverCh.close()
        clientCh.close()

        assertEquals(totalBytes, receivedBytes)
        assertTrue("Thông lượng TLS thực tế trên loopback phải > 5 MB/s (thực tế: ${"%.2f".format(throughputMbPerSec)} MB/s)", throughputMbPerSec > 5.0)
    }
}
