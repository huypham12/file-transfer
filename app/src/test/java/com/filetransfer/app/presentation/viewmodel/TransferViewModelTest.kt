package com.filetransfer.app.presentation.viewmodel

import com.filetransfer.app.core.platform.network.INetworkMonitor
import com.filetransfer.app.core.platform.network.NetworkState
import com.filetransfer.app.core.platform.network.NetworkType
import com.filetransfer.app.core.platform.service.ITransferServiceController
import com.filetransfer.app.core.platform.service.TransferServiceState
import com.filetransfer.app.core.security.keystore.SoftwareKeyManager
import com.filetransfer.app.core.transfer.TransferCoordinator
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.core.transfer.TransferProgressCallback
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.data.local.db.dao.InMemoryAuditLogDao
import com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao
import com.filetransfer.app.data.repository.AuditRepositoryImpl
import com.filetransfer.app.data.repository.TransferRepositoryImpl
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferProgress
import com.filetransfer.app.domain.usecase.transfer.ControlSessionUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class FakeMonitor : INetworkMonitor {
    private val _networkState = MutableStateFlow(NetworkState(type = NetworkType.WIFI_SAME_LAN, isConnected = true))
    override val networkState: StateFlow<NetworkState> = _networkState.asStateFlow()
    override fun getCurrentNetworkType(): NetworkType = _networkState.value.type
    override fun getCurrentNetworkState(): NetworkState = _networkState.value
    override fun isOnline(): Boolean = _networkState.value.isConnected
    override fun startMonitoring() {}
    override fun stopMonitoring() {}
}

class FakeController : ITransferServiceController {
    private val _serviceState = MutableStateFlow(TransferServiceState())
    override val serviceState: StateFlow<TransferServiceState> = _serviceState.asStateFlow()
    override fun registerCallback(callback: TransferProgressCallback) {}
    override fun unregisterCallback(callback: TransferProgressCallback) {}
    override fun startSession(sessionId: String, documentName: String, totalBytes: Long, isLan: Boolean, isSender: Boolean) {}
    override fun updateChannel(isLan: Boolean) {}
    override fun notifyProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {}
    override fun notifyStateChanged(state: TransferEngineState) {}
    override fun notifyCompleted(transferId: String, finalSha256: String) {}
    override fun notifyError(errorCode: String, message: String) {}
    override fun requestPause() {}
    override fun requestResume() {}
    override fun requestCancel() {}
    override fun reset() {}
}

@OptIn(ExperimentalCoroutinesApi::class)
class TransferViewModelTest {

    private lateinit var transferRepository: TransferRepositoryImpl
    private lateinit var auditRepository: AuditRepositoryImpl
    private lateinit var coordinator: TransferCoordinator
    private lateinit var controlSessionUseCase: ControlSessionUseCase
    private lateinit var viewModel: TransferViewModel

    @Before
    fun setUp() {
        val sessionDao = InMemoryTransferSessionDao()
        val auditDao = InMemoryAuditLogDao()
        transferRepository = TransferRepositoryImpl(sessionDao)
        auditRepository = AuditRepositoryImpl(auditDao)

        coordinator = TransferCoordinator(
            lanEngine = LanTransferEngine(),
            relayEngine = RelayClientEngine(),
            networkMonitor = FakeMonitor(),
            transferRepository = transferRepository,
            serviceController = FakeController(),
            keyManager = SoftwareKeyManager(),
            ioDispatcher = Dispatchers.Unconfined
        )

        controlSessionUseCase = ControlSessionUseCase(
            transferCoordinator = coordinator,
            transferRepository = transferRepository,
            auditRepository = auditRepository
        )

        viewModel = TransferViewModel(
            controlSessionUseCase = controlSessionUseCase,
            transferCoordinator = coordinator,
            openFileSecurelyUseCase = null,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )
    }

    @Test
    fun testAttachSession_updatesSessionInfoAndPeerModel() {
        viewModel.attachSession(
            sessionId = "session_xyz",
            fileName = "data.zip",
            peerDeviceModel = "Xiaomi Redmi Turbo 4 Pro"
        )

        val state = viewModel.uiState.value
        assertEquals("session_xyz", state.sessionId)
        assertEquals("data.zip", state.fileName)
        assertEquals("Xiaomi Redmi Turbo 4 Pro", state.peerDeviceModel)
    }

    @Test
    fun testSetPeerDeviceModel_updatesState() {
        viewModel.setPeerDeviceModel("Samsung Galaxy S24 Ultra")
        assertEquals("Samsung Galaxy S24 Ultra", viewModel.uiState.value.peerDeviceModel)
    }

