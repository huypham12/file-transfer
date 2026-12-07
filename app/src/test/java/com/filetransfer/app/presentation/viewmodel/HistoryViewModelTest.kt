package com.filetransfer.app.presentation.viewmodel

import com.filetransfer.app.data.local.db.dao.InMemorySessionReceiverDao
import com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao
import com.filetransfer.app.data.repository.TransferRepositoryImpl
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.SessionReceiver
import com.filetransfer.app.domain.model.SessionReceiverStatus
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.model.TransferType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var transferRepository: TransferRepositoryImpl
    private lateinit var viewModel: HistoryViewModel

    @Before
    fun setUp() {
        val sessionDao = InMemoryTransferSessionDao()
        val receiverDao = InMemorySessionReceiverDao()
        transferRepository = TransferRepositoryImpl(sessionDao, receiverDao)

        viewModel = HistoryViewModel(
            transferRepository = transferRepository,
            openFileSecurelyUseCase = null,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )
    }

    private suspend fun insertSampleSessions() {
        // 1. Received session (Completed)
        transferRepository.createSession(
            TransferSession(
                sessionId = "recv_001",
                sessionToken = "token_001",
                direction = TransferDirection.RECEIVER,
                channel = TransferChannel.DIRECT_LAN,
                peerDeviceModel = "Xiaomi 14",
                peerFingerprint = "fp_xiaomi14",
                approvalMode = ApprovalMode.AUTO_ACCEPT,
                transferType = TransferType.SINGLE_FILE,
                manifestJson = """[{"fileName":"bao_cao_quy_4.pdf","fileSize":2097152}]""",
                totalBytes = 2097152L,
                status = SessionStatus.COMPLETED
            )
        )

        // 2. Sent session (Completed)
        transferRepository.createSession(
            TransferSession(
                sessionId = "sent_001",
                sessionToken = "token_002",
                direction = TransferDirection.SENDER,
                channel = TransferChannel.RELAY_E2EE,
                peerDeviceModel = "Pixel 8 Pro",
                peerFingerprint = "fp_pixel8",
                approvalMode = ApprovalMode.MANUAL_APPROVAL,
                transferType = TransferType.BATCH_FILES,
                manifestJson = """[{"fileName":"source_code.zip","fileSize":10485760}]""",
                totalBytes = 10485760L,
                status = SessionStatus.COMPLETED
            )
        )

        // 3. Sent session (Failed)
        transferRepository.createSession(
            TransferSession(
                sessionId = "sent_002",
                sessionToken = "token_003",
                direction = TransferDirection.SENDER,
                channel = TransferChannel.DIRECT_LAN,
                peerDeviceModel = "Galaxy S24",
                peerFingerprint = "fp_s24",
                approvalMode = ApprovalMode.MANUAL_APPROVAL,
                transferType = TransferType.SINGLE_FILE,
                manifestJson = """[{"fileName":"video_4k.mp4","fileSize":52428800}]""",
                totalBytes = 52428800L,
                status = SessionStatus.FAILED
            )
        )
    }

    @Test
    fun testLoadHistory_splitsReceivedAndSentSessionsCorrectly() = runBlocking {
        insertSampleSessions()
        viewModel.loadHistory()

        val state = viewModel.uiState.value
        assertEquals(1, state.receivedSessions.size)
        assertEquals("recv_001", state.receivedSessions[0].sessionId)
        assertEquals(2097152L, state.receivedSessions[0].totalBytes)

        assertEquals(2, state.sentSessions.size)
        val sentIds = state.sentSessions.map { it.sessionId }
        assertTrue(sentIds.contains("sent_001"))
        assertTrue(sentIds.contains("sent_002"))
    }

    @Test
    fun testSelectTab_updatesSelectedTab() {
        assertEquals(HistoryTab.RECEIVED, viewModel.uiState.value.selectedTab)
        viewModel.selectTab(HistoryTab.SENT)
        assertEquals(HistoryTab.SENT, viewModel.uiState.value.selectedTab)
        viewModel.selectTab(HistoryTab.RECEIVED)
        assertEquals(HistoryTab.RECEIVED, viewModel.uiState.value.selectedTab)
    }

    @Test
    fun testResolveSessionFile_findsTempFilePathIfExists() {
        val testFile = tempFolder.newFile("sample_file.txt").apply {
            writeText("Test filetransfer content")
        }

        val session = TransferSession(
            sessionId = "test_sess",
            direction = TransferDirection.RECEIVER,
            totalBytes = testFile.length(),
            tempFilePath = testFile.absolutePath
        )

        val resolved = viewModel.resolveSessionFile(
            context = null,
            session = session
        )

        assertNotNull(resolved)
        assertEquals(testFile.absolutePath, resolved?.absolutePath)
        assertTrue(resolved!!.exists())
    }

    @Test
    fun testClearFeedback_resetsMessage() {
        viewModel.clearFeedback()
        assertEquals(null, viewModel.uiState.value.errorMessage)
        assertEquals(null, viewModel.uiState.value.actionFeedbackMessage)
    }

    @Test
    fun testOpenFileSecurely_whenFileDoesNotExist_returnsFalse() {
        val missingFile = File(tempFolder.root, "ghost_file.pdf")
        var resultSuccess: Boolean? = null
        var resultMsg: String? = null
        val activity: androidx.fragment.app.FragmentActivity? = null

        viewModel.openFileSecurely(activity, missingFile) { success: Boolean, msg: String? ->
            resultSuccess = success
            resultMsg = msg
        }

        assertEquals(false, resultSuccess)
        assertTrue(resultMsg?.contains("Không còn tệp trong ứng dụng") == true)
    }

    @Test
    fun testOpenFileSecurely_whenUseCaseNull_returnsFalse() {
        val existingFile = tempFolder.newFile("sample.txt")
        var resultSuccess: Boolean? = null
        var resultMsg: String? = null
        val activity: androidx.fragment.app.FragmentActivity? = null

        viewModel.openFileSecurely(activity, existingFile) { success: Boolean, msg: String? ->
            resultSuccess = success
            resultMsg = msg
        }

        assertEquals(false, resultSuccess)
        assertTrue(resultMsg?.contains("chưa được khởi tạo") == true)
    }

    @Test
    fun testObserveSessionReceivers_returnsReceiversFromRepository() = runBlocking {
        val receiver = SessionReceiver(
            sessionId = "sent_001",
            receiverFingerprint = "fp_recv_99",
            deviceModel = "Pixel 8",
            deviceManufacturer = "Google",
            channel = TransferChannel.DIRECT_LAN,
            bytesTransferred = 1048576L,
            totalBytes = 2097152L,
            status = SessionReceiverStatus.TRANSFERRING
        )
        transferRepository.upsertSessionReceiver(receiver)

        val receivers = viewModel.observeSessionReceivers("sent_001").first()
        assertEquals(1, receivers.size)
        assertEquals("Pixel 8", receivers[0].deviceModel)
        assertEquals(SessionReceiverStatus.TRANSFERRING, receivers[0].status)
    }

    @Test
    fun testHistoryUiState_withPartiallyCompletedAndExpiredSessions() = runBlocking {
        transferRepository.createSession(
            TransferSession(
                sessionId = "sent_expired",
                sessionToken = "token_exp",
                direction = TransferDirection.SENDER,
                channel = TransferChannel.DIRECT_LAN,
                status = SessionStatus.EXPIRED,
                closeReason = "TTL expired",
                maxReceivers = 3,
                totalBytes = 1048576L
            )
        )
        transferRepository.createSession(
            TransferSession(
                sessionId = "sent_partial",
                sessionToken = "token_part",
                direction = TransferDirection.SENDER,
                channel = TransferChannel.RELAY_E2EE,
                status = SessionStatus.PARTIALLY_COMPLETED,
                closeReason = "Stopped by user",
                maxReceivers = 5,
                totalBytes = 2097152L
            )
        )

        viewModel.loadHistory()
        val sent = viewModel.uiState.value.sentSessions
        val expired = sent.firstOrNull { it.sessionId == "sent_expired" }
        val partial = sent.firstOrNull { it.sessionId == "sent_partial" }

        assertNotNull(expired)
        assertEquals(SessionStatus.EXPIRED, expired?.status)
        assertEquals("TTL expired", expired?.closeReason)
        assertEquals(3, expired?.maxReceivers)

        assertNotNull(partial)
        assertEquals(SessionStatus.PARTIALLY_COMPLETED, partial?.status)
        assertEquals("Stopped by user", partial?.closeReason)
        assertEquals(5, partial?.maxReceivers)
    }
}

