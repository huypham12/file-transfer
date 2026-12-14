package com.filetransfer.app.presentation.viewmodel

import com.filetransfer.app.core.platform.device.DeviceIdentityManager
import com.filetransfer.app.core.platform.network.INetworkMonitor
import com.filetransfer.app.core.platform.network.NetworkState
import com.filetransfer.app.core.platform.network.NetworkType
import com.filetransfer.app.core.platform.storage.IStorageAuditor
import com.filetransfer.app.core.platform.storage.StorageAuditResult
import com.filetransfer.app.core.transfer.TransferCoordinator
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.data.local.db.dao.InMemoryAuditLogDao
import com.filetransfer.app.data.local.db.dao.InMemorySessionReceiverDao
import com.filetransfer.app.data.local.db.dao.InMemoryTransferSessionDao
import com.filetransfer.app.data.repository.AuditRepositoryImpl
import com.filetransfer.app.data.repository.TransferRepositoryImpl
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.security.SessionSecretDeriver
import com.filetransfer.app.domain.usecase.device.GetDeviceIdentityUseCase
import com.filetransfer.app.domain.usecase.transfer.CheckReceiverStorageUseCase
import com.filetransfer.app.domain.usecase.transfer.ControlSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.RequestConnectionUseCase
import com.filetransfer.app.domain.usecase.transfer.ScanQrTokenUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream

/**
 * Kiểm thử Phase 2 (P1 - ADR-11 [11A]):
 * Nối dây đầy đủ `ReceiverViewModel` + `TransferViewModel` + `RequestConnectionUseCase` + `LanTransferEngine`.
 * Xác minh cả tệp đơn lẻ `.apk` lẫn thư mục `BATCH_FILES` chứa tệp `.apk` con đều bật hộp thoại cảnh báo
 * `pendingRiskyManifestFiles` TRƯỚC `0x03 REQUEST_STREAM`, và từ chối sẽ không ghi byte nào xuống đĩa.
 */
class ManifestRiskCheckUiWiringTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class SufficientStorageAuditor : IStorageAuditor {
        override fun getAvailableBytes(targetDir: File?): Long = 10L * 1024 * 1024 * 1024
        override fun getTotalBytes(targetDir: File?): Long = 64L * 1024 * 1024 * 1024
        override fun hasSufficientSpace(requiredBytes: Long, targetDir: File?): Boolean = true
        override fun auditStorage(requiredBytes: Long, targetDir: File?): StorageAuditResult =
            StorageAuditResult(
                availableBytes = 10L * 1024 * 1024 * 1024,
                totalBytes = 64L * 1024 * 1024 * 1024,
                requiredBytes = requiredBytes,
                safetyMarginBytes = 50L * 1024 * 1024,
                isSufficient = true,
                shortfallBytes = 0L
            )
    }

    private fun buildReceiverAndTransferVm(lanEngine: LanTransferEngine): Pair<ReceiverViewModel, TransferViewModel> {
        val auditRepo = AuditRepositoryImpl(InMemoryAuditLogDao())
        val transferRepo = TransferRepositoryImpl(InMemoryTransferSessionDao(), InMemorySessionReceiverDao())
        val checkStorage = CheckReceiverStorageUseCase(SufficientStorageAuditor())
        val networkMonitor = object : INetworkMonitor {
            private val state = MutableStateFlow(NetworkState(type = NetworkType.WIFI_SAME_LAN, isConnected = true))
            override val networkState: StateFlow<NetworkState> = state.asStateFlow()
            override fun getCurrentNetworkType(): NetworkType = NetworkType.WIFI_SAME_LAN
            override fun getCurrentNetworkState(): NetworkState = state.value
            override fun isOnline(): Boolean = true
            override fun startMonitoring() {}
            override fun stopMonitoring() {}
        }
        val coordinator = TransferCoordinator(
            lanEngine = lanEngine,
            relayEngine = RelayClientEngine(),
            networkMonitor = networkMonitor,
            transferRepository = transferRepo,
            auditRepository = auditRepo
        )
        val transferVm = TransferViewModel(
            controlSessionUseCase = ControlSessionUseCase(coordinator, transferRepo, auditRepo),
            transferCoordinator = coordinator,
            customScope = CoroutineScope(Dispatchers.IO)
        )
        val receiverVm = ReceiverViewModel(
            scanQrTokenUseCase = ScanQrTokenUseCase(auditRepo),
            checkReceiverStorageUseCase = checkStorage,
            requestConnectionUseCase = RequestConnectionUseCase(transferRepo, checkStorage, auditRepo),
            getDeviceIdentityUseCase = GetDeviceIdentityUseCase(DeviceIdentityManager()),
            lanEngine = lanEngine,
            customScope = CoroutineScope(Dispatchers.IO)
        )
        return Pair(receiverVm, transferVm)
    }

    @Test
    fun testSingleApk_TriggersPreDownloadManifestRiskDialogAndCancelsWithZeroBytesWritten(): Unit = runBlocking {
        val apkFile = tempFolder.newFile("malicious_installer.apk")
        FileOutputStream(apkFile).use { it.write(ByteArray(32 * 1024) { 0x5A }) }

        val targetDir = tempFolder.newFolder("single_target")
        val tempDir = tempFolder.newFolder("single_temp")

        val senderEngine = LanTransferEngine()
        val port = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
        val kOob = SessionSecretDeriver.generateOobSecret()
        val (qrPayload, derived) = SessionQrPayload.createV2(
            oobSecretBytes = kOob,
            senderCertSha256 = senderEngine.getLocalCertSha256(),
            senderIp = "127.0.0.1",
            senderPort = port,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.SINGLE_FILE,
            totalBytes = apkFile.length(),
            itemCount = 1,
            senderDeviceModel = "Sender-Test"
        )

        val serverJob = async(Dispatchers.IO) {
            runCatching {
                senderEngine.startSenderServer(
                    port = port,
                    sessionToken = derived.sessionToken,
                    file = apkFile,
                    sessionId = qrPayload.sessionId,
                    approvalMode = ApprovalMode.AUTO_ACCEPT
                )
            }
        }
        delay(120)

        val receiverEngine = LanTransferEngine()
        val (receiverVm, transferVm) = buildReceiverAndTransferVm(receiverEngine)

        receiverVm.onQrCodeScanned(qrPayload.toQrString(), targetDir).join()
        transferVm.initTransferSession(
            sessionId = qrPayload.sessionId,
            fileName = "file",
            totalBytes = qrPayload.totalBytes,
            peerDeviceModel = qrPayload.senderDeviceModel,
            channel = TransferChannel.DIRECT_LAN
        )

        receiverVm.requestConnection(
            targetDir = targetDir,
            callback = transferVm.createTransferCallback(qrPayload.sessionId),
            onManifestRiskCheck = { riskyNames -> transferVm.awaitManifestRiskConfirmation(riskyNames) },
            tempDir = tempDir
        )

        withTimeout(5000L) {
            while (!transferVm.uiState.value.isWaitingManifestRiskConfirm) {
                delay(20)
            }
        }

        assertEquals(listOf("malicious_installer.apk"), transferVm.uiState.value.pendingRiskyManifestFiles)
        assertEquals("Chưa được ghi byte tạm nào trước khi người dùng xác nhận", 0, tempDir.listFiles()?.size ?: 0)

        // Người dùng bấm Hủy nhận tệp -> gửi CMD_CANCEL trước 0x03 REQUEST_STREAM
        transferVm.confirmManifestRiskProceed(false)
        delay(200)

        assertFalse(transferVm.uiState.value.isWaitingManifestRiskConfirm)
        assertEquals(0, targetDir.listFiles()?.size ?: 0)
        assertEquals(0, tempDir.listFiles()?.size ?: 0)

        senderEngine.cancel()
        serverJob.await()
    }

    @Test
    fun testLanBatchFolderContainingApk_IncludesChildManifestAndBlocksBeforeRequestStream(): Unit = runBlocking {
        val batchSrcDir = tempFolder.newFolder("shared_docs")
        val f1 = File(batchSrcDir, "notes.txt").apply { writeText("hello") }
        val subDir = File(batchSrcDir, "tools").apply { mkdirs() }
        val f2 = File(subDir, "trojan.apk").apply { writeBytes(ByteArray(8 * 1024) { 0x11 }) }
        val expectedBatchTotalBytes = f1.length() + f2.length()

        val targetDir = tempFolder.newFolder("batch_target")
        val tempDir = tempFolder.newFolder("batch_temp")

        val senderEngine = LanTransferEngine()
        val port = com.filetransfer.app.core.network.tls.TlsSocketFactory.findAvailablePort()
        val kOob = SessionSecretDeriver.generateOobSecret()
        val (qrPayload, derived) = SessionQrPayload.createV2(
            oobSecretBytes = kOob,
            senderCertSha256 = senderEngine.getLocalCertSha256(),
            senderIp = "127.0.0.1",
            senderPort = port,
            channel = TransferChannel.DIRECT_LAN,
            transferType = TransferType.BATCH_FILES,
            totalBytes = expectedBatchTotalBytes,
            itemCount = 2,
            senderDeviceModel = "Sender-Batch"
        )

        val serverJob = async(Dispatchers.IO) {
            runCatching {
                senderEngine.startSenderServer(
                    port = port,
                    sessionToken = derived.sessionToken,
                    file = batchSrcDir,
                    sessionId = qrPayload.sessionId,
                    approvalMode = ApprovalMode.AUTO_ACCEPT
                )
            }
        }
        delay(120)

        val receiverEngine = LanTransferEngine()
        val (receiverVm, transferVm) = buildReceiverAndTransferVm(receiverEngine)

        receiverVm.onQrCodeScanned(qrPayload.toQrString(), targetDir).join()
        transferVm.initTransferSession(
            sessionId = qrPayload.sessionId,
            fileName = "batch.zip",
            totalBytes = qrPayload.totalBytes,
            peerDeviceModel = qrPayload.senderDeviceModel,
            channel = TransferChannel.DIRECT_LAN
        )

        receiverVm.requestConnection(
            targetDir = targetDir,
            callback = transferVm.createTransferCallback(qrPayload.sessionId),
            onManifestRiskCheck = { riskyNames -> transferVm.awaitManifestRiskConfirmation(riskyNames) },
            tempDir = tempDir
        )

        withTimeout(5000L) {
            while (!transferVm.uiState.value.isWaitingManifestRiskConfirm) {
                delay(20)
            }
        }

        val riskyList = transferVm.uiState.value.pendingRiskyManifestFiles
        assertTrue("Manifest thư mục LAN phải báo tệp con trojan.apk: $riskyList", riskyList.any { it.endsWith("trojan.apk") })
        assertEquals(0, tempDir.listFiles()?.size ?: 0)

        transferVm.confirmManifestRiskProceed(false)
        delay(200)

        assertEquals(0, targetDir.listFiles()?.size ?: 0)
        assertEquals(0, tempDir.listFiles()?.size ?: 0)

        senderEngine.cancel()
        serverJob.await()
    }
}