    @Test
    fun testSetCompletedFilePath_updatesState() {
        viewModel.setCompletedFilePath("/data/user/0/app/files/doc.pdf")
        assertEquals("/data/user/0/app/files/doc.pdf", viewModel.uiState.value.completedFilePath)
    }

    @Test
    fun testObserveProgress_collectsAndUpdatesState() = runBlocking {
        val progress = TransferProgress(
            sessionId = "sess_p1",
            bytesTransferred = 5 * 1024 * 1024L,
            totalBytes = 10 * 1024 * 1024L,
            progressPercent = 0.5f,
            speedBytesPerSec = 25 * 1024 * 1024L,
            channel = TransferChannel.DIRECT_LAN,
            state = TransferEngineState.TRANSFERRING
        )

        val progressFlow = flowOf(progress)
        viewModel.observeProgress(progressFlow, fileName = "video.mp4")

        val state = viewModel.uiState.value
        assertEquals("sess_p1", state.sessionId)
        assertEquals("video.mp4", state.fileName)
        assertEquals(0.5f, state.progressPercent, 0.001f)
        assertEquals(5 * 1024 * 1024L, state.transferredBytes)
        assertEquals(10 * 1024 * 1024L, state.totalBytes)
        assertEquals(TransferEngineState.TRANSFERRING, state.state)
    }

    @Test
    fun testPauseResumeCancelSession_updatesStateAndInvokesCoordinatorAndRepo() = runBlocking {
        transferRepository.createSession(
            com.filetransfer.app.domain.model.TransferSession(
                sessionId = "sess_cmd",
                direction = com.filetransfer.app.domain.model.TransferDirection.RECEIVER,
                totalBytes = 1024L,
                status = com.filetransfer.app.domain.model.SessionStatus.TRANSFERRING
            )
        )
        viewModel.attachSession("sess_cmd")

        viewModel.pauseSession("sess_cmd").join()
        assertEquals(TransferEngineState.PAUSED, viewModel.uiState.value.state)
        assertEquals(com.filetransfer.app.domain.model.SessionStatus.PAUSED, transferRepository.getSessionById("sess_cmd")?.status)

        viewModel.resumeSession("sess_cmd").join()
        assertEquals(TransferEngineState.TRANSFERRING, viewModel.uiState.value.state)
        assertEquals(com.filetransfer.app.domain.model.SessionStatus.TRANSFERRING, transferRepository.getSessionById("sess_cmd")?.status)

        viewModel.cancelSession("sess_cmd").join()
        assertEquals(TransferEngineState.CANCELLED, viewModel.uiState.value.state)
        assertEquals(com.filetransfer.app.domain.model.SessionStatus.CANCELLED, transferRepository.getSessionById("sess_cmd")?.status)
    }

    @Test
    fun testCreateTransferCallback_onError_preservesRejectedAndRelayBusySemantics() {
        val cb = viewModel.createTransferCallback(sessionId = "sess_err", fileName = "a.bin")

        cb.onError(com.filetransfer.app.domain.model.ErrorCode.ERR_DEVICE_REJECTED, "rejected")
        assertTrue(viewModel.uiState.value.errorMessage!!.contains("từ chối", ignoreCase = true))

        cb.onError(com.filetransfer.app.domain.model.ErrorCode.ERR_RELAY_CHANNEL_BUSY, "Relay busy")
        assertTrue(viewModel.uiState.value.errorMessage!!.contains("thiết bị khác", ignoreCase = true))
    }

    @Test
    fun testOnTransferFinished_withDirectory_populatesReceivedFileList() {
        val tempDir = java.io.File.createTempFile("test_batch", "").apply {
            delete()
            mkdirs()
        }
        java.io.File(tempDir, "img1.png").apply { writeText("image 1") }
        java.io.File(tempDir, "doc.pdf").apply { writeText("document text") }

        viewModel.onTransferFinished(tempDir)

        val state = viewModel.uiState.value
        assertEquals(TransferEngineState.COMPLETED, state.state)
        assertTrue(state.isDirectoryOrBatch)
        assertEquals(2, state.receivedFileList.size)
        assertEquals("doc.pdf", state.receivedFileList[0].name)
        assertEquals("img1.png", state.receivedFileList[1].name)

        tempDir.deleteRecursively()
    }

