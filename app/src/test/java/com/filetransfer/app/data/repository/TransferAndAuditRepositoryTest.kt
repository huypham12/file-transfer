package com.filetransfer.app.data.repository

import com.filetransfer.app.data.local.db.dao.InMemoryAuditLogDao
import com.filetransfer.app.data.local.db.dao.InMemorySessionReceiverDao
import com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.SessionReceiver
import com.filetransfer.app.domain.model.SessionReceiverStatus
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.repository.IAuditRepository
import com.filetransfer.app.domain.repository.ITransferRepository
import com.filetransfer.app.domain.usecase.transfer.StopSharingSessionUseCase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Kiểm thử tích hợp giữa Repositories và DAOs theo SDD Chương 4 & 5.
 */
class TransferAndAuditRepositoryTest {

    private lateinit var sessionDao: InMemoryTransferSessionDao
    private lateinit var receiverDao: InMemorySessionReceiverDao
    private lateinit var auditDao: InMemoryAuditLogDao
    private lateinit var transferRepository: ITransferRepository
    private lateinit var auditRepository: IAuditRepository

    @Before
    fun setUp() {
        sessionDao = InMemoryTransferSessionDao()
        receiverDao = InMemorySessionReceiverDao()
        auditDao = InMemoryAuditLogDao()
        transferRepository = TransferRepositoryImpl(sessionDao, receiverDao)
        auditRepository = AuditRepositoryImpl(auditDao)
    }

    @Test
    fun testTransferRepositoryLifecycle() = runBlocking {
        val session = TransferSession(
            sessionId = "sess_repo_001",
            sessionToken = "token_qr_xyz",
            direction = TransferDirection.SENDER,
            channel = TransferChannel.DIRECT_LAN,
            peerDeviceModel = "Xiaomi 14",
            peerFingerprint = "fp_x14",
            approvalMode = ApprovalMode.MANUAL_APPROVAL,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = 1048576L,
            confirmedOffset = 0L,
            status = SessionStatus.PENDING
        )

        // 1. Tạo phiên
        transferRepository.createSession(session)

        // 2. Tra cứu theo ID
        val retrieved = transferRepository.getSessionById("sess_repo_001")
        assertNotNull(retrieved)
        assertEquals("token_qr_xyz", retrieved?.sessionToken)
        assertEquals("Xiaomi 14", retrieved?.peerDeviceModel)

        // 3. Tra cứu bằng Token O(1)
        val byToken = transferRepository.findByToken("token_qr_xyz")
        assertNotNull(byToken)
        assertEquals("sess_repo_001", byToken?.sessionId)

        // 4. Quan sát luồng Flow
        val flowSession = transferRepository.observeSessionById("sess_repo_001").first()
        assertNotNull(flowSession)
        assertEquals(SessionStatus.PENDING, flowSession?.status)

        // 5. Cập nhật Checkpoint
        transferRepository.updateCheckpoint("sess_repo_001", 524288L)
        val afterCheckpoint = transferRepository.getSessionById("sess_repo_001")
        assertEquals(524288L, afterCheckpoint?.confirmedOffset)

        // 6. Cập nhật trạng thái
        transferRepository.updateSessionStatus("sess_repo_001", SessionStatus.COMPLETED)
        val completed = transferRepository.getSessionById("sess_repo_001")
        assertEquals(SessionStatus.COMPLETED, completed?.status)
        assertNotNull(completed?.completedAt)

        // 7. Xóa phiên
        transferRepository.deleteSession("sess_repo_001")
        assertNull(transferRepository.getSessionById("sess_repo_001"))
    }

    @Test
    fun testAuditRepositoryLoggingAndFlow() = runBlocking {
        val log1 = SecurityAuditLog(
            sessionId = "sess_aud_1",
            timestamp = 1000L,
            eventType = AuditEventType.SESSION_CREATED,
            actorDevice = "LOCAL_DEVICE",
            channel = "DIRECT_LAN",
            severity = AuditSeverity.INFO,
            details = "Khởi tạo phiên Drop"
        )
        val log2 = SecurityAuditLog(
            sessionId = "sess_aud_1",
            timestamp = 2000L,
            eventType = AuditEventType.CHECKSUM_VERIFIED,
            actorDevice = "Xiaomi 14",
            channel = "DIRECT_LAN",
            severity = AuditSeverity.INFO,
            details = "Mã băm SHA-256 khớp 100%"
        )

        auditRepository.logEvent(log1)
        auditRepository.logEvent(log2)

        val recentLogs = auditRepository.getRecentLogs(10).first()
        assertEquals(2, recentLogs.size)
        // Mới nhất lên đầu
        assertEquals(AuditEventType.CHECKSUM_VERIFIED, recentLogs[0].eventType)
        assertEquals(AuditEventType.SESSION_CREATED, recentLogs[1].eventType)

        val sessionLogs = auditRepository.getLogsBySession("sess_aud_1").first()
        assertEquals(2, sessionLogs.size)
    }

    @Test
    fun testGetActiveAndAllSessions() = runBlocking {
        transferRepository.createSession(
            TransferSession(sessionId = "s1", direction = TransferDirection.SENDER, totalBytes = 100, status = SessionStatus.TRANSFERRING)
        )
        transferRepository.createSession(
            TransferSession(sessionId = "s2", direction = TransferDirection.RECEIVER, totalBytes = 200, status = SessionStatus.PAUSED)
        )
        transferRepository.createSession(
            TransferSession(sessionId = "s3", direction = TransferDirection.SENDER, totalBytes = 300, status = SessionStatus.COMPLETED)
        )

        val active = transferRepository.getActiveSessions().first()
        assertEquals(2, active.size)
        val activeIds = active.map { it.sessionId }
        assertTrue(activeIds.contains("s1"))
        assertTrue(activeIds.contains("s2"))

        val all = transferRepository.getAllSessions().first()
        assertEquals(3, all.size)
    }

