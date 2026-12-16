package com.filetransfer.app.presentation.di

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.filetransfer.app.core.platform.device.DeviceIdentityManager
import com.filetransfer.app.core.platform.network.AndroidNetworkMonitor
import com.filetransfer.app.core.platform.service.TransferServiceController
import com.filetransfer.app.core.platform.storage.StatFsStorageAuditor
import com.filetransfer.app.core.security.biometric.BiometricAuthManager
import com.filetransfer.app.core.security.keystore.AndroidKeystoreKeyManager
import com.filetransfer.app.core.storage.saf.FileProviderGateway
import com.filetransfer.app.core.storage.saf.StorageDirectoryManager
import com.filetransfer.app.core.transfer.TransferCoordinator
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.data.local.db.AppDatabase
import com.filetransfer.app.data.repository.AuditRepositoryImpl
import com.filetransfer.app.data.repository.TransferRepositoryImpl
import com.filetransfer.app.data.repository.TrustedDeviceRepositoryImpl
import com.filetransfer.app.domain.usecase.audit.QuerySecurityAuditUseCase
import com.filetransfer.app.domain.usecase.device.GetDeviceIdentityUseCase
import com.filetransfer.app.domain.usecase.device.ManageTrustedDevicesUseCase
import com.filetransfer.app.domain.usecase.platform.OpenFileSecurelyUseCase
import com.filetransfer.app.domain.usecase.transfer.CancelTransferSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.CheckReceiverStorageUseCase
import com.filetransfer.app.domain.usecase.transfer.ControlSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.CreateSenderSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.ManageApprovalModeUseCase
import com.filetransfer.app.domain.usecase.transfer.RequestConnectionUseCase
import com.filetransfer.app.domain.usecase.transfer.ScanQrTokenUseCase
import com.filetransfer.app.presentation.viewmodel.AuditViewModel
import com.filetransfer.app.presentation.viewmodel.HistoryViewModel
import com.filetransfer.app.presentation.viewmodel.ReceiverViewModel
import com.filetransfer.app.presentation.viewmodel.SenderViewModel
import com.filetransfer.app.presentation.viewmodel.TransferViewModel
import com.filetransfer.app.presentation.viewmodel.TrustedDevicesViewModel

/**
 * Nhà máy cấp phát ViewModels (Dependency Injection) cho tầng Presentation.
 * Khởi tạo trễ (Lazy initialization) các thành phần tinh gọn phục vụ Secure Local Drop.
 * Cung cấp đầy đủ cả 4 ViewModels: Sender, Receiver, Transfer, Audit theo Stage 7.
 */
class ViewModelFactory(private val context: Context) : ViewModelProvider.Factory {

    private val keyManager by lazy { AndroidKeystoreKeyManager(context) }
    private val database by lazy { AppDatabase.getInstance(context, keyManager) }

    private val transferRepo by lazy {
        TransferRepositoryImpl(
            sessionDao = database.transferSessionDao(),
            receiverDao = database.sessionReceiverDao()
        )
    }
    private val auditRepo by lazy { AuditRepositoryImpl(database.auditLogDao(), database.transferSessionDao()) }
    private val trustedDeviceRepo by lazy { TrustedDeviceRepositoryImpl(database.trustedDeviceDao()) }
    private val manageTrustedDevicesUseCase by lazy {
        ManageTrustedDevicesUseCase(
            trustedDeviceRepository = trustedDeviceRepo,
            auditRepository = auditRepo
        )
    }

    val vaultRepository by lazy {
        com.filetransfer.app.data.repository.VaultRepositoryImpl.getInstance(context, database.vaultDao(), transferRepo)
    }
    val vaultViewModel by lazy { com.filetransfer.app.presentation.viewmodel.VaultViewModel(vaultRepository) }

    private val dirManager by lazy { StorageDirectoryManager(context) }
    private val networkMonitor by lazy {
        AndroidNetworkMonitor(context.applicationContext ?: context).apply { startMonitoring() }
    }

    private val storageAuditor by lazy { StatFsStorageAuditor(context) }
    private val safStorageGateway by lazy { com.filetransfer.app.core.storage.saf.SafStorageGateway(context) }

    private val lanEngine by lazy {
        LanTransferEngine(
            keyManager = keyManager,
            sessionDao = database.transferSessionDao(),
            storageAuditor = storageAuditor,
            sourceReader = safStorageGateway
        )
    }
    private val relayEngine by lazy {
        RelayClientEngine(
            sessionDao = database.transferSessionDao(),
            keyManager = keyManager,
            storageAuditor = storageAuditor,
            sourceReader = safStorageGateway
        )
    }
    private val serviceLauncher by lazy {
        com.filetransfer.app.core.platform.service.TransferForegroundServiceLauncherImpl(context)
    }