    @Test
    fun testSyncVaultAndDiskState_marksVaultedBatchChildrenWhenMovedToVault() {
        val tempDir = java.io.File.createTempFile("test_vault_sync", "").apply {
            delete()
            mkdirs()
        }
        val docFile = java.io.File(tempDir, "doc.pdf").apply { writeText("secret") }
        val imgFile = java.io.File(tempDir, "img.png").apply { writeText("keep") }

        viewModel.onTransferFinished(tempDir)
        docFile.delete()

        val vaultSummary = com.filetransfer.app.domain.model.VaultFileSummary(
            id = "v_doc",
            sessionId = "sess_batch",
            relativePath = "${tempDir.name}/doc.pdf",
            sourcePath = docFile.absolutePath,
            size = 6L,
            state = com.filetransfer.app.domain.model.VaultFileState.READY,
            isExternal = false
        )
        viewModel.syncVaultAndDiskState(
            context = android.content.ContextWrapper(null),
            vaultSessionFiles = listOf(vaultSummary)
        )

        val updated = viewModel.uiState.value.receivedFileList
        assertEquals(FileStorageState.VAULTED, updated.first { it.name == "doc.pdf" }.storageState)
        assertEquals(FileStorageState.SANDBOX_ONLY, updated.first { it.name == "img.png" }.storageState)

        tempDir.deleteRecursively()
    }

    @Test
    fun testCanRetryConnection_trueForNetworkError_falseForSecurityOrCancel() {
        val cb = viewModel.createTransferCallback("sess_retry", "video_4gb.mp4")

        cb.onError(com.filetransfer.app.domain.model.ErrorCode.ERR_RELAY_UNAVAILABLE, "Mất mạng")
        assertTrue("Lỗi mạng Relay phải cho phép hiển thị nút Tiếp tục nhận", viewModel.uiState.value.canRetryConnection)

        cb.onError(com.filetransfer.app.domain.model.ErrorCode.ERR_DEVICE_REJECTED, "Bị từ chối")
        assertFalse("Bị người gửi từ chối không được phép retry", viewModel.uiState.value.canRetryConnection)

        cb.onError(com.filetransfer.app.domain.model.ErrorCode.ERR_SYSTEM_EXCEPTION, "Mất Wi-Fi")
        assertTrue("Mất kết nối Wi-Fi cục bộ phải cho phép retry", viewModel.uiState.value.canRetryConnection)

        cb.onError(com.filetransfer.app.domain.model.ErrorCode.ERR_SYSTEM_EXCEPTION, "Phía gửi yêu cầu CMD_CANCEL")
        assertFalse("Bị hủy phiên không được phép retry", viewModel.uiState.value.canRetryConnection)
    }

    @Test
    fun testTransferStopwatch_startsOnFirstByteAndExcludesWaitPauseReconnectVerify() {
        var fakeClock = 1_000L
        viewModel.nowProvider = { fakeClock }

        viewModel.initTransferSession(
            sessionId = "sess_timing",
            fileName = "video_4gb.mp4",
            totalBytes = 10_000L,
            peerDeviceModel = "Pixel 9",
            channel = TransferChannel.DIRECT_LAN
        )
        val cb = viewModel.createTransferCallback("sess_timing", "video_4gb.mp4")

        // 25s chờ bắt tay + chờ duyệt + đọc cảnh báo -> KHÔNG được tính vào thời gian truyền
        fakeClock = 21_000L
        cb.onStateChanged(TransferEngineState.WAITING_APPROVAL)
        fakeClock = 26_000L
        cb.onStateChanged(TransferEngineState.TRANSFERRING)

        // Byte đầu tiên bắt đầu chạy ở t = 26_000ms
        cb.onProgress(1_000L, 10_000L, 1_000L)
        fakeClock = 31_000L // +5s truyền thực tế
        cb.onProgress(6_000L, 10_000L, 1_000L)

        // Tạm dừng 10s -> KHÔNG tính và tốc độ phải về 0
        cb.onStateChanged(TransferEngineState.PAUSED)
        assertEquals(0L, viewModel.uiState.value.speedBytesPerSec)
        fakeClock = 41_000L
        cb.onStateChanged(TransferEngineState.TRANSFERRING)

        // Truyền thêm 2s rồi mất mạng 15s
        fakeClock = 43_000L
        cb.onError(com.filetransfer.app.domain.model.ErrorCode.ERR_RELAY_UNAVAILABLE, "Mất kết nối")
        fakeClock = 58_000L

        // Bấm Tiếp tục nhận cùng sessionId -> giữ lại 7s tích lũy, chạy thêm 3s cuối
        val retryCb = viewModel.createTransferCallback("sess_timing", "video_4gb.mp4")
        retryCb.onProgress(8_000L, 10_000L, 1_000L)
        fakeClock = 61_000L // +3s truyền thực tế (tổng 5 + 2 + 3 = 10s)
        retryCb.onProgress(10_000L, 10_000L, 1_000L)

        // Kiểm tra SHA-256 mất 8s -> KHÔNG tính vào thời gian truyền và tốc độ về 0
        retryCb.onStateChanged(TransferEngineState.VERIFYING)
        assertEquals(0L, viewModel.uiState.value.speedBytesPerSec)
        fakeClock = 69_000L
        retryCb.onCompleted("sess_timing", "hash_ok")

        val state = viewModel.uiState.value
        assertEquals(10.0, state.activeDurationSeconds, 0.01)
        assertEquals("10 giây", state.durationText)
        assertEquals(1_000L, state.averageSpeedBytesPerSec)
    }

