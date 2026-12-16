package com.filetransfer.app.core.transfer

import com.filetransfer.app.core.network.tls.TlsSocketFactory
import com.filetransfer.app.core.platform.device.DeviceIdentityManager
import com.filetransfer.app.core.platform.storage.StatFsStorageAuditor
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.data.local.db.dao.InMemoryAuditLogDao
import com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao
import com.filetransfer.app.data.repository.AuditRepositoryImpl
import com.filetransfer.app.data.repository.TransferRepositoryImpl
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.OutgoingFileSource
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.security.SessionSecretDeriver
import com.filetransfer.app.domain.usecase.transfer.CheckReceiverStorageUseCase
import com.filetransfer.app.domain.usecase.transfer.CreateSenderSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.RequestConnectionUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream

class SequentialBatchStreamerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDeterministicFile(dir: File, name: String, sizeBytes: Int, seed: Int): File {
        val file = File(dir, name)
        FileOutputStream(file).use { fos ->
            val buf = ByteArray(8192)
            var remaining = sizeBytes
            var idx = seed
            while (remaining > 0) {
                for (i in buf.indices) {
                    buf[i] = ((idx + i) and 0xFF).toByte()
                }
                val chunk = minOf(buf.size, remaining)
                fos.write(buf, 0, chunk)
                remaining -= chunk
                idx += chunk
            }
        }
        return file
    }

    @Test
    fun testLanBatchStream_nonChunkAlignedFilesAndDuplicateNames_preservesExactSha256(): Unit = runBlocking {
        val albumA = tempFolder.newFolder("albumA")
        val albumB = tempFolder.newFolder("albumB")
        val f1 = createDeterministicFile(albumA, "photo.jpg", 100 * 1024 + 37, 1)
        val f2 = createDeterministicFile(albumB, "photo.jpg", 300 * 1024 + 19, 77)
        val f3 = createDeterministicFile(albumA, "big_clip.mp4", 600 * 1024 + 123, 155)

        val sha1 = Sha256StreamCalculator.calculateFileSha256(f1)
        val sha2 = Sha256StreamCalculator.calculateFileSha256(f2)
        val sha3 = Sha256StreamCalculator.calculateFileSha256(f3)

        val senderRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val identity = DeviceIdentityManager().apply {
            setOverrideProfile(DeviceProfile("Xiaomi", "Sender-Test", "fp_sender"))
        }
        val sharedKeyManager = com.filetransfer.app.core.security.keystore.SoftwareKeyManager()
        val createUseCase = CreateSenderSessionUseCase(senderRepo, identity, auditRepo, keyManager = sharedKeyManager)
        val port = TlsSocketFactory.findAvailablePort()

        val createResult = createUseCase.executeSources(
            sources = listOf(
                OutgoingFileSource.fromFile(f1),
                OutgoingFileSource.fromFile(f2),
                OutgoingFileSource.fromFile(f3)
            ),
            senderIp = "127.0.0.1",
            senderPort = port,
            approvalMode = ApprovalMode.AUTO_ACCEPT,
            channel = TransferChannel.DIRECT_LAN
        )
        assertTrue(createResult.isSuccess)
        val sessionData = createResult.getOrThrow()
        val resolvedSources = sessionData.resolvedSources
        assertEquals(3, resolvedSources.size)
        assertEquals("photo.jpg", resolvedSources[0].fileName)
        assertEquals("photo (1).jpg", resolvedSources[1].fileName)
        assertEquals("big_clip.mp4", resolvedSources[2].fileName)

        val senderEngine = LanTransferEngine(keyManager = sharedKeyManager)
        val receiverEngine = LanTransferEngine()
        val targetDir = tempFolder.newFolder("recv_completed")
        val tempDir = tempFolder.newFolder("recv_temp")

        val sJob = async(Dispatchers.IO) {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = sessionData.session.sessionToken,
                sources = resolvedSources,
                sessionId = sessionData.session.sessionId,
                approvalMode = ApprovalMode.AUTO_ACCEPT
            )
        }
        delay(120)

        val itemProgressEvents = mutableListOf<Triple<Int, Int, String>>()
        val rResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = sessionData.qrPayload.sessionToken,
            sessionId = sessionData.qrPayload.sessionId,
            targetDirectory = targetDir,
            expectedSenderCertSha256 = sessionData.qrPayload.senderCertFingerprintBytes(),
            expectedTotalBytes = sessionData.qrPayload.totalBytes,
            deviceFingerprint = "fp_recv",
            tempDirectory = tempDir,
            callback = object : TransferProgressCallback {
                override fun onItemProgress(itemIndex: Int, totalItems: Int, itemName: String) {
                    itemProgressEvents.add(Triple(itemIndex, totalItems, itemName))
                }
            }
        )

        senderEngine.cancel()
        sJob.await()

        assertEquals(
            listOf(
                Triple(1, 3, "photo.jpg"),
                Triple(2, 3, "photo (1).jpg"),
                Triple(3, 3, "big_clip.mp4")
            ),
            itemProgressEvents
        )

        assertTrue("Truyền batch tuần tự phải thành công: ${rResult.exceptionOrNull()?.message}", rResult.isSuccess)
        val batchDir = rResult.getOrThrow()
        assertTrue(batchDir.isDirectory)
        assertFalse("Không được sinh file .zip trung gian", File(targetDir, "${batchDir.name}.zip").exists())

        val out1 = File(batchDir, "photo.jpg")
        val out2 = File(batchDir, "photo (1).jpg")
        val out3 = File(batchDir, "big_clip.mp4")
        assertTrue(out1.exists())
        assertTrue(out2.exists())
        assertTrue(out3.exists())
        assertEquals(sha1, Sha256StreamCalculator.calculateFileSha256(out1))
        assertEquals(sha2, Sha256StreamCalculator.calculateFileSha256(out2))
        assertEquals(sha3, Sha256StreamCalculator.calculateFileSha256(out3))
        assertTrue("Thư mục temp phải trống sau khi hoàn tất", tempDir.listFiles()?.isEmpty() == true)
    }

    @Test
    fun testLanBatchStream_resumeMidSecondFile_preservesIntegrityAndDbOffset(): Unit = runBlocking {
        val srcDir = tempFolder.newFolder("src_resume")
        val f1 = createDeterministicFile(srcDir, "img1.jpg", 300 * 1024 + 17, 3)
        val f2 = createDeterministicFile(srcDir, "video_4k.mp4", 600 * 1024 + 99, 41)
        val f3 = createDeterministicFile(srcDir, "img2.png", 120 * 1024 + 5, 89)

        val sha1 = Sha256StreamCalculator.calculateFileSha256(f1)
        val sha2 = Sha256StreamCalculator.calculateFileSha256(f2)
        val sha3 = Sha256StreamCalculator.calculateFileSha256(f3)

        val sources = listOf(
            OutgoingFileSource.fromFile(f1).copy(sha256 = sha1),
            OutgoingFileSource.fromFile(f2).copy(sha256 = sha2),
            OutgoingFileSource.fromFile(f3).copy(sha256 = sha3)
        )
        val totalBytes = sources.sumOf { it.sizeBytes }

        val senderEngine = LanTransferEngine()
        val port = TlsSocketFactory.findAvailablePort()
        val kOob = SessionSecretDeriver.generateOobSecret()
        val (qrPayload, derived) = SessionQrPayload.createV2(
            oobSecretBytes = kOob,
            senderCertSha256 = senderEngine.getLocalCertSha256(),
            senderIp = "127.0.0.1",
            senderPort = port,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.BATCH_FILES,
            totalBytes = totalBytes,
            itemCount = 3,
            senderDeviceModel = "Sender-Resume"
        )

        val targetDir = tempFolder.newFolder("recv_resume_completed")
        val tempDir = tempFolder.newFolder("recv_resume_temp")

        // Giả lập trạng thái sau khi ngắt mạng ở giữa tệp 2:
        // - Tệp 1 đã hoàn tất và nằm trong completed/batch_<sid8>/img1.jpg
        // - Tệp 2 đã tải dở 200 KB trong temp/<sid8>_1_video_4k.mp4.part
        val batchDir = File(targetDir, "batch_${qrPayload.sessionId.take(8)}").apply { mkdirs() }
        f1.copyTo(File(batchDir, "img1.jpg"), overwrite = true)
        val partialLen = 200 * 1024
        val part2 = SequentialBatchStreamer.buildBatchPartFile(tempDir, qrPayload.sessionId, 1, "video_4k.mp4")
        part2.writeBytes(f2.readBytes().copyOfRange(0, partialLen))

        val preConfirmedOffset = f1.length() + partialLen
        val receiverRepo = TransferRepositoryImpl(InMemoryTransferSessionDao())
        receiverRepo.createSession(
            TransferSession(
                sessionId = qrPayload.sessionId,
                direction = TransferDirection.RECEIVER,
                channel = TransferChannel.DIRECT_LAN,
                transferType = TransferType.BATCH_FILES,
                totalBytes = totalBytes,
                confirmedOffset = preConfirmedOffset,
                status = SessionStatus.FAILED
            )
        )

        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val auditor = StatFsStorageAuditor(null).apply {
            simulateStorage(1024L * 1024L * 1024L, 2L * 1024L * 1024L * 1024L)
        }
        val requestUseCase = RequestConnectionUseCase(
            transferRepository = receiverRepo,
            checkReceiverStorageUseCase = CheckReceiverStorageUseCase(auditor, auditRepo)
        )

        val sJob = async(Dispatchers.IO) {
            senderEngine.startSenderServer(
                port = port,
                sessionToken = derived.sessionToken,
                sources = sources,
                sessionId = qrPayload.sessionId,
                approvalMode = ApprovalMode.AUTO_ACCEPT
            )
        }
        delay(120)

        var lastProgress = 0L
        val rResult = requestUseCase.execute(
            payload = qrPayload,
            myProfile = DeviceProfile("Google", "Pixel", "fp_recv_resume"),
            targetDirectory = targetDir,
            lanEngine = LanTransferEngine(),
            tempDirectory = tempDir,
            callback = object : TransferProgressCallback {
                override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {
                    lastProgress = bytesTransferred
                }
                override fun onCompleted(transferId: String, finalSha256: String) {}
                override fun onError(errorCode: String, message: String) {}
                override fun onStateChanged(newState: TransferEngineState) {}
            }
        )

        senderEngine.cancel()
        sJob.await()

        assertTrue("Resume giữa tệp thứ 2 phải thành công: ${rResult.exceptionOrNull()?.message}", rResult.isSuccess)
        assertTrue(lastProgress >= preConfirmedOffset)
        assertEquals(sha1, Sha256StreamCalculator.calculateFileSha256(File(batchDir, "img1.jpg")))
        assertEquals(sha2, Sha256StreamCalculator.calculateFileSha256(File(batchDir, "video_4k.mp4")))
        assertEquals(sha3, Sha256StreamCalculator.calculateFileSha256(File(batchDir, "img2.png")))
        val dbSession = receiverRepo.getSessionById(qrPayload.sessionId)
        assertEquals(SessionStatus.COMPLETED, dbSession?.status)
    }

    @Test
    fun testLanBatchStream_checksumMismatch_wipesPartAndFailsClosed(): Unit = runBlocking {
        val srcDir = tempFolder.newFolder("src_bad_sha")
        val f1 = createDeterministicFile(srcDir, "good.bin", 64 * 1024, 5)
        val f2 = createDeterministicFile(srcDir, "tampered.bin", 64 * 1024, 9)

        val sources = listOf(
            OutgoingFileSource.fromFile(f1).copy(sha256 = Sha256StreamCalculator.calculateFileSha256(f1)),
            OutgoingFileSource.fromFile(f2).copy(sha256 = "0".repeat(64))
        )
        val totalBytes = sources.sumOf { it.sizeBytes }

        val senderEngine = LanTransferEngine()
        val receiverEngine = LanTransferEngine()
        val port = TlsSocketFactory.findAvailablePort()
        val kOob = SessionSecretDeriver.generateOobSecret()
        val (qrPayload, derived) = SessionQrPayload.createV2(
            oobSecretBytes = kOob,
            senderCertSha256 = senderEngine.getLocalCertSha256(),
            senderIp = "127.0.0.1",
            senderPort = port,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.BATCH_FILES,
            totalBytes = totalBytes,
            itemCount = 2
        )

        val targetDir = tempFolder.newFolder("bad_sha_completed")
        val tempDir = tempFolder.newFolder("bad_sha_temp")

        val sJob = async(Dispatchers.IO) {
            runCatching {
                senderEngine.startSenderServer(
                    port = port,
                    sessionToken = derived.sessionToken,
                    sources = sources,
                    sessionId = qrPayload.sessionId,
                    approvalMode = ApprovalMode.AUTO_ACCEPT
                )
            }
        }
        delay(120)

        val rResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = qrPayload.sessionToken,
            sessionId = qrPayload.sessionId,
            targetDirectory = targetDir,
            expectedSenderCertSha256 = qrPayload.senderCertFingerprintBytes(),
            expectedTotalBytes = totalBytes,
            tempDirectory = tempDir
        )

        senderEngine.cancel()
        sJob.await()

        assertTrue("Sai SHA-256 phải thất bại fail-closed", rResult.isFailure)
        val part2 = SequentialBatchStreamer.buildBatchPartFile(tempDir, qrPayload.sessionId, 1, "tampered.bin")
        assertFalse("Tệp .part sai SHA-256 phải bị wipe sạch", part2.exists())
        val finalTampered = File(targetDir, "batch_${qrPayload.sessionId.take(8)}/tampered.bin")
        assertFalse("Không được đưa tệp sai SHA-256 vào thư mục đích", finalTampered.exists())
        assertNotNull(rResult.exceptionOrNull())
    }

    @Test
    fun testLanBatchStream_disconnectMidSecondFile_flushesFinalCheckpointWithoutWiping(): Unit = runBlocking {
        val srcDir = tempFolder.newFolder("src_flush_final")
        val f1 = createDeterministicFile(srcDir, "img1.jpg", 180 * 1024, 11)
        val f2 = createDeterministicFile(srcDir, "video_big.mp4", 1200 * 1024, 29)
        val sha1 = Sha256StreamCalculator.calculateFileSha256(f1)
        val sha2 = Sha256StreamCalculator.calculateFileSha256(f2)
        val sources = listOf(
            OutgoingFileSource.fromFile(f1).copy(sha256 = sha1),
            OutgoingFileSource.fromFile(f2).copy(sha256 = sha2)
        )
        val totalBytes = sources.sumOf { it.sizeBytes }

        val senderEngine = LanTransferEngine()
        val port = TlsSocketFactory.findAvailablePort()
        val kOob = SessionSecretDeriver.generateOobSecret()
        val (qrPayload, derived) = SessionQrPayload.createV2(
            oobSecretBytes = kOob,
            senderCertSha256 = senderEngine.getLocalCertSha256(),
            senderIp = "127.0.0.1",
            senderPort = port,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.BATCH_FILES,
            totalBytes = totalBytes,
            itemCount = 2
        )

        lateinit var gatingSenderEngine: LanTransferEngine
        val interruptReader = object : com.filetransfer.app.domain.model.ISourceContentReader {
            override fun openInputStream(source: OutgoingFileSource): java.io.InputStream? {
                val base = com.filetransfer.app.domain.model.LocalFileSourceContentReader.openInputStream(source) ?: return null
                if (source.fileName != "video_big.mp4") return base
                return object : java.io.FilterInputStream(base) {
                    private var totalRead = 0L
                    private var triggered = false
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (!triggered && totalRead >= 512 * 1024L) {
                            triggered = true
                            // Chờ ngắn để các chunk đầu tiên ghi xong xuống đĩa máy nhận, rồi ngắt phía gửi
                            Thread.sleep(250)
                            gatingSenderEngine.cancel()
                            Thread.sleep(500)
                        }
                        val n = super.read(b, off, len)
                        if (n > 0) totalRead += n
                        return n
                    }
                }
            }
            override fun openSeekableChannel(source: OutgoingFileSource): com.filetransfer.app.domain.model.SeekableSourceChannel? {
                return if (source.fileName == "video_big.mp4") null
                else com.filetransfer.app.domain.model.LocalFileSourceContentReader.openSeekableChannel(source)
            }
        }
        gatingSenderEngine = LanTransferEngine(sourceReader = interruptReader)
        val gatingQr = SessionQrPayload.createV2(
            oobSecretBytes = kOob,
            senderCertSha256 = gatingSenderEngine.getLocalCertSha256(),
            senderIp = "127.0.0.1",
            senderPort = port,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.BATCH_FILES,
            totalBytes = totalBytes,
            itemCount = 2
        )

        val targetDir = tempFolder.newFolder("flush_completed")
        val tempDir = tempFolder.newFolder("flush_temp")
        val receiverDao = InMemoryTransferSessionDao()
        val receiverRepo = TransferRepositoryImpl(receiverDao)
        receiverRepo.createSession(
            TransferSession(
                sessionId = gatingQr.first.sessionId,
                direction = TransferDirection.RECEIVER,
                channel = TransferChannel.DIRECT_LAN,
                transferType = TransferType.BATCH_FILES,
                totalBytes = totalBytes,
                confirmedOffset = 0L,
                status = SessionStatus.HANDSHAKING
            )
        )

        val sJob = async(Dispatchers.IO) {
            runCatching {
                gatingSenderEngine.startSenderServer(
                    port = port,
                    sessionToken = gatingQr.second.sessionToken,
                    sources = sources,
                    sessionId = gatingQr.first.sessionId,
                    approvalMode = ApprovalMode.AUTO_ACCEPT
                )
            }
        }
        delay(120)

        val cancelBridge = java.util.concurrent.atomic.AtomicBoolean(false)
        val receiverEngine = LanTransferEngine(sessionDao = receiverDao)
        val rResult = receiverEngine.connectReceiver(
            host = "127.0.0.1",
            port = port,
            sessionToken = gatingQr.first.sessionToken,
            sessionId = gatingQr.first.sessionId,
            targetDirectory = targetDir,
            expectedSenderCertSha256 = gatingQr.first.senderCertFingerprintBytes(),
            expectedTotalBytes = totalBytes,
            tempDirectory = tempDir,
            callback = object : TransferProgressCallback {
                override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {
                    if (bytesTransferred > f1.length() + 256 * 1024L && cancelBridge.compareAndSet(false, true)) {
                        gatingSenderEngine.cancel()
                    }
                }
            }
        )
        gatingSenderEngine.cancel()
        sJob.await()

        assertTrue("Phiên bị ngắt giữa chừng phải thất bại", rResult.isFailure)
        val dbSession = receiverRepo.getSessionById(gatingQr.first.sessionId)
        assertNotNull(dbSession)
        assertTrue(
            "flushFinal phải cập nhật confirmedOffset lớn hơn kích thước tệp đầu (${f1.length()}), thực tế=${dbSession!!.confirmedOffset}",
            dbSession.confirmedOffset > f1.length()
        )
        val batchDir = File(targetDir, "batch_${gatingQr.first.sessionId.take(8)}")
        assertTrue("Tệp 1 đã hoàn tất không được bị xóa", File(batchDir, "img1.jpg").exists())
        val part2 = SequentialBatchStreamer.buildBatchPartFile(tempDir, gatingQr.first.sessionId, 1, "video_big.mp4")
        assertTrue("Tệp .part 2 đang tải dở không được bị xóa", part2.exists() && part2.length() > 0L)
    }

    @Test
    fun testStreamSourcesToChannel_missingSourceThrowsSourceReadException_andSendFailureThrowsPlainIOException(): Unit = runBlocking {
        val km = com.filetransfer.app.core.security.keystore.SoftwareKeyManager().apply { generateDeviceKeyPair() }
        val serverCtx = com.filetransfer.app.core.network.tls.TlsContextFactory.createMtlsServerSslContext(
            km.getTlsKeyManager(com.filetransfer.app.core.security.keystore.IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)
        )
        val clientCtx = com.filetransfer.app.core.network.tls.TlsContextFactory.createPinnedMtlsClientSslContext(
            km.getTlsKeyManager(com.filetransfer.app.core.security.keystore.IKeyManager.DEVICE_IDENTITY_KEY_ALIAS),
            km.getDeviceCertificateSha256(com.filetransfer.app.core.security.keystore.IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)!!
        )
        val port = TlsSocketFactory.findAvailablePort()
        val ss = java.net.ServerSocket(port)
        val serverChDeferred = async(Dispatchers.IO) {
            val s = ss.accept()
            com.filetransfer.app.core.network.tls.TlsSecureChannel.openAsServer(
                com.filetransfer.app.core.network.transport.TcpByteTransport(s),
                serverCtx
            )
        }
        val clientSock = java.net.Socket("127.0.0.1", port)
        val clientCh = async(Dispatchers.IO) {
            com.filetransfer.app.core.network.tls.TlsSecureChannel.openAsClient(
                com.filetransfer.app.core.network.transport.TcpByteTransport(clientSock),
                clientCtx
            )
        }
        val serverCh = serverChDeferred.await()
        val recvCh = clientCh.await()
        runCatching { ss.close() }

        // 1. Lỗi thiếu tệp nguồn -> SourceReadException
        val missing = OutgoingFileSource(
            id = "missing_id",
            fileName = "missing.bin",
            sizeBytes = 1024L,
            mimeType = "application/octet-stream",
            sha256 = "0".repeat(64),
            localFile = File(tempFolder.root, "does_not_exist.bin")
        )
        var missingErr: Throwable? = null
        try {
            SequentialBatchStreamer.streamSourcesToChannel(
                sources = listOf(missing),
                sourceReader = com.filetransfer.app.domain.model.LocalFileSourceContentReader,
                channel = serverCh,
                streamId = 1,
                serializer = com.filetransfer.app.core.protocol.FrameSerializer(),
                bufferPool = com.filetransfer.app.core.transfer.buffer.BufferPoolManager(),
                startOffset = 0L,
                totalBytes = 1024L,
                initialChunkSeq = 0,
                isCancelled = { false },
                isPaused = { false },
                onProgress = { _, _, _ -> }
            )
        } catch (t: Throwable) {
            missingErr = t
        }
        assertTrue(
            "Thiếu tệp nguồn phải ném SourceReadException, thực tế=$missingErr",
            missingErr is SequentialBatchStreamer.SourceReadException
        )

        // 2. Kênh gửi đóng trước khi stream tệp hợp lệ -> IOException thường, KHÔNG phải SourceReadException
        val validFile = createDeterministicFile(tempFolder.newFolder("valid_src_err"), "valid.bin", 32 * 1024, 5)
        val validSrc = OutgoingFileSource.fromFile(validFile).copy(
            sha256 = Sha256StreamCalculator.calculateFileSha256(validFile)
        )
        serverCh.close()
        recvCh.close()
        var sendErr: Throwable? = null
        try {
            SequentialBatchStreamer.streamSourcesToChannel(
                sources = listOf(validSrc),
                sourceReader = com.filetransfer.app.domain.model.LocalFileSourceContentReader,
                channel = serverCh,
                streamId = 1,
                serializer = com.filetransfer.app.core.protocol.FrameSerializer(),
                bufferPool = com.filetransfer.app.core.transfer.buffer.BufferPoolManager(),
                startOffset = 0L,
                totalBytes = validFile.length(),
                initialChunkSeq = 0,
                isCancelled = { false },
                isPaused = { false },
                onProgress = { _, _, _ -> }
            )
        } catch (t: Throwable) {
            sendErr = t
        }
        assertTrue("Lỗi gửi mạng phải là IOException", sendErr is java.io.IOException)
        assertFalse(
            "Lỗi gửi mạng KHÔNG được bọc thành SourceReadException",
            sendErr is SequentialBatchStreamer.SourceReadException
        )
    }
}