    private val deviceIdentityManager by lazy { DeviceIdentityManager(keyManager) }
    private val biometricAuthManager by lazy { BiometricAuthManager(context) }
    private val fileProviderGateway by lazy { FileProviderGateway(context) }

    val transferCoordinator by lazy {
        TransferCoordinator(
            lanEngine = lanEngine,
            relayEngine = relayEngine,
            networkMonitor = networkMonitor,
            transferRepository = transferRepo,
            serviceController = TransferServiceController,
            serviceLauncher = serviceLauncher,
            directoryManager = dirManager,
            auditRepository = auditRepo,
            keyManager = keyManager
        )
    }

    // 1. SenderViewModel
    val senderViewModel by lazy {
        SenderViewModel(
            createSenderSessionUseCase = CreateSenderSessionUseCase(
                transferRepository = transferRepo,
                deviceIdentityManager = deviceIdentityManager,
                auditRepository = auditRepo,
                keyManager = keyManager,
                sourceReader = safStorageGateway
            ),
            manageApprovalModeUseCase = ManageApprovalModeUseCase(
                transferRepository = transferRepo,
                auditRepository = auditRepo
            ),
            cancelTransferSessionUseCase = CancelTransferSessionUseCase(
                transferRepository = transferRepo,
                auditRepository = auditRepo
            ),
            stopSharingSessionUseCase = com.filetransfer.app.domain.usecase.transfer.StopSharingSessionUseCase(
                transferRepository = transferRepo,
                auditRepository = auditRepo
            ),
            lanEngine = lanEngine,
            relayEngine = relayEngine,
            authenticateBiometricUseCase = com.filetransfer.app.domain.usecase.platform.AuthenticateBiometricUseCase(biometricAuthManager),
            biometricAuthManager = biometricAuthManager,
            serviceLauncher = serviceLauncher,
            transferRepository = transferRepo,
            preferencesManager = com.filetransfer.app.core.platform.preference.AppPreferencesManager.getInstance(context),
            networkMonitor = networkMonitor,
            sourceContentReader = safStorageGateway,
            manageTrustedDevicesUseCase = manageTrustedDevicesUseCase,
            serviceController = TransferServiceController
        )
    }

    // 2. ReceiverViewModel
    val receiverViewModel by lazy {
        val checkStorageUseCase = CheckReceiverStorageUseCase(
            storageAuditor = StatFsStorageAuditor(context),
            auditRepository = auditRepo
        )
        val requestConnUseCase = RequestConnectionUseCase(
            transferRepository = transferRepo,
            checkReceiverStorageUseCase = checkStorageUseCase,
            auditRepository = auditRepo,
            relayEngine = relayEngine
        )
        ReceiverViewModel(
            scanQrTokenUseCase = ScanQrTokenUseCase(auditRepository = auditRepo),
            checkReceiverStorageUseCase = checkStorageUseCase,
            requestConnectionUseCase = requestConnUseCase,
            getDeviceIdentityUseCase = GetDeviceIdentityUseCase(deviceIdentityManager),
            lanEngine = lanEngine,
            relayEngine = relayEngine,
            networkMonitor = networkMonitor,
            serviceLauncher = serviceLauncher,
            serviceController = TransferServiceController
        )
    }

    // 3. TransferViewModel
    val transferViewModel by lazy {
        TransferViewModel(
            controlSessionUseCase = ControlSessionUseCase(transferCoordinator, transferRepo, auditRepo),
            transferCoordinator = transferCoordinator,
            openFileSecurelyUseCase = OpenFileSecurelyUseCase(
                biometricAuthManager = biometricAuthManager,
                auditRepository = auditRepo
            ),
            biometricAuthManager = biometricAuthManager,
            fileProviderGateway = fileProviderGateway,
            networkMonitor = networkMonitor
        )
    }

    // 4. AuditViewModel
    val auditViewModel by lazy {
        AuditViewModel(
            querySecurityAuditUseCase = QuerySecurityAuditUseCase(auditRepo)
        )
    }

    // 5. HistoryViewModel
    val historyViewModel by lazy {
        HistoryViewModel(
            vaultRepository = vaultRepository,
            transferRepository = transferRepo,
            openFileSecurelyUseCase = OpenFileSecurelyUseCase(
                biometricAuthManager = biometricAuthManager,
                auditRepository = auditRepo
            ),
            biometricAuthManager = biometricAuthManager,
            fileProviderGateway = fileProviderGateway
        )
    }

    // 6. TrustedDevicesViewModel
    val trustedDevicesViewModel by lazy {
        TrustedDevicesViewModel(
            manageTrustedDevicesUseCase = manageTrustedDevicesUseCase
        )
    }