    @Test
    fun testOnItemProgressAndReportRetryUnavailable_updateUiState() {
        val cb = viewModel.createTransferCallback("sess_batch_ui", "3 tệp tin")
        cb.onItemProgress(2, 3, "img_02.jpg")
        assertEquals(2, viewModel.uiState.value.currentItemIndex)
        assertEquals(3, viewModel.uiState.value.totalItems)
        assertEquals("img_02.jpg", viewModel.uiState.value.currentItemName)

        viewModel.reportRetryUnavailable(
            com.filetransfer.app.domain.model.ErrorCode.ERR_SESSION_EXPIRED,
            "Mã chia sẻ đã hết hạn"
        )
        assertEquals(TransferEngineState.FAILED, viewModel.uiState.value.state)
        assertFalse(viewModel.uiState.value.canRetryConnection)
        assertEquals("Mã chia sẻ đã hết hạn", viewModel.uiState.value.errorMessage)
    }

    @Test
    fun testOnChannelChanged_updatesChannelOnLanRetry_andReconnectPreservesRetryMessage() {
        val cb = viewModel.createTransferCallback("sess_chan", "video.mp4")

        cb.onStateChanged(TransferEngineState.RECONNECTING)
        cb.onError(
            com.filetransfer.app.domain.model.ErrorCode.ERR_RELAY_UNAVAILABLE,
            "Mất kết nối tới Relay. Thử lại sau 1 giây (Lần 1/3)..."
        )
        assertEquals(TransferChannel.RELAY_E2EE, viewModel.uiState.value.channel)
        assertEquals("Mất kết nối tới Relay. Thử lại sau 1 giây (Lần 1/3)...", viewModel.uiState.value.errorMessage)

        // Khi vòng retry kế tiếp giữ trạng thái RECONNECTING, không được xóa thông báo đếm lần thử
        cb.onStateChanged(TransferEngineState.RECONNECTING)
        assertEquals(TransferEngineState.RECONNECTING, viewModel.uiState.value.state)
        assertEquals("Mất kết nối tới Relay. Thử lại sau 1 giây (Lần 1/3)...", viewModel.uiState.value.errorMessage)

        // Khi bấm Tiếp tục nhận và quay lại kết nối LAN thành công, kênh hiển thị cập nhật về DIRECT_LAN
        cb.onChannelChanged(TransferChannel.DIRECT_LAN)
        assertEquals(TransferChannel.DIRECT_LAN, viewModel.uiState.value.channel)
    }

