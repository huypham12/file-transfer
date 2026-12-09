package com.filetransfer.app.domain.usecase

import com.filetransfer.app.core.platform.device.DeviceIdentityManager
import com.filetransfer.app.core.security.keystore.IKeyManager
import com.filetransfer.app.core.security.keystore.SoftwareKeyManager
import com.filetransfer.app.data.local.db.dao.InMemoryAuditLogDao
import com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao
import com.filetransfer.app.data.repository.AuditRepositoryImpl
import com.filetransfer.app.data.repository.TransferRepositoryImpl
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.repository.IAuditRepository
import com.filetransfer.app.domain.repository.ITransferRepository
import com.filetransfer.app.domain.security.SessionSecretDeriver
import com.filetransfer.app.domain.usecase.audit.RecordSecurityAuditUseCase
import com.filetransfer.app.domain.usecase.device.GetDeviceIdentityUseCase
import com.filetransfer.app.domain.usecase.transfer.CancelTransferSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.CreateSenderSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.ManageApprovalModeUseCase
import com.filetransfer.app.domain.usecase.transfer.ResumeTransferUseCase
import com.filetransfer.app.domain.usecase.transfer.ScanQrTokenUseCase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream

class SessionUseCasesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var sessionDao: InMemoryTransferSessionDao
    private lateinit var auditDao: InMemoryAuditLogDao
    private lateinit var transferRepository: ITransferRepository
    private lateinit var auditRepository: IAuditRepository
    private lateinit var deviceIdentityManager: DeviceIdentityManager

    @Before
    fun setUp() {
        sessionDao = InMemoryTransferSessionDao()
        auditDao = InMemoryAuditLogDao()
        transferRepository = TransferRepositoryImpl(sessionDao)
        auditRepository = AuditRepositoryImpl(auditDao)
        deviceIdentityManager = DeviceIdentityManager()
        deviceIdentityManager.setOverrideProfile(
            DeviceProfile(
                manufacturer = "Xiaomi",
                model = "Redmi Turbo 4 Pro",
                fingerprint = "mock_fp_turbo4"
            )
        )
    }

    private fun createSampleFile(name: String, sizeBytes: Int): File {
        val file = tempFolder.newFile(name)
        FileOutputStream(file).use { fos ->
            val buf = ByteArray(1024) { 0x41 }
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
    fun testGetDeviceIdentityUseCase() {
        val useCase = GetDeviceIdentityUseCase(deviceIdentityManager)
        val profile = useCase()

        assertEquals("Xiaomi", profile.manufacturer)
        assertEquals("Redmi Turbo 4 Pro", profile.model)
        assertEquals("mock_fp_turbo4", profile.fingerprint)
    }

    @Test
    fun testCreateSenderSessionUseCase() = runBlocking {
        val file = createSampleFile("test_doc.pdf", 4096)
        val useCase = CreateSenderSessionUseCase(
            transferRepository = transferRepository,
            deviceIdentityManager = deviceIdentityManager,
            auditRepository = auditRepository
        )

        val result = useCase.execute(
            files = listOf(file),
            senderIp = "192.168.1.100",
            senderPort = 8888,
            approvalMode = ApprovalMode.AUTO_ACCEPT,
            channel = TransferChannel.DIRECT_LAN
        )

        assertTrue(result.isSuccess)
        val (session, qrPayload) = result.getOrThrow()

        // Kiểm tra TransferSession
        assertEquals(SessionStatus.PENDING, session.status)
        assertEquals(TransferDirection.SENDER, session.direction)
        assertEquals(4096L, session.totalBytes)
        assertEquals(ApprovalMode.AUTO_ACCEPT, session.approvalMode)
        assertTrue(session.manifestJson.contains("test_doc.pdf"))

        // Kiểm tra QR Payload v2 (chứa fp & k, không lưu sessionToken xuống DB)
        assertEquals(session.sessionId, qrPayload.sessionId)
        assertEquals(session.sessionToken, qrPayload.sessionToken)
        assertEquals(2, qrPayload.protocolVersion)
        assertTrue(qrPayload.oobSecret.isNotBlank())
        assertTrue(qrPayload.senderCertFingerprint.isNotBlank())
        assertEquals("192.168.1.100", qrPayload.senderIp)
        assertEquals(8888, qrPayload.senderPort)
        assertEquals("Redmi Turbo 4 Pro", qrPayload.senderDeviceModel)
        assertFalse(qrPayload.isExpired)

        // Kiểm tra đã lưu DB (ADR-10: không lưu sessionToken thô xuống DB)
        val fromDb = transferRepository.getSessionById(session.sessionId)
        assertNotNull(fromDb)
        assertEquals(session.sessionId, fromDb?.sessionId)
        assertEquals("", fromDb?.sessionToken)

        // Kiểm tra audit log
        val logs = auditRepository.getRecentLogs().first()
        assertTrue(logs.any { it.eventType == AuditEventType.SESSION_CREATED && it.sessionId == session.sessionId })
    }

    private fun buildValidV2Payload(expiresAt: Long = System.currentTimeMillis() + 300_000L): SessionQrPayload {
        val km = SoftwareKeyManager().apply { generateDeviceKeyPair() }
        val fp = km.getDeviceCertificateSha256()!!
        val kOob = SessionSecretDeriver.generateOobSecret()
        return SessionQrPayload.createV2(
            oobSecretBytes = kOob,
            senderCertSha256 = fp,
            senderIp = "192.168.1.50",
            senderPort = 8888,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = 2048L,
            itemCount = 1,
            senderDeviceModel = "Xiaomi Redmi Turbo 4 Pro",
            expiresAt = expiresAt
        ).first
    }

    @Test
    fun testScanQrTokenUseCaseValidAndExpired() = runBlocking {
        val scanUseCase = ScanQrTokenUseCase(auditRepository)

        // 1. Quét payload v2 hợp lệ dạng JSON
        val validPayload = buildValidV2Payload()

        val jsonResult = scanUseCase(validPayload.toJson())
        assertTrue(jsonResult.isSuccess)
        val parsedJson = jsonResult.getOrThrow()
        assertEquals(validPayload.sessionId, parsedJson.sessionId)
        assertEquals(validPayload.sessionToken, parsedJson.sessionToken)
        assertEquals("192.168.1.50", parsedJson.senderIp)
        assertEquals(validPayload.senderCertFingerprint, parsedJson.senderCertFingerprint)

        // 2. Quét payload v2 hợp lệ dạng URI filetransfer://drop?v=2&p=...
        val uriResult = scanUseCase(validPayload.toQrString())
        assertTrue(uriResult.isSuccess)
        val parsedUri = uriResult.getOrThrow()
        assertEquals(validPayload.sessionId, parsedUri.sessionId)
        assertEquals(validPayload.sessionToken, parsedUri.sessionToken)

        // 3. Quét mã QR đã hết hạn (TTL) -> mã lỗi 0x103 (ERR_SESSION_EXPIRED)
        val expiredPayload = buildValidV2Payload(expiresAt = System.currentTimeMillis() - 1000L)
        val expiredResult = scanUseCase(expiredPayload.toQrString())
        assertTrue(expiredResult.isFailure)
        assertTrue(expiredResult.exceptionOrNull() is DomainError.SessionExpired)

        // 4. Mã QR v1 cũ (không có v=2) -> bị từ chối với lỗi 0x107 (anti-downgrade)
        val legacyQr = "filetransfer://drop?payload=eyJzaWQiOiJzZXNzXzAwMSIsInRvayI6InRva18xIn0"
        val legacyResult = scanUseCase(legacyQr)
        assertTrue("QR v1 cũ phải bị từ chối", legacyResult.isFailure)
        assertTrue(legacyResult.exceptionOrNull() is DomainError.ProtocolVersionMismatch)

        // 5. Mã QR thiếu fp hoặc k sai độ dài -> bị từ chối với lỗi 0x101
        val invalidFpPayload = validPayload.copy(senderCertFingerprint = "short_invalid_fp")
        val invalidResult = scanUseCase(invalidFpPayload.toQrString())
        assertTrue("QR có fp không hợp lệ phải bị từ chối", invalidResult.isFailure)
        assertTrue(invalidResult.exceptionOrNull() is DomainError.InvalidCredential)
    }

    @Test
    fun testManageApprovalModeUseCase() = runBlocking {
        val session = TransferSession(
            sessionId = "sess_appr_toggle",
            sessionToken = "tok_toggle",
            direction = TransferDirection.SENDER,
            totalBytes = 1024L,
            approvalMode = ApprovalMode.MANUAL_APPROVAL,
            status = SessionStatus.PENDING
        )
        transferRepository.createSession(session)

        val manageUseCase = ManageApprovalModeUseCase(transferRepository, auditRepository)
        manageUseCase("sess_appr_toggle", ApprovalMode.AUTO_ACCEPT)

        val updated = transferRepository.getSessionById("sess_appr_toggle")
        assertEquals(ApprovalMode.AUTO_ACCEPT, updated?.approvalMode)

        val logs = auditRepository.getRecentLogs(1).first()
        assertEquals(AuditEventType.APPROVAL_MODE_CHANGED, logs.first().eventType)
    }

    @Test
    fun testCancelTransferSessionUseCaseWithWipe() = runBlocking {
        val tempFile = tempFolder.newFile("transfer_temp.part")
        FileOutputStream(tempFile).use { it.write(ByteArray(512) { 0xFF.toByte() }) }
        assertTrue(tempFile.exists())

        val session = TransferSession(
            sessionId = "sess_to_cancel",
            sessionToken = "tok_cancel",
            direction = TransferDirection.RECEIVER,
            totalBytes = 1024L,
            tempFilePath = tempFile.absolutePath,
            status = SessionStatus.TRANSFERRING
        )
        transferRepository.createSession(session)

        val cancelUseCase = CancelTransferSessionUseCase(
            transferRepository = transferRepository,
            transferCoordinator = null,
            auditRepository = auditRepository
        )

        val result = cancelUseCase.execute("sess_to_cancel", tempFile)
        assertTrue(result.isSuccess)

        // Cập nhật trạng thái CANCELLED
        val cancelledSession = transferRepository.getSessionById("sess_to_cancel")
        assertEquals(SessionStatus.CANCELLED, cancelledSession?.status)

        // Tệp tạm đã bị tiêu hủy sạch (không còn tồn tại)
        assertFalse(tempFile.exists())

        // Đã ghi log TRANSFER_CANCELLED
        val logs = auditRepository.getRecentLogs().first()
        assertTrue(logs.any { it.eventType == AuditEventType.TRANSFER_CANCELLED && it.sessionId == "sess_to_cancel" })
    }

    @Test
    fun testResumeTransferUseCase() = runBlocking {
        val session = TransferSession(
            sessionId = "sess_to_resume",
            sessionToken = "tok_resume",
            direction = TransferDirection.RECEIVER,
            totalBytes = 2048L,
            confirmedOffset = 1024L,
            status = SessionStatus.PAUSED
        )
        transferRepository.createSession(session)

        val resumeUseCase = ResumeTransferUseCase(
            transferRepository = transferRepository,
            transferCoordinator = null,
            auditRepository = auditRepository
        )

        // 1. Khôi phục phiên PAUSED thành công
        val result = resumeUseCase("sess_to_resume")
        assertTrue(result.isSuccess)
        val resumed = result.getOrThrow()
        assertEquals(SessionStatus.TRANSFERRING, resumed.status)

        val fromDb = transferRepository.getSessionById("sess_to_resume")
        assertEquals(SessionStatus.TRANSFERRING, fromDb?.status)

        // Đã ghi log TRANSFER_RESUMED
        val logs = auditRepository.getRecentLogs().first()
        assertTrue(logs.any { it.eventType == AuditEventType.TRANSFER_RESUMED && it.sessionId == "sess_to_resume" })

        // 2. Khôi phục phiên COMPLETED thất bại
        transferRepository.updateSessionStatus("sess_to_resume", SessionStatus.COMPLETED)
        val invalidResume = resumeUseCase("sess_to_resume")
        assertTrue(invalidResume.isFailure)
        assertTrue(invalidResume.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun testRecordSecurityAuditUseCase() = runBlocking {
        val recordUseCase = RecordSecurityAuditUseCase(auditRepository)
        val res = recordUseCase(
            eventType = AuditEventType.DEVICE_CONNECTED,
            details = "Thiết bị Xiaomi Redmi Turbo 4 Pro đã kết nối",
            sessionId = "sess_audit_test",
            actorDevice = "Xiaomi Redmi Turbo 4 Pro"
        )
        assertTrue(res.isSuccess)

        val logs = auditRepository.getRecentLogs().first()
        val match = logs.firstOrNull { it.sessionId == "sess_audit_test" }
        assertNotNull(match)
        assertEquals(AuditEventType.DEVICE_CONNECTED, match?.eventType)
        assertEquals("Xiaomi Redmi Turbo 4 Pro", match?.actorDevice)
    }

    @Test
    fun testCreateSenderSessionWithMultipleFiles() = runBlocking {
        val file1 = createSampleFile("photo1.jpg", 1024)
        val file2 = createSampleFile("photo2.png", 2048)

        val useCase = CreateSenderSessionUseCase(
            transferRepository = transferRepository,
            deviceIdentityManager = deviceIdentityManager,
            auditRepository = auditRepository
        )

        val result = useCase.execute(
            files = listOf(file1, file2),
            senderIp = "192.168.1.100",
            senderPort = 8888,
            approvalMode = ApprovalMode.AUTO_ACCEPT,
            channel = TransferChannel.DIRECT_LAN
        )

        assertTrue("Khởi tạo phiên chia sẻ nhiều tệp phải thành công", result.isSuccess)
        val (session, qrPayload) = result.getOrThrow()
        assertEquals(TransferType.BATCH_FILES, session.transferType)
        assertEquals(3072L, session.totalBytes)
        assertEquals(2, qrPayload.itemCount)
    }
}