    private val isHandlingServiceCommand = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        TransferServiceController.commandListener = object : TransferServiceController.CommandListener {
            override fun onPauseRequested() {
                if (!isHandlingServiceCommand.compareAndSet(false, true)) return
                try {
                    val activeSessionId = TransferServiceController.serviceState.value.sessionId.orEmpty()
                    if (senderViewModel.uiState.value.isSharing &&
                        (activeSessionId.isBlank() || senderViewModel.uiState.value.sessionId == activeSessionId)
                    ) {
                        if (!senderViewModel.uiState.value.isPausedBySender) {
                            senderViewModel.togglePauseResume()
                        }
                        return
                    }
                    val tState = transferViewModel.uiState.value
                    val targetSessionId = activeSessionId.ifBlank { tState.sessionId }
                    if (targetSessionId.isNotBlank() &&
                        tState.sessionId == targetSessionId &&
                        tState.state == com.filetransfer.app.core.transfer.TransferEngineState.TRANSFERRING
                    ) {
                        transferViewModel.pauseTransfer(targetSessionId)
                        TransferServiceController.notifyStateChanged(com.filetransfer.app.core.transfer.TransferEngineState.PAUSED)
                    }
                } finally {
                    isHandlingServiceCommand.set(false)
                }
            }

            override fun onResumeRequested() {
                if (!isHandlingServiceCommand.compareAndSet(false, true)) return
                try {
                    val activeSessionId = TransferServiceController.serviceState.value.sessionId.orEmpty()
                    if (senderViewModel.uiState.value.isSharing &&
                        (activeSessionId.isBlank() || senderViewModel.uiState.value.sessionId == activeSessionId)
                    ) {
                        if (senderViewModel.uiState.value.isPausedBySender) {
                            senderViewModel.togglePauseResume()
                        }
                        return
                    }
                    val tState = transferViewModel.uiState.value
                    val targetSessionId = activeSessionId.ifBlank { tState.sessionId }
                    if (targetSessionId.isNotBlank() &&
                        tState.sessionId == targetSessionId &&
                        tState.state == com.filetransfer.app.core.transfer.TransferEngineState.PAUSED
                    ) {
                        if (tState.isPausedBySender) {
                            TransferServiceController.notifyStateChanged(com.filetransfer.app.core.transfer.TransferEngineState.PAUSED)
                        } else {
                            transferViewModel.resumeTransfer(targetSessionId)
                            TransferServiceController.notifyStateChanged(com.filetransfer.app.core.transfer.TransferEngineState.TRANSFERRING)
                        }
                    }
                } finally {
                    isHandlingServiceCommand.set(false)
                }
            }

            override fun onCancelRequested() {
                if (!isHandlingServiceCommand.compareAndSet(false, true)) return
                try {
                    val activeSessionId = TransferServiceController.serviceState.value.sessionId.orEmpty()
                    if (senderViewModel.uiState.value.isSharing &&
                        (activeSessionId.isBlank() || senderViewModel.uiState.value.sessionId == activeSessionId)
                    ) {
                        senderViewModel.stopSharingSession()
                        return
                    }
                    val tState = transferViewModel.uiState.value
                    val targetSessionId = activeSessionId.ifBlank { tState.sessionId }
                    if (targetSessionId.isNotBlank() &&
                        tState.sessionId == targetSessionId &&
                        tState.state != com.filetransfer.app.core.transfer.TransferEngineState.CANCELLED &&
                        tState.state != com.filetransfer.app.core.transfer.TransferEngineState.COMPLETED &&
                        tState.state != com.filetransfer.app.core.transfer.TransferEngineState.IDLE
                    ) {
                        receiverViewModel.cancelDownload()
                        transferViewModel.cancelTransfer(targetSessionId)
                    } else if (receiverViewModel.uiState.value.connectionState != com.filetransfer.app.presentation.viewmodel.ReceiverConnectionState.IDLE) {
                        receiverViewModel.cancelDownload()
                    }
                } finally {
                    isHandlingServiceCommand.set(false)
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return when {
            modelClass.isAssignableFrom(com.filetransfer.app.presentation.viewmodel.VaultViewModel::class.java) -> vaultViewModel as T
            modelClass.isAssignableFrom(SenderViewModel::class.java) -> senderViewModel as T
            modelClass.isAssignableFrom(ReceiverViewModel::class.java) -> receiverViewModel as T
            modelClass.isAssignableFrom(TransferViewModel::class.java) -> transferViewModel as T
            modelClass.isAssignableFrom(AuditViewModel::class.java) -> auditViewModel as T
            modelClass.isAssignableFrom(HistoryViewModel::class.java) -> historyViewModel as T
            modelClass.isAssignableFrom(TrustedDevicesViewModel::class.java) -> trustedDevicesViewModel as T
            else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}
