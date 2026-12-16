package com.filetransfer.app.presentation.viewmodel

import com.filetransfer.app.core.platform.device.DeviceIdentityManager
import com.filetransfer.app.data.local.db.dao.InMemoryAuditLogDao
import com.filetransfer.app.data.local.db.dao.InMemorySessionReceiverDao
import com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao
import com.filetransfer.app.data.repository.AuditRepositoryImpl
import com.filetransfer.app.data.repository.TransferRepositoryImpl
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.usecase.transfer.CancelTransferSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.CreateSenderSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.ManageApprovalModeUseCase
import com.filetransfer.app.domain.usecase.transfer.StopSharingSessionUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class SenderViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var transferRepository: TransferRepositoryImpl
    private lateinit var auditRepository: AuditRepositoryImpl
    private lateinit var deviceIdentityManager: DeviceIdentityManager

    private lateinit var createSenderSessionUseCase: CreateSenderSessionUseCase
    private lateinit var manageApprovalModeUseCase: ManageApprovalModeUseCase
    private lateinit var cancelTransferSessionUseCase: CancelTransferSessionUseCase

    private lateinit var viewModel: SenderViewModel

    @Before
    fun setUp() {
        val sessionDao = InMemoryTransferSessionDao()
        val auditDao = InMemoryAuditLogDao()
        transferRepository = TransferRepositoryImpl(sessionDao)
        auditRepository = AuditRepositoryImpl(auditDao)

        deviceIdentityManager = DeviceIdentityManager()
        deviceIdentityManager.setOverrideProfile(
            DeviceProfile(
                manufacturer = "Xiaomi",
                model = "Redmi Turbo 4 Pro",
                fingerprint = "fp_turbo4"
            )
        )

        createSenderSessionUseCase = CreateSenderSessionUseCase(
            transferRepository = transferRepository,
            deviceIdentityManager = deviceIdentityManager,
            auditRepository = auditRepository
        )
        manageApprovalModeUseCase = ManageApprovalModeUseCase(
            transferRepository = transferRepository,
            auditRepository = auditRepository
        )
        cancelTransferSessionUseCase = CancelTransferSessionUseCase(
            transferRepository = transferRepository,
            auditRepository = auditRepository
        )

        viewModel = SenderViewModel(
            createSenderSessionUseCase = createSenderSessionUseCase,
            manageApprovalModeUseCase = manageApprovalModeUseCase,
            cancelTransferSessionUseCase = cancelTransferSessionUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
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
    fun testOnFilesSelected_calculatesTotalBytes() {
        val file1 = createSampleFile("file1.dat", 1024)
        val file2 = createSampleFile("file2.dat", 2048)

        viewModel.onFilesSelected(listOf(file1, file2))

        val state = viewModel.uiState.value
        assertEquals(2, state.selectedFiles.size)
        assertEquals(3072L, state.totalBytes)
        assertNull(state.errorMessage)
    }

    @Test
    fun testRemoveSelectedFile_updatesListAndTotalBytes() {
        val file1 = createSampleFile("doc1.txt", 1000)
        val file2 = createSampleFile("doc2.txt", 2000)

        viewModel.onFilesSelected(listOf(file1, file2))
        assertEquals(3000L, viewModel.uiState.value.totalBytes)

        viewModel.removeSelectedFile(file1)

        val state = viewModel.uiState.value
        assertEquals(1, state.selectedFiles.size)
        assertEquals("doc2.txt", state.selectedFiles[0].name)
        assertEquals(2000L, state.totalBytes)
    }

    @Test
    fun testClearSelectedFiles_clearsAll() {
        val file = createSampleFile("test.bin", 512)
        viewModel.onFilesSelected(listOf(file))
        assertEquals(1, viewModel.uiState.value.selectedFiles.size)

        viewModel.clearSelectedFiles()

        val state = viewModel.uiState.value
        assertTrue(state.selectedFiles.isEmpty())
        assertEquals(0L, state.totalBytes)
    }

    @Test
    fun testSetApprovalMode_updatesState() {
        assertEquals(ApprovalMode.MANUAL_APPROVAL, viewModel.uiState.value.approvalMode)

        viewModel.setApprovalMode(ApprovalMode.AUTO_ACCEPT)
        assertEquals(ApprovalMode.AUTO_ACCEPT, viewModel.uiState.value.approvalMode)

        viewModel.setApprovalMode(ApprovalMode.MANUAL_APPROVAL)
        assertEquals(ApprovalMode.MANUAL_APPROVAL, viewModel.uiState.value.approvalMode)
    }

    @Test
    fun testStartSharingSession_emptyList_setsErrorMessage() {
        viewModel.clearSelectedFiles()
        viewModel.startSharingSession()

        val state = viewModel.uiState.value
        assertFalse(state.isSharing)
        assertNotNull(state.errorMessage)
    }

    @Test
    fun testStartSharingSession_success_createsSessionAndQrPayload() = runBlocking {
        val file = createSampleFile("presentation.pdf", 4096)
        viewModel.onFilesSelected(listOf(file))

        var createdSessionId: String? = null
        val job = viewModel.startSharingSession(
            senderIp = "192.168.1.15",
            senderPort = 8889,
            onSessionCreated = { sessionId ->
                createdSessionId = sessionId
            }
        )
        job.join()

        val state = viewModel.uiState.value
        assertTrue(state.isSharing)
        assertTrue(state.sessionId.isNotBlank())
        assertEquals(state.sessionId, createdSessionId)
        assertNotNull(state.qrPayload)
        assertEquals("192.168.1.15", state.qrPayload?.senderIp)
        assertEquals(8889, state.qrPayload?.senderPort)
        assertNull(state.errorMessage)
    }

    @Test
    fun testDeviceConnectionRequested_manualMode_setsPendingApprovalDevice() {
        viewModel.setApprovalMode(ApprovalMode.MANUAL_APPROVAL)
        val incomingDevice = DeviceProfile(
            manufacturer = "Samsung",
            model = "Galaxy S23",
            fingerprint = "fp_samsung_s23"
        )

        viewModel.onDeviceConnectionRequested(incomingDevice)

        val state = viewModel.uiState.value
        assertNotNull(state.pendingApprovalDevice)
        assertEquals("Galaxy S23", state.pendingApprovalDevice?.model)
        assertTrue(state.connectedDevices.isEmpty())
    }

    @Test
    fun testDeviceConnectionRequested_autoMode_automaticallyAcceptsDevice() {
        viewModel.setApprovalMode(ApprovalMode.AUTO_ACCEPT)
        val incomingDevice = DeviceProfile(
            manufacturer = "Google",
            model = "Pixel 8 Pro",
            fingerprint = "fp_pixel8"
        )

        viewModel.onDeviceConnectionRequested(incomingDevice)

        val state = viewModel.uiState.value
        assertNull(state.pendingApprovalDevice)
        assertEquals(1, state.connectedDevices.size)
        assertEquals("Pixel 8 Pro", state.connectedDevices[0].model)
    }

    @Test
    fun testApprovePendingDevice_accepted_addsToConnectedList() {
        viewModel.setApprovalMode(ApprovalMode.MANUAL_APPROVAL)
        val device = DeviceProfile(
            manufacturer = "Sony",
            model = "Xperia 1 VI",
            fingerprint = "fp_xperia"
        )
        viewModel.onDeviceConnectionRequested(device)
        assertNotNull(viewModel.uiState.value.pendingApprovalDevice)

        // Approve
        viewModel.approvePendingDevice(device, accept = true)

        val state = viewModel.uiState.value
        assertNull(state.pendingApprovalDevice)
        assertEquals(1, state.connectedDevices.size)
        assertEquals("Xperia 1 VI", state.connectedDevices[0].model)
    }

    @Test
    fun testApprovePendingDevice_rejected_doesNotAddToList() {
        viewModel.setApprovalMode(ApprovalMode.MANUAL_APPROVAL)
        val device = DeviceProfile(
            manufacturer = "Unknown",
            model = "Malicious Device",
            fingerprint = "fp_bad"
        )
        viewModel.onDeviceConnectionRequested(device)

        // Reject
        viewModel.approvePendingDevice(device, accept = false)

        val state = viewModel.uiState.value
        assertNull(state.pendingApprovalDevice)
        assertTrue(state.connectedDevices.isEmpty())
    }

    @Test
    fun testApprovalCache_clearedOnStopSharingSession() = runBlocking {
        viewModel.setApprovalMode(ApprovalMode.MANUAL_APPROVAL)
        val device = DeviceProfile(
            manufacturer = "Xiaomi",
            model = "Redmi Turbo 4 Pro",
            fingerprint = "fp_turbo_4"
        )
        viewModel.onDeviceConnectionRequested(device)
        viewModel.approvePendingDevice(device, accept = true)
        assertEquals(1, viewModel.uiState.value.connectedDevices.size)

        viewModel.stopSharingSession().join()
        assertTrue(viewModel.uiState.value.connectedDevices.isEmpty())
    }

    @Test
    fun testStopSharingSession_cleansUpState() = runBlocking {
        val file = createSampleFile("temp.bin", 1024)
        viewModel.onFilesSelected(listOf(file))
        viewModel.startSharingSession().join()
        assertTrue(viewModel.uiState.value.isSharing)

        var stoppedCalled = false
        viewModel.stopSharingSession { stoppedCalled = true }.join()

        val state = viewModel.uiState.value
        assertFalse(state.isSharing)
        assertEquals("", state.sessionId)
        assertNull(state.qrPayload)
        assertNull(state.pendingApprovalDevice)
        assertTrue(state.connectedDevices.isEmpty())
        assertTrue(stoppedCalled)
    }

    private class FakeBiometricAuthManager(var canAuth: Boolean = false) : com.filetransfer.app.core.security.biometric.IBiometricAuthManager {
        override fun canAuthenticate(): Boolean = canAuth
        override fun authenticate(
            activity: androidx.fragment.app.FragmentActivity,
            title: String,
            subtitle: String,
            negativeButtonText: String,
            allowDeviceCredential: Boolean,
            onSuccess: () -> Unit,
            onError: (errorCode: Int, errString: String) -> Unit,
            onFailed: () -> Unit
        ) {
            if (canAuth) onSuccess() else onError(0x401, "No hardware")
        }
    }

    @Test
    fun testStartSharingSession_whenBiometricNotAvailable_proceedsGracefullyWithoutBlocking() = runBlocking {
        val fakeBio = FakeBiometricAuthManager(canAuth = false)
        val authUseCase = com.filetransfer.app.domain.usecase.platform.AuthenticateBiometricUseCase(fakeBio)
        val vm = SenderViewModel(
            createSenderSessionUseCase = createSenderSessionUseCase,
            manageApprovalModeUseCase = manageApprovalModeUseCase,
            cancelTransferSessionUseCase = cancelTransferSessionUseCase,
            authenticateBiometricUseCase = authUseCase,
            biometricAuthManager = fakeBio,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val file = createSampleFile("data.bin", 1024)
        vm.onFilesSelected(listOf(file))
        vm.startSharingSession().join()

        val state = vm.uiState.value
        assertTrue("Phiên phát phải khởi tạo thành công khi máy không có sinh trắc học", state.isSharing)
        assertNull("Không được văng lỗi 0x401 chặn luồng gửi", state.errorMessage)
    }

    @Test
    fun testNetworkConfig_formatRelayUrl_handlesAllInputVariants() {
        val nc = com.filetransfer.app.core.platform.network.NetworkConfig
        assertEquals("ws://192.168.2.10:8080/v1/stream", nc.formatRelayUrl("192.168.2.10"))
        assertEquals("ws://192.168.2.10:9000/v1/stream", nc.formatRelayUrl("192.168.2.10:9000"))
        assertEquals("wss://abc.trycloudflare.com/v1/stream", nc.formatRelayUrl("https://abc.trycloudflare.com"))
        assertEquals("wss://relay.example.com/v1/stream", nc.formatRelayUrl("wss://relay.example.com/v1/stream"))
        assertEquals("wss://relay.example.com/v1/stream", nc.formatRelayUrl("relay.example.com"))
    }

    @Test
    fun testStartSharingSession_whenRelayUnreachable_fallsBackToDirectLanWithEmptyRelayUrl() = runBlocking {
        com.filetransfer.app.core.platform.network.NetworkConfig.configuredRelayHost = "127.0.0.1:1"
        try {
            val relayEngine = com.filetransfer.app.core.transfer.relay.RelayClientEngine()
            val vm = SenderViewModel(
                createSenderSessionUseCase = createSenderSessionUseCase,
                manageApprovalModeUseCase = manageApprovalModeUseCase,
                cancelTransferSessionUseCase = cancelTransferSessionUseCase,
                relayEngine = relayEngine,
                customScope = CoroutineScope(Dispatchers.Unconfined)
            )
            val file = createSampleFile("offline_fallback.bin", 1024)
            vm.onFilesSelected(listOf(file))
            vm.startSharingSession(senderIp = "192.168.2.20", senderPort = 8889).join()

            val state = vm.uiState.value
            assertTrue("Phiên vẫn phải khởi tạo ở chế độ LAN khi Relay không khả dụng", state.isSharing)
            assertFalse("isPreparingSession phải tắt sau khi hoàn tất", state.isPreparingSession)
            assertFalse("isRelayAvailable phải là false khi không kết nối được Relay", state.isRelayAvailable)
            assertEquals("", state.qrPayload?.relayUrl)
            assertEquals(com.filetransfer.app.domain.model.TransferChannel.DIRECT_LAN, state.qrPayload?.channel)
            vm.stopSharingSession().join()
        } finally {
            com.filetransfer.app.core.platform.network.NetworkConfig.configuredRelayHost = ""
        }
    }

    @Test
    fun testMaxSessionReceivers_updatingWhileSharing_doesNotAffectActiveSession_butAppliesToNewSession() = runBlocking {
        val fakePrefs = object : com.filetransfer.app.core.platform.preference.IAppPreferencesManager {
            private val _themeMode = kotlinx.coroutines.flow.MutableStateFlow(com.filetransfer.app.core.platform.preference.ThemeMode.SYSTEM)
            override val themeMode = _themeMode
            private val _requireBio = kotlinx.coroutines.flow.MutableStateFlow(false)
            override val requireBiometricForOpen = _requireBio
            private val _receivers = kotlinx.coroutines.flow.MutableStateFlow(2)
            override val maxSessionReceivers = _receivers
            private val _screenshots = kotlinx.coroutines.flow.MutableStateFlow(false)
            override val allowScreenshots = _screenshots
            override fun setThemeMode(mode: com.filetransfer.app.core.platform.preference.ThemeMode) { _themeMode.value = mode }
            override fun setRequireBiometricForOpen(required: Boolean) { _requireBio.value = required }
            override fun setMaxSessionReceivers(count: Int) { _receivers.value = count }
            override fun setAllowScreenshots(allow: Boolean) { _screenshots.value = allow }
        }

        val vm = SenderViewModel(
            createSenderSessionUseCase = createSenderSessionUseCase,
            manageApprovalModeUseCase = manageApprovalModeUseCase,
            cancelTransferSessionUseCase = cancelTransferSessionUseCase,
            preferencesManager = fakePrefs,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        assertEquals(2, vm.uiState.value.defaultMaxReceivers)
        assertEquals(2, vm.uiState.value.maxReceivers)

        val file = createSampleFile("test.bin", 1024)
        vm.onFilesSelected(listOf(file))
        vm.startSharingSession(senderIp = "192.168.1.10", senderPort = 8889).join()

        assertTrue(vm.uiState.value.isSharing)
        assertEquals(2, vm.uiState.value.maxReceivers)

        fakePrefs.setMaxSessionReceivers(5)

        assertEquals(5, vm.uiState.value.defaultMaxReceivers)
        assertEquals(2, vm.uiState.value.maxReceivers)

        vm.stopSharingSession().join()
        assertFalse(vm.uiState.value.isSharing)
        assertEquals(5, vm.uiState.value.maxReceivers)

        vm.onFilesSelected(listOf(file))
        vm.startSharingSession(senderIp = "192.168.1.10", senderPort = 8889).join()
        assertTrue(vm.uiState.value.isSharing)
        assertEquals(5, vm.uiState.value.maxReceivers)
        vm.stopSharingSession().join()
    }

    @Test
    fun testStopSharingSession_whenReceiverCompleted_evaluatesPartiallyCompletedOutcome() = runBlocking {
        val receiverDao = InMemorySessionReceiverDao()
        val customRepo = TransferRepositoryImpl(InMemoryTransferSessionDao(), receiverDao)
        val createUseCase = CreateSenderSessionUseCase(
            transferRepository = customRepo,
            deviceIdentityManager = deviceIdentityManager,
            auditRepository = auditRepository
        )
        val stopUseCase = StopSharingSessionUseCase(customRepo, auditRepository)

        val vm = SenderViewModel(
            createSenderSessionUseCase = createUseCase,
            manageApprovalModeUseCase = manageApprovalModeUseCase,
            cancelTransferSessionUseCase = cancelTransferSessionUseCase,
            stopSharingSessionUseCase = stopUseCase,
            transferRepository = customRepo,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val file = createSampleFile("multicast.bin", 1024)
        vm.onFilesSelected(listOf(file))
        vm.startSharingSession(senderIp = "192.168.1.10", senderPort = 8889).join()

        val sId = vm.uiState.value.sessionId
        assertTrue(sId.isNotBlank())

        val p1 = DeviceProfile(manufacturer = "Google", model = "Pixel 8", fingerprint = "fp_p8")
        vm.onDeviceConnectionRequested(p1)
        vm.onReceiverCompleted(p1)

        vm.stopSharingSession().join()

        val savedSession = customRepo.getSessionById(sId)
        assertEquals(SessionStatus.PARTIALLY_COMPLETED, savedSession?.status)
    }

    @Test
    fun testOnDeviceConnectionRequested_doesNotReTriggerPendingApproval() = runBlocking {
        val vm = SenderViewModel(
            createSenderSessionUseCase = createSenderSessionUseCase,
            manageApprovalModeUseCase = manageApprovalModeUseCase,
            cancelTransferSessionUseCase = cancelTransferSessionUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )
        vm.onFilesSelected(listOf(createSampleFile("sample.bin", 512)))
        vm.startSharingSession().join()

        val peer = DeviceProfile(manufacturer = "Samsung", model = "S23", fingerprint = "fp_s23")
        // Lần 1: Thiết bị xin kết nối -> Hiển thị hộp thoại phê duyệt
        vm.onDeviceConnectionRequested(peer)
        assertNotNull("Lần đầu kết nối ở MANUAL mode phải hiện pendingApprovalDevice", vm.uiState.value.pendingApprovalDevice)

        // Người dùng bấm chấp nhận
        vm.approvePendingDevice(peer, accept = true)
        assertNull("Sau khi duyệt, pendingApprovalDevice phải là null", vm.uiState.value.pendingApprovalDevice)

        // LanTransferEngine kích hoạt onPeerConnected (hoặc khi thiết bị Reconnect quét lại QR):
        vm.onDeviceConnectionRequested(peer)

        // KHÔNG ĐƯỢC PHÉP kích hoạt lại pendingApprovalDevice (Chấm dứt lỗi bấm 2 lần và lỗi Reconnect)
        val state = vm.uiState.value
        assertNull("Tuyệt đối không được gán pendingApprovalDevice làm hiện dialog lần 2", state.pendingApprovalDevice)
        assertTrue(state.connectedDevices.any { it.fingerprint == "fp_s23" })
        assertTrue(state.receiverProgressMap.containsKey("fp_s23"))
    }

    @Test
    fun testNetworkConfig_isUsableLanAdvertisedHost_rejectsEmulatorNatAndLinkLocal() {
        val nc = com.filetransfer.app.core.platform.network.NetworkConfig
        assertFalse(nc.isUsableLanAdvertisedHost(""))
        assertFalse(nc.isUsableLanAdvertisedHost("localhost"))
        assertFalse(nc.isUsableLanAdvertisedHost("127.0.0.1"))
        assertFalse(nc.isUsableLanAdvertisedHost("10.0.2.2"))
        assertFalse(nc.isUsableLanAdvertisedHost("10.0.2.15"))
        assertFalse(nc.isUsableLanAdvertisedHost("10.0.2.16"))
        assertFalse(nc.isUsableLanAdvertisedHost("169.254.10.20"))
        assertTrue(nc.isUsableLanAdvertisedHost("192.168.1.20"))
    }

    @Test
    fun testStartSharingSession_whenLanBindFails_marksSessionFailedAndCleansBatchDir() = runBlocking {
        val occupiedPortSocket = java.net.ServerSocket(0)
        try {
            val lanEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine()
            val vm = SenderViewModel(
                createSenderSessionUseCase = createSenderSessionUseCase,
                manageApprovalModeUseCase = manageApprovalModeUseCase,
                cancelTransferSessionUseCase = cancelTransferSessionUseCase,
                lanEngine = lanEngine,
                transferRepository = transferRepository,
                customScope = CoroutineScope(Dispatchers.Unconfined)
            )

            val f1 = createSampleFile("part1.bin", 256)
            val f2 = createSampleFile("part2.bin", 256)
            vm.onFilesSelected(listOf(f1, f2))

            vm.startSharingSession(
                senderIp = "192.168.1.10",
                senderPort = occupiedPortSocket.localPort
            ).join()

            val state = vm.uiState.value
            assertFalse("Phải tắt isPreparingSession khi bind thất bại", state.isPreparingSession)
            assertFalse("Không được bật isSharing khi bind thất bại", state.isSharing)
            assertTrue("Phải báo lỗi bind thất bại", !state.errorMessage.isNullOrBlank() || state.errorResId != null)

            val batchDirs = tempFolder.root.listFiles()?.filter { it.isDirectory && it.name.startsWith("batch_") }.orEmpty()
            assertTrue("Phải dọn sạch thư mục batch_ tạm khi khởi động thất bại", batchDirs.isEmpty())
        } finally {
            occupiedPortSocket.close()
        }
    }

    @Test
    fun testStartSharingSession_whenRelayUnreachableOnValidLan_startsLanWithoutError() = runBlocking {
        com.filetransfer.app.core.platform.network.NetworkConfig.configuredRelayHost = "127.0.0.1:1"
        try {
            val port = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
            val vm = SenderViewModel(
                createSenderSessionUseCase = createSenderSessionUseCase,
                manageApprovalModeUseCase = manageApprovalModeUseCase,
                cancelTransferSessionUseCase = cancelTransferSessionUseCase,
                lanEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine(),
                relayEngine = com.filetransfer.app.core.transfer.relay.RelayClientEngine(),
                customScope = CoroutineScope(Dispatchers.Unconfined)
            )
            val file = createSampleFile("lan_no_relay.bin", 1024)
            vm.onFilesSelected(listOf(file))
            vm.startSharingSession(senderIp = "192.168.1.50", senderPort = port).join()

            val state = vm.uiState.value
            assertTrue("Phải khởi tạo phiên LAN thành công ngay cả khi Relay chưa bật", state.isSharing)
            assertNull("Không được báo lỗi khi LAN khả dụng và Relay tắt", state.errorMessage)
            assertNull("Không được gán errorResId khi LAN khả dụng và Relay tắt", state.errorResId)
            assertEquals(com.filetransfer.app.domain.model.TransferChannel.DIRECT_LAN, state.qrPayload?.channel)
            assertEquals("", state.qrPayload?.relayUrl)
            vm.stopSharingSession().join()
        } finally {
            com.filetransfer.app.core.platform.network.NetworkConfig.configuredRelayHost = ""
        }
    }

    @Test
    fun testStartSharingSession_whenCellularAndRelayUnavailable_doesNotShowBindError() = runBlocking {
        val cellularMonitor = object : com.filetransfer.app.core.platform.network.INetworkMonitor {
            private val _state = kotlinx.coroutines.flow.MutableStateFlow(
                com.filetransfer.app.core.platform.network.NetworkState(
                    type = com.filetransfer.app.core.platform.network.NetworkType.CELLULAR,
                    isConnected = true,
                    isMetered = true,
                    hasInternetCapability = true
                )
            )
            override val networkState = _state
            override fun getCurrentNetworkType() = _state.value.type
            override fun getCurrentNetworkState() = _state.value
            override fun isOnline() = true
            override fun startMonitoring() {}
            override fun stopMonitoring() {}
        }
        com.filetransfer.app.core.platform.network.NetworkConfig.configuredRelayHost = "127.0.0.1:1"
        try {
            val vm = SenderViewModel(
                createSenderSessionUseCase = createSenderSessionUseCase,
                manageApprovalModeUseCase = manageApprovalModeUseCase,
                cancelTransferSessionUseCase = cancelTransferSessionUseCase,
                lanEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine(),
                relayEngine = com.filetransfer.app.core.transfer.relay.RelayClientEngine(),
                networkMonitor = cellularMonitor,
                customScope = CoroutineScope(Dispatchers.Unconfined)
            )
            val file = createSampleFile("cellular_no_relay.bin", 512)
            vm.onFilesSelected(listOf(file))
            vm.startSharingSession(senderIp = "169.254.1.1").join()

            val state = vm.uiState.value
            assertFalse(state.isSharing)
            assertNull("Không được gán err_0x203_bind_error khi chỉ thiếu Wi-Fi/Relay", state.errorResId)
            assertNotNull(state.errorMessage)
            assertTrue(
                "Thông báo phải phân biệt mạng di động / Wi-Fi / Relay: ${state.errorMessage}",
                state.errorMessage!!.contains("mạng di động", ignoreCase = true) ||
                    state.errorMessage!!.contains("máy ảo", ignoreCase = true)
            )
        } finally {
            com.filetransfer.app.core.platform.network.NetworkConfig.configuredRelayHost = ""
        }
    }

    @Test
    fun testStartSharingSession_propagatesConfiguredMaxReceiversToRepository() = runBlocking {
        val fakePrefs = object : com.filetransfer.app.core.platform.preference.IAppPreferencesManager {
            override val themeMode = kotlinx.coroutines.flow.MutableStateFlow(com.filetransfer.app.core.platform.preference.ThemeMode.SYSTEM)
            override val requireBiometricForOpen = kotlinx.coroutines.flow.MutableStateFlow(false)
            override val maxSessionReceivers = kotlinx.coroutines.flow.MutableStateFlow(3)
            override val allowScreenshots = kotlinx.coroutines.flow.MutableStateFlow(false)
            override fun setThemeMode(mode: com.filetransfer.app.core.platform.preference.ThemeMode) {}
            override fun setRequireBiometricForOpen(required: Boolean) {}
            override fun setMaxSessionReceivers(count: Int) {}
            override fun setAllowScreenshots(allow: Boolean) {}
        }

        val vm = SenderViewModel(
            createSenderSessionUseCase = createSenderSessionUseCase,
            manageApprovalModeUseCase = manageApprovalModeUseCase,
            cancelTransferSessionUseCase = cancelTransferSessionUseCase,
            preferencesManager = fakePrefs,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )
        val file = createSampleFile("limit3.bin", 512)
        vm.onFilesSelected(listOf(file))
        vm.startSharingSession(senderIp = "192.168.1.30", senderPort = 8889).join()

        val saved = transferRepository.getSessionById(vm.uiState.value.sessionId)
        assertEquals(3, saved?.maxReceivers)
        vm.stopSharingSession().join()
    }

    @Test
    fun testStartSharingSession_multiFileZeroDiskStaging_doesNotCreateBatchCopyOrRelayZip() = runBlocking {
        val f1 = createSampleFile("video_part.mp4", 4096)
        val f2 = createSampleFile("img1.jpg", 1024)
        val f3 = createSampleFile("img2.png", 2048)

        com.filetransfer.app.core.platform.network.NetworkConfig.configuredRelayHost = "127.0.0.1:1"
        try {
            val port = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
            val vm = SenderViewModel(
                createSenderSessionUseCase = createSenderSessionUseCase,
                manageApprovalModeUseCase = manageApprovalModeUseCase,
                cancelTransferSessionUseCase = cancelTransferSessionUseCase,
                lanEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine(),
                relayEngine = com.filetransfer.app.core.transfer.relay.RelayClientEngine(),
                customScope = CoroutineScope(Dispatchers.Unconfined)
            )
            vm.onFilesSelected(listOf(f1, f2, f3))
            vm.startSharingSession(senderIp = "192.168.1.40", senderPort = port).join()

            val state = vm.uiState.value
            assertTrue(state.isSharing)
            assertEquals(3, state.selectedSources.size)
            assertEquals(7168L, state.totalBytes)
            assertNull(state.preparingStatusText)

            val batchDirs = tempFolder.root.listFiles()?.filter { it.name.startsWith("batch_") || it.name.endsWith("_relay.zip") }.orEmpty()
            assertTrue("Zero-Disk Staging không được tạo thư mục batch_ hoặc *_relay.zip trên đĩa", batchDirs.isEmpty())
            vm.stopSharingSession().join()
        } finally {
            com.filetransfer.app.core.platform.network.NetworkConfig.configuredRelayHost = ""
        }
    }

    @Test
    fun testReceiverStateChanged_togglePauseResume_andDisconnectVsSecurityClassification() = runBlocking {
        val vm = SenderViewModel(
            createSenderSessionUseCase = createSenderSessionUseCase,
            manageApprovalModeUseCase = manageApprovalModeUseCase,
            cancelTransferSessionUseCase = cancelTransferSessionUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )
        val file = createSampleFile("demo_4gb_sim.mp4", 4096)
        vm.onFilesSelected(listOf(file))
        vm.startSharingSession(senderIp = "192.168.1.50", senderPort = 8889).join()

        val p1 = DeviceProfile("Google", "Pixel 9", "fp_pixel9")
        vm.onDeviceConnectionRequested(p1)
        vm.onReceiverProgress(p1, 2048L, 4096L, 1024L)
        assertEquals(ReceiverTransferStatus.TRANSFERRING, vm.uiState.value.receiverProgressMap[p1.fingerprint]?.status)

        vm.onReceiverStateChanged(p1, com.filetransfer.app.core.transfer.TransferEngineState.PAUSED)
        assertEquals(ReceiverTransferStatus.PAUSED, vm.uiState.value.receiverProgressMap[p1.fingerprint]?.status)
        assertEquals(0L, vm.uiState.value.receiverProgressMap[p1.fingerprint]?.speedBytesPerSec)
        assertFalse("Máy nhận tự pause không được đánh dấu isPausedBySender = true", vm.uiState.value.isPausedBySender)
        assertTrue("Máy nhận tự pause phải đánh dấu isPausedByReceiver = true", vm.uiState.value.receiverProgressMap[p1.fingerprint]?.isPausedByReceiver == true)

        // Máy gửi bấm Tạm dừng toàn phiên -> khóa toàn bộ, giữ cờ tự pause của p1
        vm.togglePauseResume()
        assertTrue(vm.uiState.value.isPausedBySender)
        assertEquals(ReceiverTransferStatus.PAUSED, vm.uiState.value.receiverProgressMap[p1.fingerprint]?.status)

        // Máy gửi bấm Tiếp tục toàn phiên -> p1 vẫn giữ PAUSED vì tự pause trước đó
        vm.togglePauseResume()
        assertFalse(vm.uiState.value.isPausedBySender)
        assertEquals(ReceiverTransferStatus.PAUSED, vm.uiState.value.receiverProgressMap[p1.fingerprint]?.status)
        assertTrue(vm.uiState.value.receiverProgressMap[p1.fingerprint]?.isPausedByReceiver == true)

        // Khi p1 tự chạy lại rồi máy gửi mới pause/resume -> p1 chuyển PAUSED rồi TRANSFERRING đúng chuẩn
        vm.onReceiverStateChanged(p1, com.filetransfer.app.core.transfer.TransferEngineState.TRANSFERRING)
        assertEquals(ReceiverTransferStatus.TRANSFERRING, vm.uiState.value.receiverProgressMap[p1.fingerprint]?.status)
        vm.togglePauseResume()
        assertTrue(vm.uiState.value.isPausedBySender)
        assertEquals(ReceiverTransferStatus.PAUSED, vm.uiState.value.receiverProgressMap[p1.fingerprint]?.status)
        vm.togglePauseResume()
        assertFalse(vm.uiState.value.isPausedBySender)
        assertEquals(ReceiverTransferStatus.TRANSFERRING, vm.uiState.value.receiverProgressMap[p1.fingerprint]?.status)

        vm.onReceiverStateChanged(p1, com.filetransfer.app.core.transfer.TransferEngineState.VERIFYING)
        assertEquals(ReceiverTransferStatus.VERIFYING, vm.uiState.value.receiverProgressMap[p1.fingerprint]?.status)

        vm.onReceiverFailed(p1, java.io.IOException("Socket closed"))
        val p1Info = vm.uiState.value.receiverProgressMap[p1.fingerprint]
        assertEquals(ReceiverTransferStatus.FAILED, p1Info?.status)
        assertTrue("Đứt kết nối mạng phải đánh dấu isRetryableDisconnect = true", p1Info?.isRetryableDisconnect == true)

        val p2 = DeviceProfile("Samsung", "S24", "fp_s24")
        vm.onDeviceConnectionRequested(p2)
        vm.onReceiverFailed(p2, com.filetransfer.app.domain.model.DomainError.DeviceRejected)
        val p2Info = vm.uiState.value.receiverProgressMap[p2.fingerprint]
        assertEquals(ReceiverTransferStatus.FAILED, p2Info?.status)
        assertFalse("Từ chối thiết bị không được đánh dấu isRetryableDisconnect", p2Info?.isRetryableDisconnect == true)

        vm.stopSharingSession().join()
    }

    @Test
    fun testTrustedDevice_autoApprovedAcrossNewSessions_andUntrustPromptsAgain() = runBlocking {
        val trustedRepo = com.filetransfer.app.domain.usecase.device.FakeTrustedDeviceRepository()
        val manageTrustedUseCase = com.filetransfer.app.domain.usecase.device.ManageTrustedDevicesUseCase(
            trustedDeviceRepository = trustedRepo,
            auditRepository = auditRepository
        )
        val senderLanEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine()
        val vm = SenderViewModel(
            createSenderSessionUseCase = createSenderSessionUseCase,
            manageApprovalModeUseCase = manageApprovalModeUseCase,
            cancelTransferSessionUseCase = cancelTransferSessionUseCase,
            lanEngine = senderLanEngine,
            manageTrustedDevicesUseCase = manageTrustedUseCase,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val file = createSampleFile("trusted_demo.bin", 32 * 1024)
        vm.onFilesSelected(listOf(file))
        vm.setApprovalMode(ApprovalMode.MANUAL_APPROVAL)

        // Phiên 1: Máy lạ kết nối qua LAN -> phải hiện hộp thoại duyệt, người dùng tích Nhớ + đặt tên gợi nhớ
        val port1 = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
        vm.startSharingSession(senderIp = "127.0.0.1", senderPort = port1).join()
        val qr1 = vm.uiState.value.qrPayload!!

        val receiverLan = com.filetransfer.app.core.transfer.lan.LanTransferEngine()
        val targetDir1 = tempFolder.newFolder("trusted_recv_1")
        val recvJob1 = launch(Dispatchers.IO) {
            receiverLan.connectReceiver(
                host = "127.0.0.1",
                port = port1,
                sessionToken = qr1.sessionToken,
                sessionId = qr1.sessionId,
                targetDirectory = targetDir1,
                expectedSenderCertSha256 = senderLanEngine.getLocalCertSha256(),
                deviceModel = "Redmi Turbo 4",
                deviceManufacturer = "Xiaomi"
            )
        }

        kotlinx.coroutines.withTimeout(5000L) {
            while (vm.uiState.value.pendingApprovalDevice == null) {
                kotlinx.coroutines.delay(20)
            }
        }
        val pending1 = vm.uiState.value.pendingApprovalDevice!!
        vm.approvePendingDevice(pending1, accept = true, trustForFuture = true, alias = "Máy bạn An")
        recvJob1.join()
        kotlinx.coroutines.delay(50)

        assertTrue(manageTrustedUseCase.isDeviceTrusted(pending1.fingerprint))
        assertEquals("Máy bạn An", vm.uiState.value.trustedDevicesByFingerprint[pending1.fingerprint.lowercase()]?.displayName)
        vm.stopSharingSession().join()

        // Phiên 2: Tạo mã QR mới -> cùng thiết bị kết nối lại ở MANUAL_APPROVAL phải tự động chấp nhận (không bật dialog)
        val port2 = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
        vm.startSharingSession(senderIp = "127.0.0.1", senderPort = port2).join()
        val qr2 = vm.uiState.value.qrPayload!!
        val targetDir2 = tempFolder.newFolder("trusted_recv_2")
        val res2 = kotlinx.coroutines.withContext(Dispatchers.IO) {
            receiverLan.connectReceiver(
                host = "127.0.0.1",
                port = port2,
                sessionToken = qr2.sessionToken,
                sessionId = qr2.sessionId,
                targetDirectory = targetDir2,
                expectedSenderCertSha256 = senderLanEngine.getLocalCertSha256(),
                deviceModel = "Redmi Turbo 4",
                deviceManufacturer = "Xiaomi"
            )
        }
        assertTrue("Thiết bị tin cậy phải tự động tải xong ở phiên mới: ${res2.exceptionOrNull()}", res2.isSuccess)
        assertNull("Tuyệt đối không hiện pendingApprovalDevice cho thiết bị đã tin cậy", vm.uiState.value.pendingApprovalDevice)
        vm.stopSharingSession().join()

        // Gỡ thiết bị khỏi danh sách tin cậy -> Phiên 3 phải hỏi xác nhận lại
        vm.untrustDevice(pending1)
        kotlinx.coroutines.delay(50)
        assertFalse(manageTrustedUseCase.isDeviceTrusted(pending1.fingerprint))

        val port3 = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
        vm.startSharingSession(senderIp = "127.0.0.1", senderPort = port3).join()
        val qr3 = vm.uiState.value.qrPayload!!
        val targetDir3 = tempFolder.newFolder("trusted_recv_3")
        val recvJob3 = launch(Dispatchers.IO) {
            receiverLan.connectReceiver(
                host = "127.0.0.1",
                port = port3,
                sessionToken = qr3.sessionToken,
                sessionId = qr3.sessionId,
                targetDirectory = targetDir3,
                expectedSenderCertSha256 = senderLanEngine.getLocalCertSha256(),
                deviceModel = "Redmi Turbo 4",
                deviceManufacturer = "Xiaomi"
            )
        }

        kotlinx.coroutines.withTimeout(5000L) {
            while (vm.uiState.value.pendingApprovalDevice == null) {
                kotlinx.coroutines.delay(20)
            }
        }
        assertNotNull("Sau khi gỡ tin cậy, phiên mới phải hỏi duyệt lại", vm.uiState.value.pendingApprovalDevice)
        vm.approvePendingDevice(vm.uiState.value.pendingApprovalDevice!!, accept = false)
        recvJob3.join()
        vm.stopSharingSession().join()
    }

    @Test
    fun testStartSenderRelayJob_whenOnePeerDropsAfterConnecting_marksOnlyThatPeerAndKeepsRelayAvailable() = runBlocking {
        val relayServer = okhttp3.mockwebserver.MockWebServer()
        val bridges = java.util.concurrent.ConcurrentHashMap<String, Pair<okhttp3.WebSocket?, okhttp3.WebSocket?>>()
        val pendingSender = java.util.concurrent.CopyOnWriteArrayList<Any>()
        val pendingReceiver = java.util.concurrent.CopyOnWriteArrayList<Any>()
        val bridgeLock = Any()

        relayServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                if (request.path != "/v1/stream") return okhttp3.mockwebserver.MockResponse().setResponseCode(404)
                return okhttp3.mockwebserver.MockResponse().withWebSocketUpgrade(object : okhttp3.WebSocketListener() {
                    var sid = ""
                    var role = ""
                    override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                        val req = com.filetransfer.app.core.network.relay.AttachStreamRequest.fromJson(text)
                        sid = req.streamId
                        role = req.role
                        val isProbe = sid.startsWith("probe-")
                        webSocket.send(com.filetransfer.app.core.network.relay.AttachStreamResponse("ATTACHED", sid, role).toJson())
                        if (isProbe) return
                        synchronized(bridgeLock) {
                            val cur = bridges[sid] ?: (null to null)
                            if (role == "SENDER") {
                                bridges[sid] = webSocket to cur.second
                                pendingReceiver.forEach { msg ->
                                    when (msg) {
                                        is okio.ByteString -> webSocket.send(msg)
                                        is String -> webSocket.send(msg)
                                    }
                                }
                                pendingReceiver.clear()
                            } else {
                                bridges[sid] = cur.first to webSocket
                                pendingSender.forEach { msg ->
                                    when (msg) {
                                        is okio.ByteString -> webSocket.send(msg)
                                        is String -> webSocket.send(msg)
                                    }
                                }
                                pendingSender.clear()
                            }
                        }
                    }

                    override fun onMessage(webSocket: okhttp3.WebSocket, bytes: okio.ByteString) {
                        if (sid.startsWith("probe-")) return
                        synchronized(bridgeLock) {
                            val cur = bridges[sid]
                            val target = if (role == "SENDER") cur?.second else cur?.first
                            if (target != null) {
                                target.send(bytes)
                            } else if (role == "SENDER") {
                                pendingSender.add(bytes)
                            } else {
                                pendingReceiver.add(bytes)
                            }
                        }
                    }

                    override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                        if (sid.startsWith("probe-")) return
                        synchronized(bridgeLock) {
                            val cur = bridges.remove(sid)
                            val other = if (role == "SENDER") cur?.second else cur?.first
                            other?.close(1000, "Peer closed")
                        }
                    }
                })
            }
        }
        relayServer.start()
        val relayWsUrl = relayServer.url("/v1/stream").toString()
        com.filetransfer.app.core.platform.network.NetworkConfig.configuredRelayHost = relayWsUrl
        try {
            val senderLanEngine = com.filetransfer.app.core.transfer.lan.LanTransferEngine()
            val senderRelayEngine = com.filetransfer.app.core.transfer.relay.RelayClientEngine()
            val vm = SenderViewModel(
                createSenderSessionUseCase = createSenderSessionUseCase,
                manageApprovalModeUseCase = manageApprovalModeUseCase,
                cancelTransferSessionUseCase = cancelTransferSessionUseCase,
                lanEngine = senderLanEngine,
                relayEngine = senderRelayEngine,
                customScope = CoroutineScope(Dispatchers.IO)
            )
            val sample = createSampleFile("one_n_relay_isolation.bin", 512 * 1024)
            vm.onFilesSelected(listOf(sample))
            vm.setApprovalMode(ApprovalMode.AUTO_ACCEPT)

            val port = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
            vm.startSharingSession(senderIp = "127.0.0.1", senderPort = port).join()
            val qr = vm.uiState.value.qrPayload!!
            val expectedSenderFp = senderLanEngine.getLocalCertSha256()

            // Máy 1 nhận qua LAN hoàn tất thành công
            val lanReceiver = com.filetransfer.app.core.transfer.lan.LanTransferEngine()
            val lanDir = tempFolder.newFolder("lan_peer_1")
            val lanRes = kotlinx.coroutines.withContext(Dispatchers.IO) {
                lanReceiver.connectReceiver(
                    host = "127.0.0.1",
                    port = port,
                    sessionToken = qr.sessionToken,
                    sessionId = qr.sessionId,
                    targetDirectory = lanDir,
                    expectedSenderCertSha256 = expectedSenderFp,
                    deviceModel = "LAN Peer 1",
                    deviceManufacturer = "Google"
                )
            }
            assertTrue(lanRes.isSuccess)
            kotlinx.coroutines.withTimeout(3_000L) {
                while (vm.uiState.value.receiverProgressMap.values.none { it.status == ReceiverTransferStatus.COMPLETED }) {
                    kotlinx.coroutines.delay(25)
                }
            }
            val lanPeerEntry = vm.uiState.value.receiverProgressMap.entries.first { it.value.status == ReceiverTransferStatus.COMPLETED }

            // Máy 2 nhận qua Relay với fingerprint riêng, vừa vào TRANSFERRING thì bị ngắt đột ngột
            val relayKeyManager = com.filetransfer.app.core.security.keystore.SoftwareKeyManager()
            val relayReceiver = com.filetransfer.app.core.transfer.relay.RelayClientEngine(keyManager = relayKeyManager)
            val relayTarget = File(tempFolder.root, "relay_peer_2.bin")
            val relayStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val relayJob = launch(Dispatchers.IO) {
                runCatching {
                    relayReceiver.receiveFileViaRelay(
                        relayWsUrl = relayWsUrl,
                        session = com.filetransfer.app.domain.model.TransferSession(
                            sessionId = qr.sessionId,
                            sessionToken = qr.sessionToken,
                            direction = com.filetransfer.app.domain.model.TransferDirection.RECEIVER,
                            channel = com.filetransfer.app.domain.model.TransferChannel.RELAY_E2EE,
                            totalBytes = sample.length()
                        ),
                        targetFile = relayTarget,
                        expectedSha256 = com.filetransfer.app.core.security.crypto.Sha256StreamCalculator.calculateFileSha256(sample),
                        relayAuthTicket = qr.relayTicketReceiver,
                        expectedSenderCertSha256 = senderRelayEngine.getLocalCertSha256(),
                        localProfile = DeviceProfile("Samsung", "Galaxy Relay Peer", "fp_relay_peer_2"),
                        callback = object : com.filetransfer.app.core.transfer.TransferProgressCallback {
                            override fun onStateChanged(newState: com.filetransfer.app.core.transfer.TransferEngineState) {
                                if (newState == com.filetransfer.app.core.transfer.TransferEngineState.TRANSFERRING && !relayStarted.isCompleted) {
                                    relayStarted.complete(Unit)
                                }
                            }
                        }
                    )
                }
            }
            kotlinx.coroutines.withTimeout(8_000L) { relayStarted.await() }
            // Ngắt máy 2 đột ngột (mô phỏng mất mạng giữa chừng)
            synchronized(bridgeLock) {
                bridges[qr.sessionId]?.second?.close(1001, "Simulated Relay Peer 2 drop")
            }
            relayJob.join()

            // Chờ SenderViewModel xử lý rớt kết nối cho riêng Máy 2
            kotlinx.coroutines.withTimeout(5_000L) {
                while (vm.uiState.value.receiverProgressMap.entries.none {
                        it.key != lanPeerEntry.key && it.value.status == ReceiverTransferStatus.FAILED
                    }
                ) {
                    kotlinx.coroutines.delay(25)
                }
            }

            val relayPeerEntry = vm.uiState.value.receiverProgressMap.entries.first { it.key != lanPeerEntry.key }
            assertEquals(ReceiverTransferStatus.FAILED, relayPeerEntry.value.status)
            assertTrue("Thẻ Máy 2 rớt Relay phải có isRetryableDisconnect = true", relayPeerEntry.value.isRetryableDisconnect)
            assertEquals(
                "Thẻ Máy 1 qua LAN phải giữ nguyên COMPLETED, không bị ảnh hưởng bởi Máy 2",
                ReceiverTransferStatus.COMPLETED,
                vm.uiState.value.receiverProgressMap[lanPeerEntry.key]?.status
            )
            assertTrue(
                "isRelayAvailable của phiên phải giữ nguyên true khi chỉ 1 máy nhận bị rớt",
                vm.uiState.value.isRelayAvailable
            )

            vm.stopSharingSession().join()
        } finally {
            com.filetransfer.app.core.platform.network.NetworkConfig.configuredRelayHost = ""
            synchronized(bridgeLock) {
                bridges.values.forEach { (s, r) ->
                    runCatching { s?.close(1000, "Test end") }
                    runCatching { r?.close(1000, "Test end") }
                }
                bridges.clear()
            }
            runCatching { relayServer.shutdown() }
        }
    }

    @Test
    fun testSenderViewModel_syncs1NProgressToServiceControllerWithoutCompletingEarly() = runBlocking {
        var stopCount = 0
        var startedAsSender: Boolean? = null
        val fakeLauncher = object : com.filetransfer.app.core.platform.service.ITransferForegroundServiceLauncher {
            override fun startService(sessionId: String, documentName: String, totalBytes: Long, isLan: Boolean, isSender: Boolean) {
                startedAsSender = isSender
            }
            override fun pauseService() {}
            override fun resumeService() {}
            override fun cancelService() {}
            override fun stopService() { stopCount++ }
        }
        val fakeController = com.filetransfer.app.core.transfer.FakeServiceController()

        val vm = SenderViewModel(
            createSenderSessionUseCase = createSenderSessionUseCase,
            manageApprovalModeUseCase = manageApprovalModeUseCase,
            cancelTransferSessionUseCase = cancelTransferSessionUseCase,
            serviceLauncher = fakeLauncher,
            serviceController = fakeController,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val file = createSampleFile("sender_notif_sync.bin", 2048)
        vm.onFilesSelected(listOf(file))
        vm.startSharingSession(senderIp = "192.168.1.10", senderPort = 8889).join()

        assertTrue(fakeController.startSessionCalled)
        assertTrue(fakeController.serviceState.value.isRunning)
        assertTrue("SenderViewModel phải khởi chạy ServiceController với isSender = true", fakeController.serviceState.value.isSender)
        assertEquals(true, startedAsSender)

        val p1 = DeviceProfile(manufacturer = "Google", model = "Pixel 8", fingerprint = "fp_sync_1")
        vm.onDeviceConnectionRequested(p1)
        vm.onReceiverProgress(p1, bytesTransferred = 1024L, totalBytes = 2048L, speed = 512L)
        assertEquals(com.filetransfer.app.core.transfer.TransferEngineState.TRANSFERRING, fakeController.serviceState.value.engineState)

        // Khi 1 máy nhận hoàn tất nhưng phiên 1-N vẫn đang phát -> ServiceController KHÔNG được chuyển sang COMPLETED để tránh tắt service sớm
        vm.onReceiverCompleted(p1)
        assertTrue(vm.uiState.value.isSharing)
        assertTrue(fakeController.serviceState.value.isRunning)
        assertEquals(com.filetransfer.app.core.transfer.TransferEngineState.CONNECTING, fakeController.serviceState.value.engineState)

        vm.stopSharingSession().join()
        assertFalse(vm.uiState.value.isSharing)
        assertEquals(1, stopCount)
        assertEquals(com.filetransfer.app.core.transfer.TransferEngineState.IDLE, fakeController.serviceState.value.engineState)
    }

    @Test
    fun testStartSharingSession_whenBiometricEnabled_createsQrWithoutBiometricPrompt() = runBlocking {
        var authCalls = 0
        val spyBio = object : com.filetransfer.app.core.security.biometric.IBiometricAuthManager {
            override fun canAuthenticate(): Boolean = true
            override fun authenticate(
                activity: androidx.fragment.app.FragmentActivity,
                title: String,
                subtitle: String,
                negativeButtonText: String,
                allowDeviceCredential: Boolean,
                onSuccess: () -> Unit,
                onError: (errorCode: Int, errString: String) -> Unit,
                onFailed: () -> Unit
            ) {
                authCalls++
                onError(0x401, "Should not be invoked")
            }
        }
        val fakePrefs = object : com.filetransfer.app.core.platform.preference.IAppPreferencesManager {
            override val themeMode = kotlinx.coroutines.flow.MutableStateFlow(com.filetransfer.app.core.platform.preference.ThemeMode.SYSTEM)
            override val requireBiometricForOpen = kotlinx.coroutines.flow.MutableStateFlow(true)
            override val maxSessionReceivers = kotlinx.coroutines.flow.MutableStateFlow(5)
            override val allowScreenshots = kotlinx.coroutines.flow.MutableStateFlow(false)
            override fun setThemeMode(mode: com.filetransfer.app.core.platform.preference.ThemeMode) {}
            override fun setRequireBiometricForOpen(required: Boolean) {}
            override fun setMaxSessionReceivers(count: Int) {}
            override fun setAllowScreenshots(allow: Boolean) {}
        }

        val vm = SenderViewModel(
            createSenderSessionUseCase = createSenderSessionUseCase,
            manageApprovalModeUseCase = manageApprovalModeUseCase,
            cancelTransferSessionUseCase = cancelTransferSessionUseCase,
            authenticateBiometricUseCase = com.filetransfer.app.domain.usecase.platform.AuthenticateBiometricUseCase(spyBio),
            biometricAuthManager = spyBio,
            preferencesManager = fakePrefs,
            customScope = CoroutineScope(Dispatchers.Unconfined)
        )

        val file = createSampleFile("no_biometric_qr.bin", 1024)
        vm.onFilesSelected(listOf(file))
        vm.startSharingSession(senderIp = "192.168.1.10", senderPort = 8889).join()

        assertTrue("Phải tạo QR thành công ngay không chặn sinh trắc học", vm.uiState.value.isSharing)
        assertNotNull(vm.uiState.value.qrPayload)
        assertEquals("Không được kích hoạt xác thực vân tay khi tạo QR", 0, authCalls)
        vm.stopSharingSession().join()
    }

    @Test
    fun testResolveNotificationDeepLinkRoute_distinguishesSenderAndReceiverCorrectly() {
        val senderSid = "sess_sender_active"
        val receiverSid = "sess_receiver_active"

        // 1. Bấm notification của Máy gửi đang phát -> mở QrDisplayScreen (không phải TransferProgressScreen)
        assertEquals(
            "qr_display/$senderSid",
            com.filetransfer.app.presentation.MainActivity.resolveNotificationDeepLinkRoute(
                sessionId = senderSid,
                isSenderFromIntent = true,
                isSenderSharingActive = true,
                activeSenderSessionId = senderSid,
                activeReceiverSessionId = "",
                pendingReceiverSessionId = null
            )
        )

        // 2. Notification của Máy gửi nhưng phiên chia sẻ đã tắt -> không nhảy nhầm sang màn hình nhận 0%
        assertNull(
            com.filetransfer.app.presentation.MainActivity.resolveNotificationDeepLinkRoute(
                sessionId = senderSid,
                isSenderFromIntent = true,
                isSenderSharingActive = false,
                activeSenderSessionId = "",
                activeReceiverSessionId = "",
                pendingReceiverSessionId = null
            )
        )

        // 3. Bấm notification của Máy nhận -> mở TransferProgressScreen
        assertEquals(
            "transfer_progress/$receiverSid",
            com.filetransfer.app.presentation.MainActivity.resolveNotificationDeepLinkRoute(
                sessionId = receiverSid,
                isSenderFromIntent = false,
                isSenderSharingActive = false,
                activeSenderSessionId = "",
                activeReceiverSessionId = receiverSid,
                pendingReceiverSessionId = receiverSid
            )
        )
    }
}
