package com.filetransfer.app.network

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.filetransfer.app.core.network.tls.TlsContextFactory
import com.filetransfer.app.core.network.tls.TlsSecureChannel
import com.filetransfer.app.core.network.tls.TlsSocketFactory
import com.filetransfer.app.core.network.transport.TcpByteTransport
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.security.keystore.AndroidKeystoreKeyManager
import com.filetransfer.app.core.security.keystore.IKeyManager
import com.filetransfer.app.core.security.keystore.SoftwareKeyManager
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.security.SessionSecretDeriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

/**
 * Kiểm thử thực tế TLS 1.3 mTLS & QR Pinning trên Android Runtime (API 29+) (T1).
 */
@RunWith(AndroidJUnit4::class)
class Tls13AndroidTest {

    private val testContext by lazy { InstrumentationRegistry.getInstrumentation().context }
    private val targetContext by lazy { InstrumentationRegistry.getInstrumentation().targetContext }
    private val storePassword = "changeit".toCharArray()

    private fun openAsset(path: String) = testContext.assets.open(path)

    @Test
    fun testTls13TransferAndRogueCertRejectionOnAndroid(): Unit = runBlocking {
        assumeTrue("TLS 1.3 mặc định trên Android yêu cầu API 29+", Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)

        val senderKeyManager = AndroidKeystoreKeyManager(targetContext)
        val receiverKeyManager = SoftwareKeyManager().apply { generateDeviceKeyPair() }

        val tempDir = File(targetContext.cacheDir, "tls13_android_test").apply { mkdirs() }
        val completedDir = File(tempDir, "completed").apply { mkdirs() }
        val recvTempDir = File(tempDir, "temp").apply { mkdirs() }
        val srcFile = File(tempDir, "android_tls13.bin")
        FileOutputStream(srcFile).use { it.write(ByteArray(32 * 1024) { idx -> (idx % 251).toByte() }) }
        val expectedSha = Sha256StreamCalculator.calculateFileSha256(srcFile)

        try {
            val port = TlsSocketFactory.findAvailablePort()
            val serverEngine = LanTransferEngine(keyManager = senderKeyManager)
            val clientEngine = LanTransferEngine(keyManager = receiverKeyManager)
            val expectedSenderFp = serverEngine.getLocalCertSha256()
            val ready = CompletableDeferred<Unit>()

            val sJob = async(Dispatchers.IO) {
                ready.complete(Unit)
                serverEngine.startSenderServer(
                    port = port,
                    sessionToken = "android-tls13-tok",
                    file = srcFile,
                    sessionId = "android-tls13-sess",
                    expectedSha256 = expectedSha,
                    approvalMode = ApprovalMode.AUTO_ACCEPT,
                    serverTimeoutMs = 5000
                )
            }
            ready.await()
            delay(100)

            val res = clientEngine.connectReceiver(
                host = "127.0.0.1",
                port = port,
                sessionToken = "android-tls13-tok",
                sessionId = "android-tls13-sess",
                targetDirectory = completedDir,
                expectedSenderCertSha256 = expectedSenderFp,
                tempDirectory = recvTempDir
            )
            assertTrue("Truyền tải TLS mTLS trên Android thật phải thành công: ${res.exceptionOrNull()}", res.isSuccess)
            assertEquals(expectedSha, Sha256StreamCalculator.calculateFileSha256(res.getOrThrow()))
            assertTrue(sJob.await().isSuccess)

            // Xác nhận TlsSecureChannel đàm phán TLSv1.3 với AndroidKeyStore phần cứng
            val checkPort = TlsSocketFactory.findAvailablePort()
            val serverSock = ServerSocket(checkPort, 1, InetAddress.getLoopbackAddress())
            val serverCtx = TlsContextFactory.createMtlsServerSslContext(
                senderKeyManager.getTlsKeyManager(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)
            )
            val clientCtx = TlsContextFactory.createPinnedMtlsClientSslContext(
                receiverKeyManager.getTlsKeyManager(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS),
                expectedSenderFp
            )
            val chServerJob = async(Dispatchers.IO) {
                val sock = serverSock.accept().apply { tcpNoDelay = true }
                serverSock.close()
                TlsSecureChannel.openAsServer(TcpByteTransport(sock), serverCtx)
            }
            val chClientJob = async(Dispatchers.IO) {
                val sock = Socket(InetAddress.getLoopbackAddress(), checkPort).apply { tcpNoDelay = true }
                TlsSecureChannel.openAsClient(TcpByteTransport(sock), clientCtx)
            }
            val sCh = chServerJob.await()
            val cCh = chClientJob.await()
            try {
                assertEquals("TLSv1.3", sCh.negotiatedProtocol)
                assertEquals(
                    SessionSecretDeriver.toLowerHex(receiverKeyManager.getDeviceCertificateSha256()!!),
                    sCh.peerFingerprintHex
                )
            } finally {
                sCh.close()
                cCh.close()
            }

            // Kiểm tra từ chối chứng chỉ giả qua keystore/truststore rogue
            val serverSsl = openAsset("tls/test_server_keystore.p12").use {
                TlsContextFactory.createServerSslContext(
                    TlsContextFactory.loadPkcs12KeyStore(it, storePassword),
                    storePassword
                )
            }
            val rogueClientSsl = openAsset("tls/test_rogue_truststore.p12").use {
                TlsContextFactory.createClientSslContext(
                    TlsContextFactory.loadPkcs12KeyStore(it, storePassword)
                )
            }
            val port2 = TlsSocketFactory.findAvailablePort()
            val rogueFactory = TlsSocketFactory(rogueClientSsl)
            val ss = TlsSocketFactory(serverSsl).createServerSocket(port = port2, useTls = true)
            val ssJob = async(Dispatchers.IO) {
                ss.use { server ->
                    try { server.accept().use { (it as SSLSocket).startHandshake() } } catch (_: Exception) {}
                }
            }
            delay(100)
            try {
                rogueFactory.createSocket("127.0.0.1", port2, useTls = true).use {
                    (it as SSLSocket).startHandshake()
                    fail("Phải từ chối chứng chỉ giả trên Android")
                }
            } catch (_: SSLException) {
                assertTrue(true)
            } finally {
                ssJob.await()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
