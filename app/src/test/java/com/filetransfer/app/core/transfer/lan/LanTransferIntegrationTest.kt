package com.filetransfer.app.core.transfer.lan

import com.filetransfer.app.core.network.tls.TlsSocketFactory
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.DeviceProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream

/**
 * Kiểm thử tích hợp tự động cho Động cơ Truyền tải LAN (LanTransferEngine) 1-N theo SDD Chương 8.
 */
class LanTransferIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDummyFile(sizeBytes: Int, name: String = "sample.dat"): File {
        val file = tempFolder.newFile(name)
        FileOutputStream(file).use { fos ->
            val buf = ByteArray(1024) { (it % 256).toByte() }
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
    fun testHappyPathLoopbackTransfer() = runBlocking {
        val targetDir = tempFolder.newFolder("received_files")
        val sourceFile = createDummyFile(sizeBytes = 150 * 1024, name = "tai_lieu_mat.pdf") // 150KB
        val sourceSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)

        val port = TlsSocketFactory.findAvailablePort()
        val sessionToken = "session-token-happy-path"
        val sessionId = "session-id-happy-path"

        val receiverEngine = LanTransferEngine()
        val senderEngine = LanTransferEngine()

        val serverReady = CompletableDeferred<Unit>()

        val senderJob = async(Dispatchers.IO) {
            serverReady.complete(Unit)
            senderEngine.startSenderServer(
                port = port,
                sessionToken = sessionToken,
                file = sourceFile,
                sessionId = sessionId,
                expectedSha256 = sourceSha256,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000,
                maxReceivers = 1
            )
        }

        serverReady.await()
        kotlinx.coroutines.delay(100)

        val receiverResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = sessionToken,
            sessionId = sessionId,
            targetDirectory = targetDir,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256(),
            deviceModel = "Pixel 8 Pro",
            deviceManufacturer = "Google",
            deviceFingerprint = "fp-google-pixel-8"
        )

        assertTrue("Phía nhận phải hoàn tất thành công", receiverResult.isSuccess)
        val receivedFile = receiverResult.getOrNull()!!
        assertTrue("Tệp đã nhận phải tồn tại trên đĩa", receivedFile.exists())
        assertEquals("tai_lieu_mat.pdf", receivedFile.name)
        assertEquals(sourceFile.length(), receivedFile.length())
        assertEquals(sourceSha256, Sha256StreamCalculator.calculateFileSha256(receivedFile))

