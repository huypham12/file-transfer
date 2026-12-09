package com.filetransfer.app.core.network.tls

import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.domain.model.ApprovalMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.net.ServerSocket
import java.security.MessageDigest
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

/**
 * Kiểm thử tích hợp TLS 1.3 thật cho [TlsContextFactory], [TlsSocketFactory] và [LanTransferEngine] (P1-3).
 */
class Tls13SocketIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val storePassword = "changeit".toCharArray()

    private fun openResource(path: String) =
        requireNotNull(javaClass.classLoader?.getResourceAsStream(path)) {
            "Không tìm thấy resource kiểm thử: $path"
        }

    private fun createServerContext() = openResource("tls/test_server_keystore.p12").use { stream ->
        val ks = TlsContextFactory.loadPkcs12KeyStore(stream, storePassword)
        TlsContextFactory.createServerSslContext(ks, storePassword)
    }

    private fun createTrustedClientContext() = openResource("tls/test_server_truststore.p12").use { stream ->
        val ts = TlsContextFactory.loadPkcs12KeyStore(stream, storePassword)
        TlsContextFactory.createClientSslContext(ts)
    }

    private fun createRogueClientContext() = openResource("tls/test_rogue_truststore.p12").use { stream ->
        val ts = TlsContextFactory.loadPkcs12KeyStore(stream, storePassword)
        TlsContextFactory.createClientSslContext(ts)
    }

    private fun getServerCertSha256(): ByteArray = openResource("tls/test_server_truststore.p12").use { stream ->
        val ts = TlsContextFactory.loadPkcs12KeyStore(stream, storePassword)
        val cert = ts.getCertificate("server")
        MessageDigest.getInstance("SHA-256").digest(cert.encoded)
    }

    private fun createSampleFile(name: String, sizeBytes: Int): File {
        val file = tempFolder.newFile(name)
        FileOutputStream(file).use { fos ->
            val buf = ByteArray(1024) { (it % 253).toByte() }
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
    fun testTls13HandshakeSucceedsAndNegotiatesTls13(): Unit = runBlocking {
        val serverFactory = TlsSocketFactory(createServerContext())
        val clientFactory = TlsSocketFactory(createTrustedClientContext())
        val port = TlsSocketFactory.findAvailablePort()

        val serverSocket = serverFactory.createServerSocket(port = port, useTls = true)
        val serverJob = async(Dispatchers.IO) {
            serverSocket.use { ss ->
                ss.accept().use { accepted ->
                    val sslAccepted = accepted as SSLSocket
                    sslAccepted.startHandshake()
                    val protocol = sslAccepted.session.protocol
                    val data = accepted.getInputStream().read()
                    accepted.getOutputStream().write(data)
                    accepted.getOutputStream().flush()
                    protocol
                }
            }
        }

        delay(100)
        val clientProtocol = clientFactory.createSocket(
            host = "127.0.0.1",
            port = port,
            useTls = true
        ).use { socket ->
            val sslClient = socket as SSLSocket
            sslClient.startHandshake()
            sslClient.outputStream.write(0x5A)
            sslClient.outputStream.flush()
            val echoed = sslClient.inputStream.read()
            assertEquals(0x5A, echoed)
            sslClient.session.protocol
        }

        val serverProtocol = serverJob.await()
        assertEquals("TLSv1.3", clientProtocol)
        assertEquals("TLSv1.3", serverProtocol)
    }

    @Test
    fun testLanTransferEngineWithRealTls13TransfersFileSafely(): Unit = runBlocking {
        val sourceFile = createSampleFile("tls13_payload.bin", 64 * 1024)
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetDir = tempFolder.newFolder("tls_received")
        val tempDir = tempFolder.newFolder("tls_temp")

        val serverEngine = LanTransferEngine(socketFactory = TlsSocketFactory(createServerContext()))
        val receiverEngine = LanTransferEngine(
            socketFactory = TlsSocketFactory(createPinnedClientSslContextOrTrusted())
        )

        val port = TlsSocketFactory.findAvailablePort()
        val token = "tls13-session-token"
        val sessionId = "tls13-session-001"
        val ready = CompletableDeferred<Unit>()

        val senderJob = async(Dispatchers.IO) {
            ready.complete(Unit)
            serverEngine.startSenderServer(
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

        val recvResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = token,
            sessionId = sessionId,
            targetDirectory = targetDir,
            expectedSenderCertSha256 = serverEngine.getLocalCertSha256(),
            tempDirectory = tempDir
        )

        assertTrue("Truyền nhận LAN với TLS 1.3 phải thành công", recvResult.isSuccess)
        val received = recvResult.getOrThrow()
        assertEquals(expectedSha, Sha256StreamCalculator.calculateFileSha256(received))
        assertTrue(senderJob.await().isSuccess)
    }

    private fun createPinnedClientSslContextOrTrusted() =
        TlsContextFactory.createPinnedClientSslContext(getServerCertSha256())

    @Test
    fun testUntrustedCertificateIsRejectedWithSslHandshakeException(): Unit = runBlocking {
        val serverFactory = TlsSocketFactory(createServerContext())
        val rogueClientFactory = TlsSocketFactory(createRogueClientContext())
        val port = TlsSocketFactory.findAvailablePort()

        val serverSocket = serverFactory.createServerSocket(port = port, useTls = true)
        val serverJob = async(Dispatchers.IO) {
            serverSocket.use { ss ->
                try {
                    ss.accept().use { accepted ->
                        (accepted as SSLSocket).startHandshake()
                    }
                } catch (_: Exception) {}
            }
        }

        delay(100)
        try {
            rogueClientFactory.createSocket("127.0.0.1", port, useTls = true).use { socket ->
                (socket as SSLSocket).startHandshake()
                fail("Client dùng TrustStore không khớp bắt buộc phải từ chối chứng chỉ giả")
            }
        } catch (e: SSLHandshakeException) {
            assertTrue(true)
        } catch (e: SSLException) {
            assertTrue(true)
        } finally {
            serverJob.await()
        }
    }

    @Test
    fun testTlsClientDoesNotDowngradeToPlaintextTcpServer(): Unit = runBlocking {
        val clientFactory = TlsSocketFactory(createTrustedClientContext())
        val port = TlsSocketFactory.findAvailablePort()

        val plainServer = ServerSocket(port)
        val serverReady = CompletableDeferred<Unit>()
        val serverJob = async(Dispatchers.IO) {
            plainServer.use { ss ->
                serverReady.complete(Unit)
                try {
                    ss.accept().use { accepted ->
                        accepted.getOutputStream().write("PLAINTEXT_NOT_TLS".toByteArray())
                        accepted.getOutputStream().flush()
                        delay(150)
                    }
                } catch (_: Exception) {}
            }
        }

        serverReady.await()
        try {
            clientFactory.createSocket("127.0.0.1", port, useTls = true).use { socket ->
                val sslSocket = socket as SSLSocket
                sslSocket.startHandshake()
                fail("Client yêu cầu TLS tuyệt đối không được phép hạ cấp xuống TCP không mã hóa")
            }
        } catch (e: Exception) {
            assertTrue(
                "Ngoại lệ phải đến từ lỗi TLS handshake hoặc đóng luồng EOF chứ không phải lỗi kết nối TCP",
                e is SSLException || e is java.io.EOFException
            )
        } finally {
            serverJob.await()
        }
    }
}