    @Test
    fun testAuditRepositoryLoggingWithUnknownSession_doesNotCrash() = runBlocking {
        val repoWithDao = AuditRepositoryImpl(auditDao, sessionDao)
        val orphanLog = SecurityAuditLog(
            sessionId = "non_existent_session_999",
            timestamp = 3000L,
            eventType = AuditEventType.SECURITY_ALERT,
            actorDevice = "EXTERNAL_PEER",
            channel = "DIRECT_LAN",
            severity = AuditSeverity.WARNING,
            details = "Quét phải mã QR lạ chưa tồn tại trong CSDL"
        )

        // Không bao giờ được ném exception làm crash ứng dụng
        repoWithDao.logEvent(orphanLog)

        val recentLogs = repoWithDao.getRecentLogs(10).first()
        assertTrue(recentLogs.isNotEmpty())
    }

    @Test
    fun testSessionReceiversAndStopSharingUseCaseOutcomes() = runBlocking {
        val sId = "sess_outcome_test"
        val session = TransferSession(
            sessionId = sId,
            sessionToken = "tok_test",
            direction = TransferDirection.SENDER,
            channel = TransferChannel.DIRECT_LAN,
            maxReceivers = 2,
            totalBytes = 2048L,
            status = SessionStatus.PENDING
        )
        transferRepository.createSession(session)

        val stopUseCase = StopSharingSessionUseCase(transferRepository, auditRepository)

        // Case 1: No receivers completed, user stops -> CANCELLED
        var outcome = stopUseCase.execute(sId, isExpired = false)
        assertEquals(SessionStatus.CANCELLED, outcome)
        var updated = transferRepository.getSessionById(sId)
        assertEquals(SessionStatus.CANCELLED, updated?.status)

        // Case 2: No receivers completed, QR expired -> EXPIRED
        outcome = stopUseCase.execute(sId, isExpired = true)
        assertEquals(SessionStatus.EXPIRED, outcome)
        updated = transferRepository.getSessionById(sId)
        assertEquals(SessionStatus.EXPIRED, updated?.status)

        // Case 3: 1 of 2 receivers completed -> PARTIALLY_COMPLETED
        val r1 = SessionReceiver(
            sessionId = sId,
            receiverFingerprint = "fp_rec_1",
            deviceModel = "Pixel 8",
            deviceManufacturer = "Google",
            status = SessionReceiverStatus.COMPLETED,
            bytesTransferred = 2048L,
            totalBytes = 2048L,
            completedAt = System.currentTimeMillis()
        )
        transferRepository.upsertSessionReceiver(r1)
        assertEquals(1, transferRepository.countCompletedReceivers(sId))

        outcome = stopUseCase.execute(sId, isExpired = false)
        assertEquals(SessionStatus.PARTIALLY_COMPLETED, outcome)
        updated = transferRepository.getSessionById(sId)
        assertEquals(SessionStatus.PARTIALLY_COMPLETED, updated?.status)

        // Case 4: 2 of 2 receivers completed -> COMPLETED
        val r2 = SessionReceiver(
            sessionId = sId,
            receiverFingerprint = "fp_rec_2",
            deviceModel = "Galaxy S24",
            deviceManufacturer = "Samsung",
            status = SessionReceiverStatus.COMPLETED,
            bytesTransferred = 2048L,
            totalBytes = 2048L,
            completedAt = System.currentTimeMillis()
        )
        transferRepository.upsertSessionReceiver(r2)
        assertEquals(2, transferRepository.countCompletedReceivers(sId))

        outcome = stopUseCase.execute(sId, isExpired = false)
        assertEquals(SessionStatus.COMPLETED, outcome)
        updated = transferRepository.getSessionById(sId)
        assertEquals(SessionStatus.COMPLETED, updated?.status)

        // Verify receiver list retrieval
        val receivers = transferRepository.getSessionReceivers(sId)
        assertEquals(2, receivers.size)
    }

    @Test
    fun testExpiredSessionNotOverwrittenByCancelled() = runBlocking {
        val sId = "sess_expired_guard_test"
        val session = TransferSession(
            sessionId = sId,
            sessionToken = "tok_guard",
            direction = TransferDirection.SENDER,
            channel = TransferChannel.DIRECT_LAN,
            maxReceivers = 2,
            totalBytes = 2048L,
            status = SessionStatus.PENDING
        )
        transferRepository.createSession(session)

        val stopUseCase = StopSharingSessionUseCase(transferRepository, auditRepository)

        // Khi TTL hết hạn -> EXPIRED
        val outcome1 = stopUseCase.execute(sId, isExpired = true)
        assertEquals(SessionStatus.EXPIRED, outcome1)
        val sessionAfterTtl = transferRepository.getSessionById(sId)
        assertEquals(SessionStatus.EXPIRED, sessionAfterTtl?.status)

        // Người dùng sau đó bấm đóng phiên (gọi với isExpired = false) -> Không bị ghi đè thành CANCELLED
        val outcome2 = stopUseCase.execute(sId, isExpired = false)
        assertEquals(SessionStatus.EXPIRED, outcome2)
        val sessionAfterUserStop = transferRepository.getSessionById(sId)
        assertEquals(SessionStatus.EXPIRED, sessionAfterUserStop?.status)
    }
}