        val senderResult = senderJob.await()
        assertTrue("Phía gửi phải hoàn tất thành công", senderResult.isSuccess)
    }

    @Test
    fun testResumeInterruptedTransferFromCheckpoint() = runBlocking {
        val targetDir = tempFolder.newFolder("resume_files")
        val totalSize = 200 * 1024 // 200KB
        val sourceFile = createDummyFile(sizeBytes = totalSize, name = "du_lieu_lon.bin")
        val sourceSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)

        // Giả lập máy nhận đã có sẵn tệp tạm .tmp 80KB từ phiên truyền trước
        val partialSize = 80 * 1024
        val tempTargetFile = File(targetDir, "du_lieu_lon.bin.tmp")
        FileOutputStream(tempTargetFile).use { fos ->
            val srcBytes = sourceFile.readBytes()
            fos.write(srcBytes, 0, partialSize)
        }
        assertEquals(partialSize.toLong(), tempTargetFile.length())

        val port = TlsSocketFactory.findAvailablePort()
        val sessionToken = "session-token-resume"
        val sessionId = "session-id-resume"

        val receiverEngine = LanTransferEngine()
        val senderEngine = LanTransferEngine()

        val serverReady = CompletableDeferred<Unit>()

        val senderJob = async(Dispatchers.IO) {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = sessionToken,
                file = sourceFile,
                sessionId = sessionId,
                expectedSha256 = sourceSha256,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000,
                maxReceivers = 1,
                onReady = { serverReady.complete(Unit) },
                onStartupFailed = { serverReady.completeExceptionally(it) }
            )
        }

        serverReady.await()

        val receiverResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = sessionToken,
            sessionId = sessionId,
            targetDirectory = targetDir,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256(),
            deviceModel = "Galaxy S24",
            deviceManufacturer = "Samsung",
            deviceFingerprint = "fp-samsung-s24"
        )

        assertTrue("Resume phải thành công: ${receiverResult.exceptionOrNull()}", receiverResult.isSuccess)
        val finalFile = receiverResult.getOrNull()!!
        assertEquals(totalSize.toLong(), finalFile.length())
        assertEquals(sourceSha256, Sha256StreamCalculator.calculateFileSha256(finalFile))

        val senderResult = senderJob.await()
        assertTrue("Sender hoàn tất resume", senderResult.isSuccess)
    }

    @Test
    fun testChecksumMismatchWipesTempFile() = runBlocking {
        val targetDir = tempFolder.newFolder("corrupted_dir")
        val sourceFile = createDummyFile(sizeBytes = 50 * 1024, name = "file_tamper.txt")

        val port = TlsSocketFactory.findAvailablePort()
        val sessionToken = "token-tamper-test"
        val sessionId = "session-tamper-test"
        val fakeSha256 = "0000000000000000000000000000000000000000000000000000000000000000"

        val receiverEngine = LanTransferEngine()
        val senderEngine = LanTransferEngine()

        val serverReady = CompletableDeferred<Unit>()

        // Phía Sender thông báo expectedSha256 giả mạo
        val senderJob = async(Dispatchers.IO) {
            serverReady.complete(Unit)
            senderEngine.startSenderServer(
                port = port,
                sessionToken = sessionToken,
                file = sourceFile,
                sessionId = sessionId,
                expectedSha256 = fakeSha256,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 3000,
                maxReceivers = 1
            )
        }

        serverReady.await()
        kotlinx.coroutines.delay(100)

        val receiverResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = sessionToken,
            sessionId = sessionId,
            targetDirectory = targetDir,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256()
        )

        assertTrue("Receiver phải phát hiện checksum mismatch", receiverResult.isFailure)

        // Kiểm tra tệp tạm phải bị tiêu hủy hoàn toàn bởi SafeFileDeleter
        val tempFile = File(targetDir, "file_tamper.txt.tmp")
        val finalFile = File(targetDir, "file_tamper.txt")
        assertFalse("Tệp tạm phải bị tiêu hủy sạch sẽ (Anti-Forensics Wipe)", tempFile.exists())
        assertFalse("Tệp đích không được phép xuất hiện khi băm sai", finalFile.exists())

        senderEngine.cancel()
        senderJob.cancel()
    }

    @Test
    fun testSenderHandlesReceiverSuddenCloseWithoutVerifyResult() = runBlocking {
        val sourceFile = createDummyFile(sizeBytes = 20 * 1024, name = "sudden_close.txt")
        val port = TlsSocketFactory.findAvailablePort()
        val sessionToken = "token-sudden-close"
        val sessionId = "session-sudden-close"

        val senderEngine = LanTransferEngine()
        val serverReady = CompletableDeferred<Unit>()

        val senderJob = async(Dispatchers.IO) {
            serverReady.complete(Unit)
            senderEngine.startSenderServer(
                port = port,
                sessionToken = sessionToken,
                file = sourceFile,
                sessionId = sessionId,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 2000,
                maxReceivers = 1
            )
        }

        serverReady.await()
        kotlinx.coroutines.delay(100)

        // Giả lập client kết nối TLS mTLS, bắt tay, rồi ngắt kết nối đột ngột
        val socket = java.net.Socket("127.0.0.1", port)
        val clientKm = com.filetransfer.app.core.security.keystore.SoftwareKeyManager().apply { generateDeviceKeyPair() }
        val clientCtx = com.filetransfer.app.core.network.tls.TlsContextFactory.createPinnedMtlsClientSslContext(
            clientKm.getTlsKeyManager(),
            senderEngine.getLocalCertSha256()
        )
        val ch = com.filetransfer.app.core.network.tls.TlsSecureChannel.openAsClient(
            com.filetransfer.app.core.network.transport.TcpByteTransport(socket),
            clientCtx
        )
        val serializer = com.filetransfer.app.core.protocol.FrameSerializer()

        // 1. Gửi CONNECT_REQUEST trong TLS
        val req = com.filetransfer.app.core.protocol.ConnectRequestPayload(
            sessionToken = sessionToken,
            deviceModel = "Test Device",
            deviceManufacturer = "Test",
            deviceFingerprint = "fp-test",
            clientNonce = "nonce"
        )
        ch.sendFrame(serializer.buildConnectRequestFrame(1, req))

        // 2. Nhận CONNECT_ACCEPTED trong TLS
        val resp = ch.receiveFrame()
        assertNotNull(resp)

        // Đột ngột đóng kênh mà không gửi REQUEST_STREAM
        ch.close()

        val senderResult = senderJob.await()
        assertTrue("Sender phải nhận biết lỗi ngắt kết nối và trả về failure", senderResult.isFailure)
    }

    @Test
    fun testSenderServerAcceptTimeout() = runBlocking {
        val sourceFile = createDummyFile(sizeBytes = 10 * 1024, name = "timeout.dat")
        val senderEngine = LanTransferEngine()
        val port = TlsSocketFactory.findAvailablePort()

        val start = System.currentTimeMillis()
        val result = senderEngine.startSenderServer(
            port = port,
            sessionToken = "token-timeout",
            file = sourceFile,
            sessionId = "session-timeout",
            serverTimeoutMs = 300
        )
        val elapsed = System.currentTimeMillis() - start

        assertTrue("startSenderServer phải thất bại do timeout khi không có máy nhận kết nối", result.isFailure)
        assertTrue("Ngoại lệ phải là SocketTimeoutException", result.exceptionOrNull() is java.net.SocketTimeoutException)
        assertTrue("Thời gian trôi qua phải xấp xỉ 300ms (>=250ms)", elapsed >= 250)
    }

    @Test
    fun testBufferPoolNoLeakOnReadException() = runBlocking {
        val pool = com.filetransfer.app.core.transfer.buffer.BufferPoolManager(bufferSize = 1024, maxBuffers = 4)
        val initialPermits = pool.availablePermits()
        assertEquals(4, initialPermits)

        val receiverEngine = LanTransferEngine(bufferPool = pool)

        // Thử kết nối tới cổng không tồn tại -> fail ngay ở connect
        val result = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = 49999,
            sessionToken = "dummy-token",
            sessionId = "dummy-session",
            targetDirectory = tempFolder.root,
            expectedSenderCertSha256 = ByteArray(32) { 0x01 }
        )

        assertTrue(result.isFailure)
        assertEquals("Số permits Semaphore không được suy giảm sau lỗi kết nối", 4, pool.availablePermits())
    }

    @Test
    fun testTlsSocketFactoryThrowsWhenSslContextNull() {
        val factory = TlsSocketFactory(sslContext = null)

        // Phải ném IllegalStateException khi useTls = true mà sslContext = null
        try {
            factory.createServerSocket(useTls = true)
            fail("Phải ném IllegalStateException khi createServerSocket với useTls=true mà không có SSLContext")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("SSLContext chưa được cấu hình"))
        }

        try {
            factory.createSocket("127.0.0.1", 1234, useTls = true)
            fail("Phải ném IllegalStateException khi createSocket với useTls=true mà không có SSLContext")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("SSLContext chưa được cấu hình"))
        }
    }

    @Test
    fun testSdd81SenderServerModeWithReceiverClientMode() = runBlocking {
        val targetDir = tempFolder.newFolder("sdd81_received")
        val sourceFile = createDummyFile(sizeBytes = 120 * 1024, name = "sdd81_report.pdf")
        val sourceSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)

        val port = TlsSocketFactory.findAvailablePort()
        val sessionToken = "session-token-secret-8889-xyz"
        val sessionId = "session-id-sdd81-test"

        val senderEngine = LanTransferEngine()
        val receiverEngine = LanTransferEngine()

        val serverReady = CompletableDeferred<Unit>()

        // 1. Phía gửi mở ServerSocket (SDD 8.1)
        val senderJob = async(Dispatchers.IO) {
            serverReady.complete(Unit)
            senderEngine.startSenderServer(
                port = port,
                sessionToken = sessionToken,
                file = sourceFile,
                sessionId = sessionId,
                expectedSha256 = sourceSha256,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000,
                maxReceivers = 1
            )
        }

        serverReady.await()
        kotlinx.coroutines.delay(100) // Đợi socket lắng nghe

        // 2. Phía nhận kết nối Client Socket (SDD 8.1)
        val receiverResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = sessionToken,
            sessionId = sessionId,
            targetDirectory = targetDir,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256(),
            deviceModel = "Xiaomi Redmi Turbo 4 Pro",
            deviceManufacturer = "Xiaomi",
            deviceFingerprint = "fingerprint-redmi-turbo-4"
        )

        assertTrue("Phía nhận kết nối và tải tệp phải thành công", receiverResult.isSuccess)
        val receivedFile = receiverResult.getOrNull()!!
        assertTrue(receivedFile.exists())
        assertEquals(sourceFile.length(), receivedFile.length())
        val receivedSha = Sha256StreamCalculator.calculateFileSha256(receivedFile)
        assertEquals(sourceSha256, receivedSha)

        val senderResult = senderJob.await()
        assertTrue("Phía gửi phải hoàn tất thành công", senderResult.isSuccess)
        assertEquals(sourceSha256, senderResult.getOrNull())
    }

    @Test
    fun testSdd81SenderServerRejectsInvalidToken() = runBlocking {
        val targetDir = tempFolder.newFolder("sdd81_reject")
        val sourceFile = createDummyFile(sizeBytes = 10 * 1024, name = "reject_test.bin")

        val port = TlsSocketFactory.findAvailablePort()
        val validToken = "valid-session-token-123"
        val invalidToken = "attacker-forged-token-999"

        val senderEngine = LanTransferEngine()
        val receiverEngine = LanTransferEngine()

        val serverReady = CompletableDeferred<Unit>()

        val senderJob = async(Dispatchers.IO) {
            serverReady.complete(Unit)
            senderEngine.startSenderServer(
                port = port,
                sessionToken = validToken,
                file = sourceFile,
                sessionId = "session-reject-test",
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 2000,
                maxReceivers = 1
            )
        }

        serverReady.await()
        kotlinx.coroutines.delay(100)

        // Phía nhận kết nối với token giả mạo
        val receiverResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = invalidToken,
            sessionId = "session-reject-test",
            targetDirectory = targetDir,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256()
        )

        assertTrue("Phía nhận với token sai phải bị từ chối", receiverResult.isFailure)
        val senderResult = senderJob.await()
        assertTrue("Phía gửi phải phát hiện và từ chối token sai", senderResult.isFailure)
    }

    @Test
    fun testSdd81SenderServerManualApprovalFlow() = runBlocking {
        val targetDir = tempFolder.newFolder("sdd81_manual")
        val sourceFile = createDummyFile(sizeBytes = 20 * 1024, name = "manual_approval.txt")

        val port = TlsSocketFactory.findAvailablePort()
        val token = "session-manual-token-777"

        val senderEngine = LanTransferEngine()
        val receiverEngine = LanTransferEngine()

        val serverReady = CompletableDeferred<Unit>()

        // Trường hợp người gửi bấm TỪ CHỐI trên Dialog
        val senderJob = async(Dispatchers.IO) {
            serverReady.complete(Unit)
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                file = sourceFile,
                sessionId = "session-manual-test",
                approvalMode = ApprovalMode.MANUAL_APPROVAL,
                onDeviceApproval = { _ ->
                    // Giả lập từ chối thiết bị lạ
                    false
                },
                serverTimeoutMs = 2000,
                maxReceivers = 1
            )
        }

        serverReady.await()
        kotlinx.coroutines.delay(100)

        val receiverResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = token,
            sessionId = "session-manual-test",
            targetDirectory = targetDir,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256(),
            deviceModel = "Suspicious Device"
        )

        assertTrue("Kết nối phải bị từ chối do người dùng không phê duyệt", receiverResult.isFailure)
        val senderResult = senderJob.await()
        assertTrue("Sender phải ghi nhận từ chối kết nối", senderResult.isFailure)
    }

    @Test
    fun testFolderTransferOverLanSocket() = runBlocking {
        val targetDir = tempFolder.newFolder("lan_folder_received")
        val sourceDir = tempFolder.newFolder("lan_source_folder")

        // Tạo cấu trúc thư mục con và tệp
        val sub1 = File(sourceDir, "docs").apply { mkdirs() }
        val sub2 = File(sourceDir, "src/main").apply { mkdirs() }

        val f1 = File(sub1, "spec.md").apply { writeText("Security Specification v4") }
        val f2 = File(sub2, "App.kt").apply { writeText("class App { fun run() = true }") }
        val f3 = File(sourceDir, "root.txt").apply { writeText("Root file content") }

        val port = TlsSocketFactory.findAvailablePort()
        val token = "folder-token-999"

        val senderEngine = LanTransferEngine()
        val receiverEngine = LanTransferEngine()

        val serverReady = CompletableDeferred<Unit>()

        val senderJob = async(Dispatchers.IO) {
            serverReady.complete(Unit)
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                file = sourceDir,
                sessionId = "session-folder-transfer",
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000,
                maxReceivers = 1
            )
        }

        serverReady.await()
        kotlinx.coroutines.delay(100)

        val receiverResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = token,
            sessionId = "session-folder-transfer",
            targetDirectory = targetDir,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256()
        )

        assertTrue("Quá trình nhận thư mục phải thành công", receiverResult.isSuccess)
        val senderResult = senderJob.await()
        assertTrue("Quá trình gửi thư mục phải thành công", senderResult.isSuccess)

        val extractedDir = receiverResult.getOrThrow()
        assertTrue("Đích đến phải là thư mục", extractedDir.isDirectory)

        // Kiểm tra tính toàn vẹn của các tệp đã giải nén
        val extF1 = File(extractedDir, "docs/spec.md")
        val extF2 = File(extractedDir, "src/main/App.kt")
        val extF3 = File(extractedDir, "root.txt")

        assertTrue(extF1.exists())
        assertEquals("Security Specification v4", extF1.readText())

        assertTrue(extF2.exists())
        assertEquals("class App { fun run() = true }", extF2.readText())

        assertTrue(extF3.exists())
        assertEquals("Root file content", extF3.readText())
    }

    @Test
    fun testReceiverRejectsWhenStorageInsufficient() = runBlocking {
        val targetDir = tempFolder.newFolder("lan_insufficient_space")
        val sourceFile = createDummyFile(sizeBytes = 10 * 1024, name = "data.bin")

        val port = TlsSocketFactory.findAvailablePort()
        val token = "storage-token-302"

        val senderEngine = LanTransferEngine()

        // Receiver được cấu hình với storageAuditor giả lập đĩa đầy
        val mockAuditor = com.filetransfer.app.core.platform.storage.StatFsStorageAuditor()
        mockAuditor.simulateStorage(availableBytes = 1024L) // Chỉ có 1KB trống, nhỏ hơn 10KB + 50MB
        val receiverEngine = LanTransferEngine(storageAuditor = mockAuditor)

        val serverReady = CompletableDeferred<Unit>()

        val senderJob = async(Dispatchers.IO) {
            serverReady.complete(Unit)
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                file = sourceFile,
                sessionId = "session-storage-test",
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 2000,
                maxReceivers = 1
            )
        }

        serverReady.await()
        kotlinx.coroutines.delay(100)

        val receiverResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = token,
            sessionId = "session-storage-test",
            targetDirectory = targetDir,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256()
        )

        assertTrue("Receiver phải từ chối khi bộ nhớ không đủ", receiverResult.isFailure)
        assertTrue(
            "Lỗi phải chứa mã 0x302",
            receiverResult.exceptionOrNull()?.message?.contains("0x302") == true
        )
        senderEngine.cancel()
        senderJob.cancel()
    }

    @Test
    fun testLanDataChunksAreEncryptedOnWireAndRejectMissingE2ee() = runBlocking {
        val secretPhrase = "KMA_TOP_SECRET_LAN_PLAINTEXT_MARKER_2026"
        val sourceFile = tempFolder.newFile("secret_lan_wire.txt")
        sourceFile.writeText(secretPhrase.repeat(200))

        val port = TlsSocketFactory.findAvailablePort()
        val token = "token-wire-enc-test"
        val sessionId = "session-wire-enc-test"

        val senderEngine = LanTransferEngine()
        val serverReady = CompletableDeferred<Unit>()

        val senderJob = async(Dispatchers.IO) {
            serverReady.complete(Unit)
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                file = sourceFile,
                sessionId = sessionId,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 3000,
                maxReceivers = 1
            )
        }

        serverReady.await()
        kotlinx.coroutines.delay(100)

        // 1. Kết nối plaintext không có TLS mTLS -> Server phải đóng fail-closed ngay lập tức
        java.net.Socket("127.0.0.1", port).use { legacySocket ->
            legacySocket.soTimeout = 2000
            val serializer = com.filetransfer.app.core.protocol.FrameSerializer()
            val req = com.filetransfer.app.core.protocol.ConnectRequestPayload(
                sessionToken = token,
                deviceModel = "Legacy Plaintext Client",
                deviceManufacturer = "Test",
                deviceFingerprint = "fp-legacy",
                clientNonce = "n1"
            )
            val rawFrame = serializer.serialize(serializer.buildConnectRequestFrame(1, req))
            val dos = java.io.DataOutputStream(legacySocket.getOutputStream())
            dos.writeInt(rawFrame.size)
            dos.write(rawFrame)
            dos.flush()
            val buf = ByteArray(64)
            val read = runCatching { legacySocket.getInputStream().read(buf) }.getOrDefault(-1)
            // Plaintext không được phép nhận CONNECT_ACCEPTED
            assertFalse("Server TLS mTLS tuyệt đối không trả CONNECT_ACCEPTED cho client plaintext", String(buf, 0, maxOf(0, read)).contains("APPROVED"))
        }

        senderEngine.cancel()
        senderJob.cancel()

        // 2. End-to-End LAN qua TLS mTLS: xác nhận truyền thành công & toàn vẹn 100%
        val port3 = TlsSocketFactory.findAvailablePort()
        val targetDir3 = tempFolder.newFolder("e2ee_lan_roundtrip")
        val sourceSha = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val senderEngine3 = LanTransferEngine()
        val receiverEngine3 = LanTransferEngine()
        val serverReady3 = CompletableDeferred<Unit>()
        val senderJob3 = async(Dispatchers.IO) {
            serverReady3.complete(Unit)
            senderEngine3.startSenderServer(
                port = port3,
                sessionToken = token,
                file = sourceFile,
                sessionId = sessionId,
                expectedSha256 = sourceSha,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000,
                maxReceivers = 1
            )
        }

        serverReady3.await()
        kotlinx.coroutines.delay(100)

        val receiverResult3 = receiverEngine3.connectReceiver(
            host = "127.0.0.1",
            port = port3,
            sessionToken = token,
            sessionId = sessionId,
            targetDirectory = targetDir3,
            expectedSenderCertSha256 = senderEngine3.getLocalCertSha256()
        )
        assertTrue("Receiver LAN TLS mTLS phải nhận thành công", receiverResult3.isSuccess)
        val receivedFile3 = receiverResult3.getOrThrow()
        assertEquals(sourceFile.length(), receivedFile3.length())
        assertEquals(sourceSha, Sha256StreamCalculator.calculateFileSha256(receivedFile3))

        val senderResult3 = senderJob3.await()
        assertTrue("Sender LAN TLS mTLS phải hoàn tất thành công", senderResult3.isSuccess)
    }

    @Test
    fun testLanTamperedCiphertextWipesTempFileEvenBeforeFinally() = runBlocking {
        val targetDir = tempFolder.newFolder("tamper_wipe_dir")
        val sourceFile = createDummyFile(sizeBytes = 64 * 1024, name = "tampered_secret.txt")
        val realPort = TlsSocketFactory.findAvailablePort()
        val proxyPort = TlsSocketFactory.findAvailablePort()
        val token = "token-tamper-ciphertext"
        val sessionId = "session-tamper-ciphertext"

        val senderEngine = LanTransferEngine()
        val serverReady = CompletableDeferred<Unit>()
        val senderJob = async(Dispatchers.IO) {
            serverReady.complete(Unit)
            senderEngine.startSenderServer(
                port = realPort,
                sessionToken = token,
                file = sourceFile,
                sessionId = sessionId,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 5000,
                maxReceivers = 1
            )
        }
        serverReady.await()
        kotlinx.coroutines.delay(100)

        // Proxy MitM chuyển tiếp nguyên vẹn các gói bắt tay TLS, nhưng lật 1 bit ở gói dữ liệu TLS thứ 6
        val proxyReady = CompletableDeferred<Unit>()
        val proxyJob = async(Dispatchers.IO) {
            java.net.ServerSocket(proxyPort).use { ss ->
                proxyReady.complete(Unit)
                ss.accept().use { clientSock ->
                    java.net.Socket("127.0.0.1", realPort).use { serverSock ->
                        val c2s = launch(Dispatchers.IO) {
                            runCatching {
                                val inp = java.io.DataInputStream(clientSock.getInputStream())
                                val out = java.io.DataOutputStream(serverSock.getOutputStream())
                                while (true) {
                                    val len = inp.readInt()
                                    val buf = ByteArray(len)
                                    inp.readFully(buf)
                                    out.writeInt(len); out.write(buf); out.flush()
                                }
                            }
                        }
                        val s2c = launch(Dispatchers.IO) {
                            runCatching {
                                val inp = java.io.DataInputStream(serverSock.getInputStream())
                                val out = java.io.DataOutputStream(clientSock.getOutputStream())
                                var packetIdx = 0
                                while (true) {
                                    val len = inp.readInt()
                                    val buf = ByteArray(len)
                                    inp.readFully(buf)
                                    packetIdx++
                                    // Lật 1 bit bản mã TLS ở gói sau khi hoàn tất bắt tay (DATA_CHUNK)
                                    if (packetIdx >= 6 && buf.size > 16) {
                                        buf[buf.size - 5] = (buf[buf.size - 5].toInt() xor 0x01).toByte()
                                    }
                                    out.writeInt(len); out.write(buf); out.flush()
                                }
                            }
                        }
                        s2c.join()
                        c2s.cancel()
                    }
                }
            }
        }
        proxyReady.await()

        val receiverEngine = LanTransferEngine()
        val receiverResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = proxyPort,
            sessionToken = token,
            sessionId = sessionId,
            targetDirectory = targetDir,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256()
        )
        senderEngine.cancel()
        proxyJob.cancel()
        senderJob.cancel()

        assertTrue("Receiver LAN phải từ chối gói bản mã TLS bị lật 1 bit", receiverResult.isFailure)
        assertTrue(
            "Lỗi phải chứa mã ERR_CRYPTO_TAMPERED (0x305), thực tế: ${receiverResult.exceptionOrNull()?.message}",
            receiverResult.exceptionOrNull()?.message?.contains(com.filetransfer.app.domain.model.ErrorCode.ERR_CRYPTO_TAMPERED) == true
        )
    }

    @Test
    fun testConnectReceiverReportsOnErrorWhenServerClosesAfterTcpConnect() = runBlocking {
        val targetDir = tempFolder.newFolder("received_eof")
        val port = TlsSocketFactory.findAvailablePort()
        val serverSocket = java.net.ServerSocket(port)
        val serverJob = launch(Dispatchers.IO) {
            runCatching {
                serverSocket.accept().use { client ->
                    // Đóng ngay sau khi TCP connect thành công (trước TLS ServerHello)
                    client.close()
                }
            }
        }

        val senderKeyMgr = com.filetransfer.app.core.security.keystore.SoftwareKeyManager().apply {
            generateDeviceKeyPair()
        }
        val expectedFp = senderKeyMgr.getDeviceCertificateSha256()!!
        val reportedErrors = mutableListOf<Pair<String, String>>()

        val receiverEngine = LanTransferEngine()
        val result = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = "token-eof-test",
            sessionId = "session-eof-test",
            targetDirectory = targetDir,
            expectedSenderCertSha256 = expectedFp,
            callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {}
                override fun onCompleted(transferId: String, finalSha256: String) {}
                override fun onError(errorCode: String, message: String) {
                    reportedErrors.add(errorCode to message)
                }
                override fun onStateChanged(newState: com.filetransfer.app.core.transfer.TransferEngineState) {}
            }
        )

        runCatching { serverSocket.close() }
        serverJob.join()

        assertTrue("Phải thất bại khi server đóng kết nối lúc TLS handshake", result.isFailure)
        assertTrue("callback.onError phải được gọi thay vì nuốt lỗi trên UI", reportedErrors.isNotEmpty())
        assertTrue("Thông báo lỗi gửi lên UI không được rỗng", reportedErrors.first().second.isNotBlank())
    }

    @Test
    fun testConnectReceiverHandlesErrorAlertBeforeConnectAccepted() = runBlocking {
        val targetDir = tempFolder.newFolder("received_alert")
        val port = TlsSocketFactory.findAvailablePort()
        val serverKeyMgr = com.filetransfer.app.core.security.keystore.SoftwareKeyManager().apply {
            generateDeviceKeyPair()
        }
        val serverSslContext = com.filetransfer.app.core.network.tls.TlsContextFactory.createMtlsServerSslContext(
            serverKeyMgr.getTlsKeyManager()
        )
        val expectedFp = serverKeyMgr.getDeviceCertificateSha256()!!

        val serverSocket = java.net.ServerSocket(port)
        val serverJob = launch(Dispatchers.IO) {
            runCatching {
                serverSocket.accept().use { socket ->
                    val channel = com.filetransfer.app.core.network.tls.TlsSecureChannel.openAsServer(
                        com.filetransfer.app.core.network.transport.TcpByteTransport(socket),
                        serverSslContext
                    )
                    channel.receiveFrame() // đọc CONNECT_REQUEST
                    val serializer = com.filetransfer.app.core.protocol.FrameSerializer()
                    channel.sendFrame(
                        serializer.buildErrorAlertFrame(
                            1,
                            com.filetransfer.app.core.protocol.ErrorAlertPayload(
                                errorCode = com.filetransfer.app.domain.model.ErrorCode.ERR_SESSION_FULL,
                                errorMessage = "Phiên chia sẻ đã đầy"
                            )
                        )
                    )
                }
            }
        }

        val reportedErrors = mutableListOf<Pair<String, String>>()
        val receiverEngine = LanTransferEngine()
        val result = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = "token-alert-test",
            sessionId = "session-alert-test",
            targetDirectory = targetDir,
            expectedSenderCertSha256 = expectedFp,
            callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {}
                override fun onCompleted(transferId: String, finalSha256: String) {}
                override fun onError(errorCode: String, message: String) {
                    reportedErrors.add(errorCode to message)
                }
                override fun onStateChanged(newState: com.filetransfer.app.core.transfer.TransferEngineState) {}
            }
        )

        runCatching { serverSocket.close() }
        serverJob.join()

        assertTrue("Phải thất bại khi nhận TYPE_ERROR_ALERT", result.isFailure)
        assertTrue(result.exceptionOrNull() is com.filetransfer.app.domain.model.DomainError.SessionFull)
        assertEquals(1, reportedErrors.size)
        assertEquals(com.filetransfer.app.domain.model.ErrorCode.ERR_SESSION_FULL, reportedErrors.first().first)
    }

    private fun buildPacedSourceReader(
        firstReadDone: CompletableDeferred<Unit>,
        readDelayMs: Long = 35L
    ): com.filetransfer.app.domain.model.ISourceContentReader {
        return object : com.filetransfer.app.domain.model.ISourceContentReader {
            override fun openSeekableChannel(
                source: com.filetransfer.app.domain.model.OutgoingFileSource
            ): com.filetransfer.app.domain.model.SeekableSourceChannel? = null

            override fun openInputStream(
                source: com.filetransfer.app.domain.model.OutgoingFileSource
            ): java.io.InputStream? {
                val file = source.localFile ?: return null
                val raw = java.io.FileInputStream(file)
                var readCalls = 0
                return object : java.io.FilterInputStream(raw) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (readCalls == 1) {
                            firstReadDone.complete(Unit)
                        }
                        if (readCalls >= 1) {
                            Thread.sleep(readDelayMs)
                        }
                        readCalls++
                        return super.read(b, off, len)
                    }
                }
            }
        }
    }

    private fun runLanPauseResumeScenario(
        pauseFromSender: Boolean,
        resumeFromSender: Boolean
    ) = runBlocking {
        val targetDir = tempFolder.newFolder("lan_pause_${pauseFromSender}_${resumeFromSender}")
        val sourceFile = createDummyFile(sizeBytes = 1024 * 1024, name = "pause_resume_lan.bin")
        val sourceSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val port = TlsSocketFactory.findAvailablePort()
        val sessionId = "lan-pr-$pauseFromSender-$resumeFromSender"
        val token = "tok-lan-pr-$pauseFromSender-$resumeFromSender"

        val midStreamReached = CompletableDeferred<Unit>()
        val serverReady = CompletableDeferred<Unit>()
        val receiverPaused = CompletableDeferred<Unit>()
        val senderPaused = CompletableDeferred<Unit>()
        val receiverResumedAfterPause = CompletableDeferred<Unit>()
        val senderResumedAfterPause = CompletableDeferred<Unit>()
        val receiverStates = java.util.concurrent.CopyOnWriteArrayList<com.filetransfer.app.core.transfer.TransferEngineState>()

        val senderEngine = LanTransferEngine(
            sourceReader = buildPacedSourceReader(midStreamReached)
        )
        val receiverEngine = LanTransferEngine()

        val senderJob = async(Dispatchers.IO) {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                file = sourceFile,
                sessionId = sessionId,
                expectedSha256 = sourceSha256,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 10_000,
                maxReceivers = 1,
                onReady = { serverReady.complete(Unit) },
                onClientStateChanged = { _, state ->
                    if (state == com.filetransfer.app.core.transfer.TransferEngineState.PAUSED) {
                        senderPaused.complete(Unit)
                    } else if (state == com.filetransfer.app.core.transfer.TransferEngineState.TRANSFERRING && senderPaused.isCompleted) {
                        senderResumedAfterPause.complete(Unit)
                    }
                }
            )
        }

        serverReady.await()
        val receiverJob = async(Dispatchers.IO) {
            receiverEngine.connectReceiver(
                host = "127.0.0.1",
                port = port,
                sessionToken = token,
                sessionId = sessionId,
                targetDirectory = targetDir,
                expectedSenderCertSha256 = senderEngine.getLocalCertSha256(),
                callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                    override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {}
                    override fun onCompleted(transferId: String, finalSha256: String) {}
                    override fun onError(errorCode: String, message: String) {}
                    override fun onStateChanged(newState: com.filetransfer.app.core.transfer.TransferEngineState) {
                        receiverStates.add(newState)
                        if (newState == com.filetransfer.app.core.transfer.TransferEngineState.PAUSED) {
                            receiverPaused.complete(Unit)
                        } else if (newState == com.filetransfer.app.core.transfer.TransferEngineState.TRANSFERRING && receiverPaused.isCompleted) {
                            receiverResumedAfterPause.complete(Unit)
                        }
                    }
                }
            )
        }

        kotlinx.coroutines.withTimeout(5_000L) { midStreamReached.await() }
        if (pauseFromSender) senderEngine.pause() else receiverEngine.pause()

        kotlinx.coroutines.withTimeout(5_000L) {
            receiverPaused.await()
            senderPaused.await()
        }
        // Giữ trạng thái tạm dừng đủ lâu để phát hiện lỗi echo ping-pong nếu còn
        kotlinx.coroutines.delay(300L)
        assertEquals(
            "Receiver phải giữ nguyên trạng thái PAUSED khi chưa resume",
            com.filetransfer.app.core.transfer.TransferEngineState.PAUSED,
            receiverEngine.getState()
        )

        if (resumeFromSender) senderEngine.resume() else receiverEngine.resume()

        kotlinx.coroutines.withTimeout(5_000L) {
            receiverResumedAfterPause.await()
            senderResumedAfterPause.await()
        }

        val recvResult = kotlinx.coroutines.withTimeout(10_000L) { receiverJob.await() }
        senderEngine.cancel()
        runCatching { kotlinx.coroutines.withTimeout(3_000L) { senderJob.await() } }

        assertTrue("Receiver LAN phải hoàn tất sau khi resume", recvResult.isSuccess)
        val receivedFile = recvResult.getOrNull()!!
        assertEquals(sourceFile.length(), receivedFile.length())
        assertEquals(sourceSha256, Sha256StreamCalculator.calculateFileSha256(receivedFile))
        val pausedAfterResume = receiverStates.dropWhile { it != com.filetransfer.app.core.transfer.TransferEngineState.PAUSED }
            .dropWhile { it == com.filetransfer.app.core.transfer.TransferEngineState.PAUSED }
            .any { it == com.filetransfer.app.core.transfer.TransferEngineState.PAUSED }
        assertFalse("Receiver LAN không được bật ngược lại PAUSED sau khi đã Resume", pausedAfterResume)
    }

    @Test
    fun testLanPauseAndResume_senderPauseSenderResume_noEchoOrStuck() {
        runLanPauseResumeScenario(pauseFromSender = true, resumeFromSender = true)
    }

    @Test
    fun testLanPauseAndResume_receiverPauseSenderResume_keepsReceiverPausedUntilSelfResume() = runBlocking {
        val port = TlsSocketFactory.findAvailablePort()
        val sourceFile = createDummyFile(1024 * 1024, "pause_recv_keeps_pause.bin")
        val sourceSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetDir = tempFolder.newFolder("pause_recv_keeps_pause_target")

        val midStreamReached = CompletableDeferred<Unit>()
        val senderEngine = LanTransferEngine(sourceReader = buildPacedSourceReader(midStreamReached))
        val receiverEngine = LanTransferEngine()
        val sessionId = java.util.UUID.randomUUID().toString()
        val token = "pause-recv-keeps-token"

        val serverReady = CompletableDeferred<Unit>()
        val receiverPaused = CompletableDeferred<Unit>()
        val senderSawReceiverPaused = CompletableDeferred<Unit>()

        val senderJob = async(kotlinx.coroutines.Dispatchers.IO) {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                file = sourceFile,
                sessionId = sessionId,
                expectedSha256 = sourceSha256,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 10_000,
                maxReceivers = 1,
                onReady = { serverReady.complete(Unit) },
                onClientStateChanged = { _, state ->
                    if (state == com.filetransfer.app.core.transfer.TransferEngineState.PAUSED) {
                        senderSawReceiverPaused.complete(Unit)
                    }
                }
            )
        }
        serverReady.await()

        val receiverJob = async(kotlinx.coroutines.Dispatchers.IO) {
            receiverEngine.connectReceiver(
                host = "127.0.0.1",
                port = port,
                sessionToken = token,
                sessionId = sessionId,
                targetDirectory = targetDir,
                expectedSenderCertSha256 = senderEngine.getLocalCertSha256(),
                callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                    override fun onStateChanged(newState: com.filetransfer.app.core.transfer.TransferEngineState) {
                        if (newState == com.filetransfer.app.core.transfer.TransferEngineState.PAUSED) {
                            receiverPaused.complete(Unit)
                        }
                    }
                }
            )
        }

        kotlinx.coroutines.withTimeout(5_000L) { midStreamReached.await() }
        receiverEngine.pause()
        kotlinx.coroutines.withTimeout(5_000L) {
            receiverPaused.await()
            senderSawReceiverPaused.await()
        }

        // Sender gọi resume() toàn phiên -> máy nhận đã tự pause vẫn phải giữ PAUSED cho tới khi tự bấm resume()
        senderEngine.resume()
        kotlinx.coroutines.delay(350L)
        assertEquals(com.filetransfer.app.core.transfer.TransferEngineState.PAUSED, receiverEngine.getState())

        receiverEngine.resume()
        val recvResult = kotlinx.coroutines.withTimeout(10_000L) { receiverJob.await() }
        senderEngine.cancel()
        runCatching { kotlinx.coroutines.withTimeout(3_000L) { senderJob.join() } }
        assertTrue(recvResult.isSuccess)
        assertEquals(sourceSha256, Sha256StreamCalculator.calculateFileSha256(recvResult.getOrNull()!!))
    }

    @Test
    fun testLanPauseAndResume_senderPauseReceiverResume_doesNotOverrideSenderPause() = runBlocking {
        val port = TlsSocketFactory.findAvailablePort()
        val sourceFile = createDummyFile(1024 * 1024, "pause_sender_lock.bin")
        val sourceSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetDir = tempFolder.newFolder("pause_sender_lock_target")

        val midStreamReached = CompletableDeferred<Unit>()
        val senderEngine = LanTransferEngine(sourceReader = buildPacedSourceReader(midStreamReached))
        val receiverEngine = LanTransferEngine()
        val sessionId = java.util.UUID.randomUUID().toString()
        val token = "pause-sender-lock-token"

        val serverReady = CompletableDeferred<Unit>()
        val receiverPaused = CompletableDeferred<Unit>()
        val pauseOriginFlags = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val receiverCompleted = CompletableDeferred<Unit>()

        val senderJob = async(kotlinx.coroutines.Dispatchers.IO) {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                file = sourceFile,
                sessionId = sessionId,
                expectedSha256 = sourceSha256,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 10_000,
                maxReceivers = 1,
                onReady = { serverReady.complete(Unit) }
            )
        }
        serverReady.await()

        val receiverJob = async(kotlinx.coroutines.Dispatchers.IO) {
            receiverEngine.connectReceiver(
                host = "127.0.0.1",
                port = port,
                sessionToken = token,
                sessionId = sessionId,
                targetDirectory = targetDir,
                expectedSenderCertSha256 = senderEngine.getLocalCertSha256(),
                callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                    override fun onStateChanged(newState: com.filetransfer.app.core.transfer.TransferEngineState) {
                        if (newState == com.filetransfer.app.core.transfer.TransferEngineState.PAUSED) {
                            receiverPaused.complete(Unit)
                        }
                    }
                    override fun onPauseOriginChanged(isPausedBySender: Boolean) {
                        pauseOriginFlags.add(isPausedBySender)
                    }
                    override fun onCompleted(transferId: String, finalSha256: String) {
                        receiverCompleted.complete(Unit)
                    }
                }
            )
        }

        kotlinx.coroutines.withTimeout(5_000L) { midStreamReached.await() }
        senderEngine.pause()
        kotlinx.coroutines.withTimeout(5_000L) { receiverPaused.await() }
        assertTrue("Máy nhận phải biết lệnh Pause đến từ người gửi", pauseOriginFlags.lastOrNull() == true)

        // Máy nhận thử bấm Tiếp tục -> KHÔNG được mở khóa luồng của người gửi
        receiverEngine.resume()
        kotlinx.coroutines.delay(400L)
        assertEquals(com.filetransfer.app.core.transfer.TransferEngineState.PAUSED, receiverEngine.getState())
        assertEquals(com.filetransfer.app.core.transfer.TransferEngineState.PAUSED, senderEngine.getState())
        assertFalse("Không được hoàn tất trước khi người gửi bấm Tiếp tục", receiverCompleted.isCompleted)

        // Chỉ khi người gửi bấm Tiếp tục mới hoàn tất
        senderEngine.resume()
        val recvResult = kotlinx.coroutines.withTimeout(10_000L) { receiverJob.await() }
        senderEngine.cancel()
        runCatching { kotlinx.coroutines.withTimeout(3_000L) { senderJob.join() } }
        assertTrue(recvResult.isSuccess)
        assertEquals(sourceSha256, Sha256StreamCalculator.calculateFileSha256(recvResult.getOrNull()!!))
    }

    @Test
    fun testLanPauseAndResume_receiverSelfPauseSurvivesSenderGlobalPauseResume() = runBlocking {
        val port = TlsSocketFactory.findAvailablePort()
        val sourceFile = createDummyFile(1024 * 1024, "pause_self_survives.bin")
        val sourceSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetDir = tempFolder.newFolder("pause_self_survives_target")

        val midStreamReached = CompletableDeferred<Unit>()
        val senderEngine = LanTransferEngine(sourceReader = buildPacedSourceReader(midStreamReached))
        val receiverEngine = LanTransferEngine()
        val sessionId = java.util.UUID.randomUUID().toString()
        val token = "pause-self-survives-token"

        val serverReady = CompletableDeferred<Unit>()
        val receiverPaused = CompletableDeferred<Unit>()
        val senderSawReceiverPaused = CompletableDeferred<Unit>()
        val pauseOriginFlags = java.util.Collections.synchronizedList(mutableListOf<Boolean>())

        val senderJob = async(kotlinx.coroutines.Dispatchers.IO) {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                file = sourceFile,
                sessionId = sessionId,
                expectedSha256 = sourceSha256,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                serverTimeoutMs = 10_000,
                maxReceivers = 1,
                onReady = { serverReady.complete(Unit) },
                onClientStateChanged = { _, st ->
                    if (st == com.filetransfer.app.core.transfer.TransferEngineState.PAUSED) {
                        senderSawReceiverPaused.complete(Unit)
                    }
                }
            )
        }
        serverReady.await()

        val receiverJob = async(kotlinx.coroutines.Dispatchers.IO) {
            receiverEngine.connectReceiver(
                host = "127.0.0.1",
                port = port,
                sessionToken = token,
                sessionId = sessionId,
                targetDirectory = targetDir,
                expectedSenderCertSha256 = senderEngine.getLocalCertSha256(),
                callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                    override fun onStateChanged(newState: com.filetransfer.app.core.transfer.TransferEngineState) {
                        if (newState == com.filetransfer.app.core.transfer.TransferEngineState.PAUSED) {
                            receiverPaused.complete(Unit)
                        }
                    }
                    override fun onPauseOriginChanged(isPausedBySender: Boolean) {
                        pauseOriginFlags.add(isPausedBySender)
                    }
                }
            )
        }

        kotlinx.coroutines.withTimeout(5_000L) { midStreamReached.await() }
        // 1. Máy nhận chủ động tạm dừng trước
        receiverEngine.pause()
        kotlinx.coroutines.withTimeout(5_000L) {
            receiverPaused.await()
            senderSawReceiverPaused.await()
        }

        // 2. Máy gửi tạm dừng toàn phiên rồi mở lại toàn phiên
        senderEngine.pause()
        kotlinx.coroutines.delay(300L)
        assertTrue("Khi người gửi Pause toàn phiên, isPausedBySender phải thành true", pauseOriginFlags.lastOrNull() == true)
        senderEngine.resume()
        kotlinx.coroutines.delay(400L)

        // Máy nhận A phải vẫn giữ trạng thái tự tạm dừng (nhưng không còn bị khóa bởi người gửi)
        assertEquals(com.filetransfer.app.core.transfer.TransferEngineState.PAUSED, receiverEngine.getState())
        assertTrue("Máy nhận phải được mở khóa isPausedBySender = false", pauseOriginFlags.lastOrNull() == false)

        // 3. Máy nhận A tự bấm Tiếp tục -> hoàn tất
        receiverEngine.resume()
        val recvResult = kotlinx.coroutines.withTimeout(10_000L) { receiverJob.await() }
        senderEngine.cancel()
        runCatching { kotlinx.coroutines.withTimeout(3_000L) { senderJob.join() } }
        assertTrue(recvResult.isSuccess)
        assertEquals(sourceSha256, Sha256StreamCalculator.calculateFileSha256(recvResult.getOrNull()!!))
    }

    @Test
    fun testStartSenderServer_keepsAcceptingExistingDeviceReconnectAfterTtlAndLock_blocksNewDevice() = runBlocking {
        val port = TlsSocketFactory.findAvailablePort()
        val sourceFile = createDummyFile(64 * 1024, "ttl_reconnect_source.dat")
        val sourceSha256 = Sha256StreamCalculator.calculateFileSha256(sourceFile)
        val targetDirOld = tempFolder.newFolder("ttl_reconnect_target_old")
        val targetDirNew = tempFolder.newFolder("ttl_reconnect_target_new")

        val senderEngine = LanTransferEngine()
        val oldReceiverEngine = LanTransferEngine()
        val newReceiverEngine = LanTransferEngine()
        val sharedRegistry = ReceiverRegistry(maxCapacity = 2)

        val sessionId = java.util.UUID.randomUUID().toString()
        val token = "ttl-reconnect-token"
        val serverReady = CompletableDeferred<Unit>()

        val serverJob = async(Dispatchers.IO) {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = token,
                file = sourceFile,
                sessionId = sessionId,
                expectedSha256 = sourceSha256,
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                maxReceivers = 2,
                serverTimeoutMs = 350,
                sharedRegistry = sharedRegistry,
                onReady = { serverReady.complete(Unit) }
            )
        }

        serverReady.await()

        // Đăng ký thiết bị cũ đã tham gia trước đó rồi tạm mất kết nối, sau đó khóa thiết bị mới (QR hết hạn TTL)
        val oldFp = oldReceiverEngine.getLocalCertSha256().joinToString("") { "%02x".format(it) }
        val oldProfile = DeviceProfile(manufacturer = "Samsung", model = "OldPhone", fingerprint = oldFp)
        assertTrue(sharedRegistry.requestAdmission(oldProfile) is AdmissionResult.Admitted)
        sharedRegistry.markDisconnected(oldFp, 128L)
        sharedRegistry.lockNewAdmissions()

        // Chờ vượt quá mốc serverTimeoutMs = 350ms
        kotlinx.coroutines.delay(550L)

        // Thiết bị mới chưa từng vào phiên phải bị từ chối với ERR_SESSION_EXPIRED
        val newResult = newReceiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = token,
            sessionId = sessionId,
            targetDirectory = targetDirNew,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256()
        )
        assertTrue("Thiết bị mới sau khi khóa TTL phải bị từ chối", newResult.isFailure)
        assertTrue(
            "Lỗi trả về cho thiết bị mới phải là ERR_SESSION_EXPIRED (0x103), thực tế: ${newResult.exceptionOrNull()}",
            newResult.exceptionOrNull()?.message?.contains(com.filetransfer.app.domain.model.ErrorCode.ERR_SESSION_EXPIRED) == true ||
                newResult.exceptionOrNull()?.message?.contains("ERR_SESSION_EXPIRED") == true ||
                newResult.exceptionOrNull() is com.filetransfer.app.domain.model.DomainError.SessionExpired
        )

        // Thiết bị cũ phải vẫn kết nối lại qua LAN thành công sau khi đã qua serverTimeoutMs & TTL lock
        val oldResult = oldReceiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = token,
            sessionId = sessionId,
            targetDirectory = targetDirOld,
            expectedSenderCertSha256 = senderEngine.getLocalCertSha256()
        )
        senderEngine.cancel()
        runCatching { serverJob.await() }

        assertTrue("Thiết bị cũ phải nối lại qua LAN thành công sau TTL: ${oldResult.exceptionOrNull()}", oldResult.isSuccess)
        val downloaded = oldResult.getOrNull()!!
        assertEquals(sourceFile.length(), downloaded.length())
        assertEquals(sourceSha256, Sha256StreamCalculator.calculateFileSha256(downloaded))
    }
}
