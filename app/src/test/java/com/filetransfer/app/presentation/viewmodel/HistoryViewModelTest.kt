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
import org.junit.Assert.assertNull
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

    @Test
    fun testLoadHistory_calledRepeatedlyOnActiveFlow_doesNotExposeCancellationError() = runBlocking {
        insertSampleSessions()

        viewModel.loadHistory()
        viewModel.loadHistory()
        viewModel.loadHistory()

        val state = viewModel.uiState.value
        assertNull("Hủy Job cũ khi tải lại không được gán lỗi CancellationException vào errorMessage", state.errorMessage)
        assertEquals(1, state.receivedSessions.size)
        assertEquals(2, state.sentSessions.size)
    }

    @Test
    fun testLoadHistory_whenVaultSessionCountsThrows_stillDisplaysHistory() = runBlocking {
        insertSampleSessions()
        val failingVaultRepo = object : com.filetransfer.app.domain.repository.IVaultRepository {
            override val status = kotlinx.coroutines.flow.MutableStateFlow(com.filetransfer.app.domain.model.VaultStatus())
            override suspend fun initialize() {}
            override suspend fun setup(password: CharArray) {}
            override suspend fun unlock(password: CharArray) {}
            override fun lock() {}
            override suspend fun changePassword(current: CharArray, replacement: CharArray) {}
            override suspend fun sources(): List<com.filetransfer.app.domain.model.VaultSource> = emptyList()
            override suspend fun files(): List<com.filetransfer.app.domain.model.VaultFile> = emptyList()
            override suspend fun fileSummaries(): List<com.filetransfer.app.domain.model.VaultFileSummary> = emptyList()
            override suspend fun sessionCounts(): Map<String, Int> = throw IllegalStateException("Vault DB unavailable")
            override suspend fun importFile(source: com.filetransfer.app.domain.model.VaultSource): com.filetransfer.app.domain.model.VaultImportResult {
                error("unused")
            }
            override suspend fun importExternalFile(input: com.filetransfer.app.domain.model.ExternalVaultInput): com.filetransfer.app.domain.model.VaultExternalImportResult {
                error("unused")
            }
            override suspend fun retryCleanup(id: String) {}
            override suspend fun preparePreview(id: String): String = ""
            override suspend fun export(id: String, output: java.io.OutputStream) {}
            override suspend fun delete(id: String) {}
            override suspend fun reset() {}
        }
        val vmWithFailingVault = HistoryViewModel(
            transferRepository = transferRepository,
            openFileSecurelyUseCase = null,
            customScope = CoroutineScope(Dispatchers.Unconfined),
            vaultRepository = failingVaultRepo
        )

        val state = vmWithFailingVault.uiState.value
        assertNull("Lỗi đọc Vault count không được chặn hiển thị lịch sử", state.errorMessage)
        assertEquals(1, state.receivedSessions.size)
        assertEquals(2, state.sentSessions.size)
        assertTrue(state.vaultCounts.isEmpty())
    }

    @Test
    fun testBatchChildItemsAndLocationState_mixedLocalAndVaultFiles() {
        runBlocking {
        val batchDir = java.io.File.createTempFile("history_batch", "").apply {
            delete()
            mkdirs()
        }
        val remainingLocal = java.io.File(batchDir, "kept.txt").apply { writeText("keep") }
        val movedVaultPath = java.io.File(batchDir, "secret.pdf").absolutePath

        val session = com.filetransfer.app.domain.model.TransferSession(
            sessionId = "sess_mixed",
            sessionToken = "tok_mixed",
            direction = com.filetransfer.app.domain.model.TransferDirection.RECEIVER,
            channel = com.filetransfer.app.domain.model.TransferChannel.DIRECT_LAN,
            peerDeviceModel = "Pixel",
            peerFingerprint = "fp_pixel",
            approvalMode = com.filetransfer.app.domain.model.ApprovalMode.AUTO_ACCEPT,
            transferType = com.filetransfer.app.domain.model.TransferType.BATCH_FILES,
            totalBytes = 1024L,
            manifestJson = "[]",
            status = com.filetransfer.app.domain.model.SessionStatus.COMPLETED,
            startedAt = System.currentTimeMillis(),
            tempFilePath = batchDir.absolutePath
        )
        transferRepository.createSession(session)

        val fakeVault = object : com.filetransfer.app.domain.repository.IVaultRepository {
            override val status = kotlinx.coroutines.flow.MutableStateFlow(com.filetransfer.app.domain.model.VaultStatus())
            override suspend fun initialize() {}
            override suspend fun setup(password: CharArray) {}
            override suspend fun unlock(password: CharArray) {}
            override fun lock() {}
            override suspend fun changePassword(current: CharArray, replacement: CharArray) {}
            override suspend fun sources() = emptyList<com.filetransfer.app.domain.model.VaultSource>()
            override suspend fun files() = emptyList<com.filetransfer.app.domain.model.VaultFile>()
            override suspend fun fileSummaries() = listOf(
                com.filetransfer.app.domain.model.VaultFileSummary(
                    id = "v1",
                    sessionId = "sess_mixed",
                    relativePath = "${batchDir.name}/secret.pdf",
                    sourcePath = movedVaultPath,
                    size = 512L,
                    state = com.filetransfer.app.domain.model.VaultFileState.READY,
                    isExternal = false
                )
            )
            override suspend fun sessionCounts() = mapOf("sess_mixed" to 1)
            override suspend fun importFile(source: com.filetransfer.app.domain.model.VaultSource) = error("unused")
            override suspend fun importExternalFile(input: com.filetransfer.app.domain.model.ExternalVaultInput) = error("unused")
            override suspend fun retryCleanup(id: String) {}
            override suspend fun preparePreview(id: String) = ""
            override suspend fun export(id: String, output: java.io.OutputStream) {}
            override suspend fun delete(id: String) {}
            override suspend fun reset() {}
        }

        val vm = HistoryViewModel(
            transferRepository = transferRepository,
            openFileSecurelyUseCase = null,
            customScope = CoroutineScope(Dispatchers.Unconfined),
            vaultRepository = fakeVault
        )

        assertEquals(HistoryLocationState.MIXED_BATCH, vm.resolveSessionLocationState(null, session))
        val children = vm.buildBatchChildItems(null, session)
        assertEquals(2, children.size)
        val localChild = children.first { it.name == remainingLocal.name }
        val vaultChild = children.first { it.name == "secret.pdf" }
        assertNotNull(localChild.localFile)
        assertNull(localChild.vaultFile)
        assertNull(vaultChild.localFile)
        assertNotNull(vaultChild.vaultFile)

        batchDir.deleteRecursively()
        }
    }

    @Test
    fun resolveDisplayFileName_usesTempFileNameWhenManifestEmptyAndSkipsPlaceholders() {
        val withRealTemp = TransferSession(
            sessionId = "s_real",
            sessionToken = "t_real",
            direction = TransferDirection.RECEIVER,
            channel = TransferChannel.RELAY_E2EE,
            peerDeviceModel = "Emulator",
            peerFingerprint = "fp",
            transferType = TransferType.SINGLE_FILE,
            totalBytes = 182897L,
            manifestJson = "[]",
            tempFilePath = "/data/user/0/com.filetransfer.app.debug/files/transfers/completed/anh-phong-canh-66-1.jpg",
            status = SessionStatus.COMPLETED
        )
        assertEquals("anh-phong-canh-66-1.jpg", HistoryViewModel.resolveDisplayFileName(withRealTemp))

        val withPlaceholderTemp = withRealTemp.copy(
            manifestJson = "[]",
            tempFilePath = "/data/user/0/com.filetransfer.app.debug/files/transfers/completed/file_12345678"
        )
        assertNull(HistoryViewModel.resolveDisplayFileName(withPlaceholderTemp))

        val withManifest = withPlaceholderTemp.copy(
            manifestJson = """[{"relativePath":"tai_lieu.pdf","fileSize":1024}]"""
        )
        assertEquals("tai_lieu.pdf", HistoryViewModel.resolveDisplayFileName(withManifest))
    }

    @Test
    fun updateSessionManifest_updatesStoredManifestJson() = runBlocking {
        insertSampleSessions()
        val updatedManifest = """[{"relativePath":"anh-moi.jpg","fileSize":1234,"mimeType":"image/jpeg"}]"""
        transferRepository.updateSessionManifest("recv_001", updatedManifest)

        val updated = transferRepository.getSessionById("recv_001")
        assertNotNull(updated)
        assertEquals(updatedManifest, updated?.manifestJson)
    }

    @Test
    fun resolveDisplaySummary_fiveFileBatch3Images2Videos_returnsMultiFileSummaryAndAllItems() {
        val fiveFileManifest = """
            [
              {"relativePath":"IMG_01.jpg","fileSize":1048576,"mimeType":"image/jpeg"},
              {"relativePath":"IMG_02.png","fileSize":2097152,"mimeType":"image/png"},
              {"relativePath":"IMG_03.webp","fileSize":524288,"mimeType":"image/webp"},
              {"relativePath":"clip_50mb.mp4","fileSize":52428800,"mimeType":"video/mp4"},
              {"relativePath":"clip_200mb.mp4","fileSize":209715200,"mimeType":"video/mp4"}
            ]
        """.trimIndent()
        val total = 1048576L + 2097152L + 524288L + 52428800L + 209715200L

        val senderSession = TransferSession(
            sessionId = "batch_sender_5",
            sessionToken = "tok_s5",
            direction = TransferDirection.SENDER,
            channel = TransferChannel.DIRECT_LAN,
            peerDeviceModel = "Pixel 8",
            peerFingerprint = "fp_p8",
            transferType = TransferType.BATCH_FILES,
            totalBytes = total,
            manifestJson = fiveFileManifest,
            status = SessionStatus.COMPLETED
        )
        val receiverSession = senderSession.copy(
            sessionId = "batch_recv_5",
            direction = TransferDirection.RECEIVER,
            tempFilePath = "/data/user/0/com.filetransfer.app/files/transfers/completed/batch_123456"
        )

        listOf(senderSession, receiverSession).forEach { session ->
            val summary = HistoryViewModel.resolveDisplaySummary(session)
            assertTrue(summary.isMultiFile)
            assertEquals(5, summary.fileCount)
            assertEquals("5 tệp tin (IMG_01.jpg và 4 tệp khác)", summary.title)
            assertEquals("3 ảnh, 2 video", summary.subtitleDetail)
            assertEquals(5, summary.items.size)
            assertEquals(listOf("IMG_01.jpg", "IMG_02.png", "IMG_03.webp", "clip_50mb.mp4", "clip_200mb.mp4"), summary.items.map { it.name })
            assertEquals("5 tệp tin (IMG_01.jpg và 4 tệp khác)", HistoryViewModel.resolveDisplayFileName(session))
        }

        // Bảo toàn tương thích cho phiên BATCH_FILES chỉ có 1 tệp
        val singleBatch = senderSession.copy(
            manifestJson = """[{"fileName":"source_code.zip","fileSize":10485760}]"""
        )
        assertEquals("source_code.zip", HistoryViewModel.resolveDisplayFileName(singleBatch))
    }

    @Test
    fun vaultRevisionChange_updatesHistoryFromDownloadsToInVaultImmediately() = runBlocking {
        val tempDir = kotlin.io.path.createTempDirectory("history_vault_sync").toFile()
        try {
            val localFile = java.io.File(tempDir, "secret_photo.jpg").apply { writeText("photo-bytes") }
            val session = TransferSession(
                sessionId = "sess_vault_sync_1",
                sessionToken = "tok_vs1",
                direction = TransferDirection.RECEIVER,
                channel = TransferChannel.DIRECT_LAN,
                peerDeviceModel = "Xiaomi",
                peerFingerprint = "fp_xiaomi",
                transferType = TransferType.SINGLE_FILE,
                totalBytes = localFile.length(),
                manifestJson = """[{"relativePath":"secret_photo.jpg","fileSize":${localFile.length()}}]""",
                tempFilePath = localFile.absolutePath,
                status = SessionStatus.COMPLETED
            )
            transferRepository.createSession(session)

            val revisionFlow = kotlinx.coroutines.flow.MutableStateFlow(0L)
            var inVault = false
            val fakeVault = object : com.filetransfer.app.domain.repository.IVaultRepository {
                override val status = kotlinx.coroutines.flow.MutableStateFlow(com.filetransfer.app.domain.model.VaultStatus())
                override val vaultRevision = revisionFlow
                override suspend fun initialize() {}
                override suspend fun setup(password: CharArray) {}
                override suspend fun unlock(password: CharArray) {}
                override fun lock() {}
                override suspend fun changePassword(current: CharArray, replacement: CharArray) {}
                override suspend fun sources() = emptyList<com.filetransfer.app.domain.model.VaultSource>()
                override suspend fun files() = emptyList<com.filetransfer.app.domain.model.VaultFile>()
                override suspend fun fileSummaries(): List<com.filetransfer.app.domain.model.VaultFileSummary> {
                    return if (inVault) {
                        listOf(
                            com.filetransfer.app.domain.model.VaultFileSummary(
                                id = "vf_1",
                                sessionId = session.sessionId,
                                relativePath = "secret_photo.jpg",
                                sourcePath = localFile.absolutePath,
                                size = localFile.length(),
                                state = com.filetransfer.app.domain.model.VaultFileState.READY,
                                isExternal = false
                            )
                        )
                    } else emptyList()
                }
                override suspend fun sessionCounts(): Map<String, Int> = if (inVault) mapOf(session.sessionId to 1) else emptyMap()
                override suspend fun importFile(source: com.filetransfer.app.domain.model.VaultSource) = error("unused")
                override suspend fun importExternalFile(input: com.filetransfer.app.domain.model.ExternalVaultInput) = error("unused")
                override suspend fun retryCleanup(id: String) {}
                override suspend fun preparePreview(id: String) = ""
                override suspend fun export(id: String, output: java.io.OutputStream) {}
                override suspend fun delete(id: String) {}
                override suspend fun reset() {}
            }

            val vm = HistoryViewModel(
                transferRepository = transferRepository,
                openFileSecurelyUseCase = null,
                customScope = CoroutineScope(Dispatchers.Unconfined),
                vaultRepository = fakeVault
            )
            assertEquals(HistoryLocationState.IN_APP, vm.resolveSessionLocationState(null, session))

            // Giả lập tệp đã được đưa vào Kho bảo mật (xóa bản sandbox, nâng revision)
            assertTrue(localFile.delete())
            inVault = true
            revisionFlow.value = 1L

            assertEquals(HistoryLocationState.IN_VAULT, vm.resolveSessionLocationState(null, session))

            // Giả lập xóa Kho bảo mật khi chưa từng xuất ra Downloads -> phải hiện MISSING (đã xóa), không hiện IN_DOWNLOADS
            inVault = false
            revisionFlow.value = 2L
            assertEquals(HistoryLocationState.MISSING, vm.resolveSessionLocationState(null, session))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun markExportedToDownloads_persistsExportFlagPerSession() = runBlocking {
        insertSampleSessions()
        val before = transferRepository.getSessionById("recv_001")
        assertNotNull(before)
        org.junit.Assert.assertFalse(before!!.exportedToDownloads)

        transferRepository.markExportedToDownloads("recv_001", true)

        val after = transferRepository.getSessionById("recv_001")
        assertNotNull(after)
        assertTrue(after!!.exportedToDownloads)
    }
}