    @Test
    fun testExhaustedRelayRetry_keepsCanRetryConnectionTrue_andInitTransferSessionResetsPriorCompletionState() {
        val cb1 = viewModel.createTransferCallback("sess_p1", "5 tệp")
        cb1.onStateChanged(TransferEngineState.RECONNECTING)
        cb1.onStateChanged(TransferEngineState.FAILED)
        cb1.onError(
            com.filetransfer.app.domain.model.ErrorCode.ERR_RELAY_UNAVAILABLE,
            "ERR_RELAY_UNAVAILABLE: Không thể nhận từ Relay sau 5 lần thử lại"
        )
        assertEquals(TransferEngineState.FAILED, viewModel.uiState.value.state)
        assertTrue("Hết retry vẫn phải hiện nút Tiếp tục nhận", viewModel.uiState.value.canRetryConnection)

        // Kể cả trường hợp onError đến ngay khi vẫn đang ở RECONNECTING với thông báo kết thúc retry
        cb1.onStateChanged(TransferEngineState.RECONNECTING)
        cb1.onError(
            com.filetransfer.app.domain.model.ErrorCode.ERR_RELAY_UNAVAILABLE,
            "ERR_RELAY_UNAVAILABLE: Không thể nhận từ Relay sau 5 lần thử lại"
        )
        assertEquals(TransferEngineState.FAILED, viewModel.uiState.value.state)
        assertTrue(viewModel.uiState.value.canRetryConnection)

        // Hoàn tất phiên 1 dạng batch + có trạng thái export
        val batchDir = java.io.File.createTempFile("p1_batch", "").apply {
            delete()
            mkdirs()
        }
        java.io.File(batchDir, "photo.jpg").writeText("img")
        viewModel.onTransferFinished(batchDir)
        assertTrue(viewModel.uiState.value.isDirectoryOrBatch)
        assertFalse(viewModel.uiState.value.receivedFileList.isEmpty())

        // Bắt đầu Phiên 2 -> toàn bộ state kết thúc Phiên 1 phải được reset sạch
        viewModel.initTransferSession(
            sessionId = "sess_p2",
            fileName = "single.jpg",
            totalBytes = 1024L,
            peerDeviceModel = "Pixel",
            channel = TransferChannel.DIRECT_LAN
        )
        val p2 = viewModel.uiState.value
        assertEquals("sess_p2", p2.sessionId)
        assertFalse(p2.isDirectoryOrBatch)
        assertTrue(p2.receivedFileList.isEmpty())
        assertNull(p2.completedFilePath)
        assertNull(p2.exportFeedbackMessage)
        assertEquals(FileStorageState.SANDBOX_ONLY, p2.singleFileStorageState)
        batchDir.deleteRecursively()
    }

    @Test
    fun testPauseBySenderLocksResume_andLocalNetworkOfflineUpdatesState() {
        val monitorState = kotlinx.coroutines.flow.MutableStateFlow(
            com.filetransfer.app.core.platform.network.NetworkState(
                type = NetworkType.WIFI_SAME_LAN,
                isConnected = true
            )
        )
        val testMonitor = object : INetworkMonitor {
            override val networkState = monitorState
            override fun startMonitoring() {}
            override fun stopMonitoring() {}
            override fun getCurrentNetworkState() = monitorState.value
            override fun getCurrentNetworkType() = monitorState.value.type
            override fun isOnline() = monitorState.value.isConnected
        }
        val coordinator = com.filetransfer.app.core.transfer.TransferCoordinator(
            lanEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine(),
            relayEngine = com.filetransfer.app.core.transfer.relay.RelayClientEngine(),
            networkMonitor = testMonitor,
            transferRepository = com.filetransfer.app.data.repository.TransferRepositoryImpl(
                com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao(),
                com.filetransfer.app.data.local.db.dao.InMemorySessionReceiverDao()
            ),
            ioDispatcher = Dispatchers.Unconfined
        )
        val useCase = com.filetransfer.app.domain.usecase.transfer.ControlSessionUseCase(
            coordinator,
            com.filetransfer.app.data.repository.TransferRepositoryImpl(
                com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao(),
                com.filetransfer.app.data.local.db.dao.InMemorySessionReceiverDao()
            )
        )
        val vm = TransferViewModel(
            controlSessionUseCase = useCase,
            transferCoordinator = coordinator,
            customScope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined),
            networkMonitor = testMonitor
        )

        val cb = vm.createTransferCallback("sess_lock", "demo.mp4")
        cb.onStateChanged(TransferEngineState.PAUSED)
        cb.onPauseOriginChanged(true)
        assertTrue(vm.uiState.value.isPausedBySender)

        // Khi người gửi khóa tạm dừng, resumeTransfer() phía nhận không được mở khóa sang TRANSFERRING
        vm.resumeTransfer("sess_lock")
        assertEquals(TransferEngineState.PAUSED, vm.uiState.value.state)
        assertTrue(vm.uiState.value.isPausedBySender)

        // Khi người gửi mở khóa, trạng thái trở lại hợp lệ
        cb.onPauseOriginChanged(false)
        cb.onStateChanged(TransferEngineState.TRANSFERRING)
        assertFalse(vm.uiState.value.isPausedBySender)
        assertEquals(TransferEngineState.TRANSFERRING, vm.uiState.value.state)

        // Mạng máy nhận mất -> isLocalNetworkOffline = true -> có lại -> false
        monitorState.value = com.filetransfer.app.core.platform.network.NetworkState(
            type = NetworkType.DISCONNECTED,
            isConnected = false
        )
        assertTrue(vm.uiState.value.isLocalNetworkOffline)
        monitorState.value = com.filetransfer.app.core.platform.network.NetworkState(
            type = NetworkType.WIFI_SAME_LAN,
            isConnected = true
        )
        assertFalse(vm.uiState.value.isLocalNetworkOffline)
    }
}
