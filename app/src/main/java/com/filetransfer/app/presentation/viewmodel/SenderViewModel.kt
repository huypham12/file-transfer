package com.filetransfer.app.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.filetransfer.app.R
import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.platform.network.INetworkMonitor
import com.filetransfer.app.core.platform.network.NetworkConfig
import com.filetransfer.app.core.platform.network.NetworkType
import com.filetransfer.app.core.platform.service.ITransferForegroundServiceLauncher
import com.filetransfer.app.core.platform.service.ITransferServiceController
import com.filetransfer.app.core.platform.service.TransferServiceController
import com.filetransfer.app.core.storage.saf.SafeFileDeleter
import com.filetransfer.app.core.transfer.lan.AdmissionResult
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.core.transfer.lan.ReceiverRegistry
import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.core.transfer.TransferProgressCallback
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.model.ISourceContentReader
import com.filetransfer.app.domain.model.OutgoingFileSource
import com.filetransfer.app.domain.model.SessionReceiver
import com.filetransfer.app.domain.model.SessionReceiverStatus
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.repository.ITransferRepository
import com.filetransfer.app.domain.usecase.platform.AuthenticateBiometricUseCase
import com.filetransfer.app.domain.usecase.transfer.CancelTransferSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.CreateSenderSessionUseCase
import com.filetransfer.app.domain.usecase.transfer.ManageApprovalModeUseCase
import com.filetransfer.app.domain.usecase.transfer.StopSharingSessionUseCase
import com.filetransfer.app.presentation.ui.mapper.UiErrorMapper
import com.filetransfer.app.presentation.ui.qr.QrCodeBitmapGenerator
import androidx.fragment.app.FragmentActivity
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ViewModel quản lý phiên phát chia sẻ 1-N phía Người gửi (FR-SND-01..04).
 * Tuân thủ SDD Mục 4.2.3 (SenderViewModel).
 */
class SenderViewModel(
    private val createSenderSessionUseCase: CreateSenderSessionUseCase,
    private val manageApprovalModeUseCase: ManageApprovalModeUseCase,
    private val cancelTransferSessionUseCase: CancelTransferSessionUseCase,
    private val lanEngine: LanTransferEngine? = null,
    private val relayEngine: RelayClientEngine? = null,
    private val authenticateBiometricUseCase: AuthenticateBiometricUseCase? = null,
    private val biometricAuthManager: com.filetransfer.app.core.security.biometric.IBiometricAuthManager? = null,
    private val serviceLauncher: ITransferForegroundServiceLauncher? = null,
    private val transferRepository: ITransferRepository? = null,
    private val preferencesManager: com.filetransfer.app.core.platform.preference.IAppPreferencesManager? = null,
    private val stopSharingSessionUseCase: StopSharingSessionUseCase? = null,
    private val networkMonitor: INetworkMonitor? = null,
    private val customScope: CoroutineScope? = null,
    private val sourceContentReader: ISourceContentReader? = null,
    private val manageTrustedDevicesUseCase: com.filetransfer.app.domain.usecase.device.ManageTrustedDevicesUseCase? = null,
    private val serviceController: ITransferServiceController? = TransferServiceController
) : ViewModel() {

    private val scope: CoroutineScope get() = customScope ?: viewModelScope

    private val _uiState = MutableStateFlow(
        SenderSessionUiState(
            defaultMaxReceivers = preferencesManager?.maxSessionReceivers?.value ?: AppConstants.FlowControl.MAX_SESSION_RECEIVERS,
            maxReceivers = preferencesManager?.maxSessionReceivers?.value ?: AppConstants.FlowControl.MAX_SESSION_RECEIVERS
        )
    )
    val uiState: StateFlow<SenderSessionUiState> = _uiState.asStateFlow()

    init {
        preferencesManager?.let { prefs ->
            scope.launch {
                prefs.maxSessionReceivers.collect { limit ->
                    _uiState.update { state ->
                        state.copy(
                            defaultMaxReceivers = limit,
                            maxReceivers = if (!state.isSharing) limit else state.maxReceivers
                        )
                    }
                }
            }
        }
        manageTrustedDevicesUseCase?.let { trustedUseCase ->
            scope.launch {
                trustedUseCase.observeTrustedDevices().collect { trustedList ->
                    val mapped = trustedList.associateBy {
                        com.filetransfer.app.domain.model.TrustedDevice.normalizeFingerprint(it.fingerprint)
                    }
                    _uiState.update { state ->
                        state.copy(trustedDevicesByFingerprint = mapped)
                    }
                }
            }
        }
        networkMonitor?.let { monitor ->
            scope.launch {
                var sawDisconnectedWhileSharing = false
                var lastType: NetworkType? = null
                monitor.networkState.collect { netState ->
                    if (!_uiState.value.isSharing) {
                        sawDisconnectedWhileSharing = false
                        lastType = netState.type
                        return@collect
                    }
                    if (!netState.isConnected) {
                        sawDisconnectedWhileSharing = true
                    } else if (sawDisconnectedWhileSharing || (lastType != null && lastType != netState.type)) {
                        val recoveredFromDisconnect = sawDisconnectedWhileSharing
                        sawDisconnectedWhileSharing = false
                        relayEngine?.resetConnectionForNetworkChange(forceWhenActive = recoveredFromDisconnect)
                        relayWakeupChannel.trySend(Unit)
                    }
                    lastType = netState.type
                }
            }
        }
    }

    private var activeSessionRegistry: ReceiverRegistry? = null
    @Volatile
    private var activeRelayPeerFingerprint: String? = null
    private var ttlTimerJob: Job? = null
    private var serverJob: Job? = null
    private var relayJob: Job? = null
    private val relayWakeupChannel = Channel<Unit>(Channel.CONFLATED)
    private var pendingApprovalDeferred: CompletableDeferred<Boolean>? = null
    private val approvedPeerFingerprints = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val rejectedPeerFingerprints = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val lastReceiverProgressTime = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()
    private val stagedCacheFiles = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val cleanupMutex = Mutex()
    private val approvalMutex = Mutex()
    private val receiverSaveLock = Any()
    private var lastReceiverSaveJob: Job? = null
    @Volatile
    private var outgoingSharesDir: File? = null
    private var activePreparedFile: File? = null
    private var activeRelayZipFile: File? = null

    private data class SessionCleanupSnapshot(
        val batchDir: File?,
        val relayZip: File?,
        val stagedFiles: List<File>
    )

    /**
     * Ghi nhận tệp được sao chép vào thư mục tạm outgoing_shares để dọn dẹp an toàn sau phiên.
     */
    internal fun registerStagedCacheFile(file: File, sharesDir: File? = file.parentFile) {
        if (sharesDir != null && sharesDir.name == OUTGOING_SHARES_DIR) {
            outgoingSharesDir = sharesDir
        }
        stagedCacheFiles.add(file.absolutePath)
    }

    companion object {
        private const val OUTGOING_SHARES_DIR = "outgoing_shares"
    }

    /**
     * Cập nhật danh sách tệp tin được người dùng chọn (tương thích File cục bộ).
     */
    fun onFilesSelected(files: List<File>) {
        val sources = files.map { OutgoingFileSource.fromFile(it) }
        val totalBytes = files.sumOf { calculateTotalBytes(it) }
        _uiState.update {
            it.copy(
                selectedFiles = files,
                selectedSources = sources,
                totalBytes = totalBytes,
                errorMessage = null,
                errorResId = null
            )
        }
    }

    /**
     * Cập nhật danh sách nguồn tệp (Zero-Disk SAF Uri hoặc File cục bộ).
     */
    fun onSourcesSelected(sources: List<OutgoingFileSource>) {
        val totalBytes = sources.sumOf { it.sizeBytes }
        _uiState.update {
            it.copy(
                selectedSources = sources,
                selectedFiles = sources.mapNotNull { src -> src.localFile },
                totalBytes = totalBytes,
                errorMessage = null,
                errorResId = null
            )
        }
    }

    /**
     * Cập nhật thời gian sống (TTL) của phiên chia sẻ do người dùng lựa chọn.
     */
    fun setSelectedTtlSeconds(seconds: Long) {
        _uiState.update { it.copy(selectedTtlSeconds = seconds, remainingTtlSeconds = seconds) }
    }

    /**
     * Tiếp nhận danh sách Uri từ Android SAF (Sharesheet hoặc OpenMultipleDocuments).
     * Chỉ đọc metadata theo nguyên tắc Zero-Disk Staging (SDD Mục 4.5.3), không copy tệp hàng GB vào cache.
     */
    fun onUrisSelected(uris: List<android.net.Uri>, context: android.content.Context) {
        scope.launch(Dispatchers.IO) {
            val safGateway = (sourceContentReader as? com.filetransfer.app.core.storage.saf.SafStorageGateway)
                ?: com.filetransfer.app.core.storage.saf.SafStorageGateway(context)
            val resolvedSources = mutableListOf<OutgoingFileSource>()

            for (uri in uris) {
                val source = safGateway.querySource(uri) ?: continue
                if (source.sizeBytes >= 0L) {
                    resolvedSources.add(source)
                }
            }

            if (resolvedSources.isNotEmpty()) {
                val current = _uiState.value.selectedSources.toMutableList()
                current.addAll(resolvedSources)
                val distinct = current.distinctBy { it.id }
                withContext(Dispatchers.Main) {
                    onSourcesSelected(distinct)
                }
            }
        }
    }

    /**
     * Xóa một nguồn tệp khỏi danh sách đã chọn (và dọn nếu từng được đăng ký là staged cache file).
     */
    fun removeSelectedSource(source: OutgoingFileSource) {
        val updatedSources = _uiState.value.selectedSources.filterNot { it.id == source.id }
        val updatedFiles = updatedSources.mapNotNull { it.localFile }
        val totalBytes = updatedSources.sumOf { it.sizeBytes }
        _uiState.update {
            it.copy(
                selectedSources = updatedSources,
                selectedFiles = updatedFiles,
                totalBytes = totalBytes
            )
        }
        val local = source.localFile
        if (local != null && (stagedCacheFiles.remove(local.absolutePath) || isInsideOutgoingShares(local))) {
            scope.launch(Dispatchers.IO) {
                cleanupMutex.withLock {
                    wipeStagedFileAndEmptySubdir(local)
                }
            }
        }
    }

    /**
     * Xóa một tệp khỏi danh sách đã chọn và tiêu hủy bản sao tạm nếu nằm trong outgoing_shares.
     */
    fun removeSelectedFile(file: File) {
        val updatedSources = _uiState.value.selectedSources.filterNot {
            it.id == file.absolutePath || it.localFile?.absolutePath == file.absolutePath
        }
        val updatedFiles = _uiState.value.selectedFiles.filterNot { it.absolutePath == file.absolutePath }
        val totalBytes = if (updatedSources.isNotEmpty()) {
            updatedSources.sumOf { it.sizeBytes }
        } else {
            updatedFiles.sumOf { calculateTotalBytes(it) }
        }
        _uiState.update {
            it.copy(
                selectedSources = updatedSources,
                selectedFiles = updatedFiles,
                totalBytes = totalBytes
            )
        }
        if (stagedCacheFiles.remove(file.absolutePath) || isInsideOutgoingShares(file)) {
            scope.launch(Dispatchers.IO) {
                cleanupMutex.withLock {
                    wipeStagedFileAndEmptySubdir(file)
                }
            }
        }
    }

    /**
     * Dọn sạch toàn bộ danh sách tệp đã chọn và tiêu hủy các bản sao tạm trong outgoing_shares.
     */
    fun clearSelectedFiles() {
        val currentFiles = _uiState.value.selectedFiles
        _uiState.update {
            it.copy(
                selectedFiles = emptyList(),
                selectedSources = emptyList(),
                totalBytes = 0L
            )
        }
        val toWipe = currentFiles.filter { stagedCacheFiles.remove(it.absolutePath) || isInsideOutgoingShares(it) }
        if (toWipe.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                cleanupMutex.withLock {
                    toWipe.forEach { wipeStagedFileAndEmptySubdir(it) }
                }
            }
        }
    }

    private fun isInsideOutgoingShares(file: File): Boolean {
        val dir = outgoingSharesDir
        val parent = file.parentFile
        val grandParent = parent?.parentFile
        return (dir != null && (parent?.absolutePath == dir.absolutePath || grandParent?.absolutePath == dir.absolutePath)) ||
            parent?.name == OUTGOING_SHARES_DIR ||
            grandParent?.name == OUTGOING_SHARES_DIR
    }

    /**
     * Thay đổi chế độ phê duyệt thiết bị (Tự động hoặc Phê duyệt thủ công).
     */
    fun setApprovalMode(mode: ApprovalMode) {
        _uiState.update { it.copy(approvalMode = mode) }
        val currentSessionId = _uiState.value.sessionId
        if (currentSessionId.isNotBlank() && _uiState.value.isSharing) {
            scope.launch {
                manageApprovalModeUseCase(currentSessionId, mode)
            }
        }
    }

    /**
     * Khởi tạo phiên phát chia sẻ 1-N và tạo mã QR động.
     * Tự động phát hiện địa chỉ IPv4 Wi-Fi của thiết bị và tự động kích hoạt kênh kép LAN + Relay Server.
     */
    fun startSharingSession(
        senderIp: String? = null,
        senderPort: Int = LanTransferEngine.DEFAULT_LAN_PORT,
        activity: FragmentActivity? = null,
        onSessionCreated: ((String) -> Unit)? = null
    ): Job {
        val sources = _uiState.value.selectedSources.ifEmpty {
            _uiState.value.selectedFiles.map { OutgoingFileSource.fromFile(it) }
        }
        if (sources.isEmpty()) {
            _uiState.update {
                it.copy(
                    errorResId = R.string.msg_select_file_required,
                    errorMessage = "Vui lòng chọn ít nhất một tệp tin để chia sẻ"
                )
            }
            return Job().apply { complete() }
        }

        val isEmulator = NetworkConfig.isEmulator()

        return scope.launch {
            _uiState.update {
                it.copy(
                    isPreparingSession = true,
                    preparingStatusText = "Đang chuẩn bị kết nối…",
                    errorMessage = null,
                    errorResId = null
                )
            }
            // Tạo mã QR trực tiếp không yêu cầu xác thực vân tay/mã khóa màn hình
            val relayProbeDeferred = if (relayEngine != null) {
                async(Dispatchers.IO) {
                    if (isEmulator && NetworkConfig.detectedHostLanIp.isBlank()) {
                        NetworkConfig.autoDetectRelayHostFromEmulator()
                    }
                    val candidates = NetworkConfig.resolveRelayCandidatesWithDiscovery()
                    relayEngine.selectAvailableRelay(candidates)
                }
            } else {
                null
            }

            // Tự động lấy IPv4 LAN thực tế của thiết bị (Wi-Fi / Hotspot / Ethernet)
            val fallbackIp = NetworkConfig.DEFAULT_FALLBACK_IP
            val explicitSenderIp = senderIp?.trim()?.takeIf { it.isNotBlank() && it != fallbackIp }
            val explicitLanHost = NetworkConfig.DEFAULT_LAN_HOST.trim().takeIf {
                NetworkConfig.isUsableLanAdvertisedHost(it)
            }
            val localLanIp = if (explicitSenderIp == null && (!isEmulator || explicitLanHost == null)) {
                NetworkConfig.getLocalIpv4Address()
            } else {
                null
            }
            val verifiedSenderRelayUrl = relayProbeDeferred?.await()
            val resolvedIp = when {
                explicitSenderIp != null -> explicitSenderIp
                isEmulator && explicitLanHost != null -> explicitLanHost
                isEmulator && NetworkConfig.detectedHostLanIp.isNotBlank() -> NetworkConfig.detectedHostLanIp
                else -> localLanIp ?: fallbackIp
            }

            val relayAvailable = verifiedSenderRelayUrl != null
            val relayQrUrl = if (verifiedSenderRelayUrl != null) {
                NetworkConfig.resolveQrRelayUrl(verifiedSenderRelayUrl)
            } else {
                ""
            }
            val hasExplicitEmulatorLan = isEmulator && (explicitSenderIp != null || explicitLanHost != null)
            val lanEndpointUsable = NetworkConfig.isUsableLanAdvertisedHost(resolvedIp) && (!isEmulator || hasExplicitEmulatorLan)
            val primaryChannel = if (lanEngine != null && !lanEndpointUsable && relayAvailable) {
                TransferChannel.RELAY_E2EE
            } else {
                TransferChannel.DIRECT_LAN
            }

            if (lanEngine != null &&
                primaryChannel == TransferChannel.DIRECT_LAN &&
                !lanEndpointUsable
            ) {
                val netState = networkMonitor?.getCurrentNetworkState()
                val errMsg = when {
                    isEmulator ->
                        "Đang chạy trên máy ảo Android ($resolvedIp). Thiết bị khác không thể kết nối trực tiếp vào IP máy ảo khi chưa bật Relay Server hoặc cấu hình LAN_HOST."
                    netState?.type == NetworkType.CELLULAR ->
                        "Thiết bị đang dùng mạng di động (chưa có Wi-Fi/Điểm phát sóng để gửi trực tiếp) và kết nối qua máy chủ trung chuyển chưa sẵn sàng. Hãy bật Wi-Fi/Điểm phát sóng hoặc thử lại sau."
                    netState != null && !netState.isConnected ->
                        "Thiết bị chưa kết nối mạng. Hãy bật Wi-Fi hoặc Điểm phát sóng để chia sẻ trực tiếp."
                    else ->
                        "Chưa tìm thấy mạng Wi-Fi hoặc Điểm phát sóng để gửi trực tiếp. Hãy kết nối Wi-Fi/Điểm phát sóng rồi thử lại."
                }
                _uiState.update {
                    it.copy(
                        isPreparingSession = false,
                        preparingStatusText = null,
                        isSharing = false,
                        errorResId = null,
                        errorMessage = errMsg
                    )
                }
                return@launch
            }

            val sessionMaxReceivers = preferencesManager?.maxSessionReceivers?.value ?: _uiState.value.defaultMaxReceivers
            _uiState.update { it.copy(maxReceivers = sessionMaxReceivers) }

            val sessionRegistry = ReceiverRegistry(maxCapacity = sessionMaxReceivers)
            activeSessionRegistry = sessionRegistry

            var createdSessionId: String? = null
            try {
                val result = createSenderSessionUseCase.executeSources(
                    sources = sources,
                    senderIp = resolvedIp,
                    senderPort = senderPort,
                    approvalMode = _uiState.value.approvalMode,
                    channel = primaryChannel,
                    relayUrl = relayQrUrl,
                    ttlSeconds = _uiState.value.selectedTtlSeconds,
                    maxReceivers = sessionMaxReceivers,
                    onHashingProgress = { idx, total, fileName ->
                        _uiState.update {
                            it.copy(preparingStatusText = "Đang kiểm tra tệp $idx/$total: $fileName")
                        }
                    }
                )

                val sessionData = result.getOrThrow()
                val resolvedSources = sessionData.resolvedSources.ifEmpty { sources }
                createdSessionId = sessionData.session.sessionId

                approvedPeerFingerprints.clear()
                rejectedPeerFingerprints.clear()
                lastReceiverProgressTime.clear()
                relayEngine?.resetSenderPauseState()
                val rawQrText = sessionData.qrPayload.toQrString()
                val qrBitmap = withContext(Dispatchers.Default) {
                    try {
                        QrCodeBitmapGenerator.generateQrBitmap(rawQrText, AppConstants.UI.QR_CODE_SIZE_PX)
                    } catch (_: Throwable) {
                        null
                    }
                }

                // 1. Mở ServerSocket trên máy phát để lắng nghe kết nối từ máy nhận qua LAN
                val serverReadiness = startSenderServerJob(
                    sources = resolvedSources,
                    sessionId = sessionData.session.sessionId,
                    sessionToken = sessionData.session.sessionToken,
                    port = senderPort
                )
                if (primaryChannel == TransferChannel.DIRECT_LAN) {
                    val readinessResult = serverReadiness.await()
                    if (readinessResult.isFailure) {
                        throw (readinessResult.exceptionOrNull()
                            ?: IOException("Không thể khởi động ServerSocket LAN"))
                    }
                }

                // Chỉ phát QR sau khi TLS context và ServerSocket đã sẵn sàng.
                _uiState.update {
                    it.copy(
                        isPreparingSession = false,
                        preparingStatusText = null,
                        isSharing = true,
                        isPausedBySender = false,
                        isQrExpired = false,
                        isRelayAvailable = relayAvailable || relayEngine == null,
                        sessionId = sessionData.session.sessionId,
                        qrPayload = sessionData.qrPayload,
                        qrBitmap = qrBitmap,
                        remainingTtlSeconds = _uiState.value.selectedTtlSeconds,
                        receiverProgressMap = emptyMap(),
                        errorMessage = null,
                        errorResId = null
                    )
                }

                val serviceDocName = if (resolvedSources.size == 1) resolvedSources[0].fileName else "Bộ tệp (${resolvedSources.size} mục)"
                val initialIsLan = (primaryChannel == TransferChannel.DIRECT_LAN)
                serviceController?.startSession(
                    sessionId = sessionData.session.sessionId,
                    documentName = serviceDocName,
                    totalBytes = sessionData.session.totalBytes,
                    isLan = initialIsLan,
                    isSender = true
                )
                try {
                    serviceLauncher?.startService(
                        sessionId = sessionData.session.sessionId,
                        documentName = serviceDocName,
                        totalBytes = sessionData.session.totalBytes,
                        isLan = initialIsLan,
                        isSender = true
                    )
                } catch (_: Exception) {}

                // 2. Chỉ gắn kênh vào Server Go Relay khi đã xác thực Relay khả dụng
                if (relayEngine != null && verifiedSenderRelayUrl != null) {
                    startSenderRelayJob(
                        sources = resolvedSources,
                        sessionId = sessionData.session.sessionId,
                        sessionToken = sessionData.session.sessionToken,
                        relayUrl = verifiedSenderRelayUrl,
                        relayTicketSender = sessionData.qrPayload.relayTicketSender,
                        peerTicketHash = sessionData.qrPayload.peerTicketHash,
                        manifestJson = sessionData.session.manifestJson
                    )
                }

                startTtlTimer()
                onSessionCreated?.invoke(sessionData.session.sessionId)
            } catch (e: CancellationException) {
                throw e
            } catch (error: Throwable) {
                cleanupFailedSessionStartup(createdSessionId, error)
                val domainErr = DomainError.fromThrowable(error)
                _uiState.update {
                    it.copy(
                        isPreparingSession = false,
                        preparingStatusText = null,
                        isSharing = false,
                        errorResId = UiErrorMapper.mapToStringRes(domainErr),
                        errorMessage = if (domainErr is DomainError.GeneralException) domainErr.details else error.message
                    )
                }
            }
        }
    }

    private suspend fun cleanupFailedSessionStartup(sessionId: String?, error: Throwable) {
        serverJob?.cancel()
        serverJob = null
        relayJob?.cancel()
        relayJob = null
        activeSessionRegistry = null
        val prepared = activePreparedFile
        if (prepared != null && prepared.isDirectory &&
            prepared.name.startsWith(AppConstants.StorageDirectory.BATCH_DIR_PREFIX)
        ) {
            activePreparedFile = null
            runCatching { SafeFileDeleter.wipeDirectory(prepared) }
        } else {
            activePreparedFile = null
        }
        val relayZip = activeRelayZipFile
        if (relayZip != null) {
            activeRelayZipFile = null
            runCatching { SafeFileDeleter.wipeAndSanitizeFile(relayZip) }
        }
        if (!sessionId.isNullOrBlank()) {
            runCatching {
                transferRepository?.updateSessionStatus(
                    sessionId = sessionId,
                    status = SessionStatus.FAILED,
                    errorCode = error.message
                )
            }
        }
    }

    /**
     * Khởi chạy ServerSocket trong chế độ nền để tiếp nhận kết nối tải tệp P2P.
     */
    private fun startSenderServerJob(
        sources: List<OutgoingFileSource>,
        sessionId: String,
        sessionToken: String,
        port: Int
    ): CompletableDeferred<Result<Unit>> {
        val readiness = CompletableDeferred<Result<Unit>>()
        val engine = lanEngine
        if (engine == null) {
            // Giữ hành vi mock/UI-only của ViewModel khi chưa được cấp engine.
            readiness.complete(Result.success(Unit))
            return readiness
        }
        val ttlAcceptTimeoutMs = (_uiState.value.selectedTtlSeconds * 1000L)
            .coerceIn(AppConstants.Timeout.SERVER_SOCKET_ACCEPT_TIMEOUT_MS.toLong(), 3_600_000L)
            .toInt()
        serverJob?.cancel()
        serverJob = scope.launch(Dispatchers.IO) {
            val result = engine.startSenderServer(
                port = port,
                sessionToken = sessionToken,
                sources = sources,
                sessionId = sessionId,
                approvalMode = _uiState.value.approvalMode,
                onDeviceApproval = { peerProfile ->
                    handleDeviceApproval(peerProfile)
                },
                onPeerConnected = { peerProfile ->
                    if (activeRelayPeerFingerprint == peerProfile.fingerprint) {
                        activeRelayPeerFingerprint = null
                        relayEngine?.abortActivePeerAttemptForReconnect(peerProfile.fingerprint)
                    }
                    onDeviceConnectionRequested(peerProfile)
                },
                onClientProgress = { peerProfile, bytesTransferred, totalBytes, speed ->
                    onReceiverProgress(peerProfile, bytesTransferred, totalBytes, speed)
                },
                onClientCompleted = { peerProfile ->
                    onReceiverCompleted(peerProfile)
                },
                onClientFailed = { peerProfile, error ->
                    onReceiverFailed(peerProfile, error)
                },
                onClientStateChanged = { peerProfile, state ->
                    onReceiverStateChanged(peerProfile, state)
                },
                onClientPauseOriginChanged = { peerProfile, bySender, byReceiver ->
                    onReceiverPauseOriginChanged(peerProfile, bySender, byReceiver)
                },
                maxReceivers = _uiState.value.maxReceivers,
                serverTimeoutMs = ttlAcceptTimeoutMs,
                sharedRegistry = activeSessionRegistry,
                onReady = {
                    if (!readiness.isCompleted) readiness.complete(Result.success(Unit))
                },
                onStartupFailed = { error ->
                    if (!readiness.isCompleted) readiness.complete(Result.failure(error))
                }
            )
            // Bảo vệ trường hợp engine thất bại trước khi gọi callback startup.
            if (result.isFailure && !readiness.isCompleted) {
                readiness.complete(Result.failure(result.exceptionOrNull() ?: IOException("Không thể khởi động LAN server")))
            }
            if (_uiState.value.isSharing && _uiState.value.isQrExpired) {
                val reg = activeSessionRegistry
                val inFlight = reg?.getInFlightCount() ?: 0
                val inactiveTimedOut = reg?.isSessionInactive(AppConstants.Timeout.SESSION_INACTIVITY_TIMEOUT_MS) == true
                if (inFlight == 0 || inactiveTimedOut) {
                    val completed = reg?.getCompletedCount() ?: 0
                    finalizeBackgroundSharingSession(isExpired = completed < _uiState.value.maxReceivers)
                }
            }
        }
        return readiness
    }

    /**
     * Khởi chạy gắn kênh vào Server Go Relay để tiếp nhận máy nhận qua mạng Internet / NAT.
     */
    private fun startSenderRelayJob(
        sources: List<OutgoingFileSource>,
        sessionId: String,
        sessionToken: String,
        relayUrl: String,
        relayTicketSender: String = sessionToken,
        peerTicketHash: String = "",
        manifestJson: String = ""
    ) {
        val relay = relayEngine ?: return
        relayJob?.cancel()
        relayJob = scope.launch(Dispatchers.IO) {
            try {
                val totalSourceBytes = sources.sumOf { it.sizeBytes }
                val singleSha = if (sources.size == 1) sources[0].sha256 else ""
                val relaySession = TransferSession(
                    sessionId = sessionId,
                    sessionToken = sessionToken,
                    direction = TransferDirection.SENDER,
                    channel = TransferChannel.RELAY_E2EE,
                    peerDeviceModel = "",
                    peerFingerprint = "",
                    approvalMode = _uiState.value.approvalMode,
                    transferType = if (sources.size > 1) TransferType.BATCH_FILES else TransferType.SINGLE_FILE,
                    manifestJson = manifestJson.ifBlank { sources.firstOrNull()?.fileName.orEmpty() },
                    totalBytes = totalSourceBytes,
                    confirmedOffset = 0L,
                    tempFilePath = "",
                    expectedSha256 = singleSha,
                    status = SessionStatus.PENDING,
                    startedAt = System.currentTimeMillis()
                )

                var consecutiveRelayErrors = 0
                while (isActive && _uiState.value.isSharing && (_uiState.value.remainingTtlSeconds > 0 || (activeSessionRegistry?.getInFlightCount() ?: 0) > 0)) {
                    val completedSlots = activeSessionRegistry?.getCompletedCount() ?: 0
                    if (completedSlots >= _uiState.value.maxReceivers) {
                        lanEngine?.cancel()
                        break
                    }
                    var currentRelayPeer: DeviceProfile? = null
                    var peerFailureReported = false
                    try {
                        val remainingTtl = _uiState.value.remainingTtlSeconds.toInt()
                        val ttl = if (remainingTtl > 0) {
                            remainingTtl.coerceAtLeast(10)
                        } else {
                            (AppConstants.Timeout.SESSION_INACTIVITY_TIMEOUT_MS / 1000L).toInt()
                        }
                        relay.sendFileViaRelay(
                            relayWsUrl = relayUrl,
                            session = relaySession,
                            sources = sources,
                            expectedSha256 = singleSha,
                            relayAuthTicket = relayTicketSender.ifBlank { sessionToken },
                            peerTicketHash = peerTicketHash,
                            callback = object : TransferProgressCallback {
                                override fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {
                                    val peer = currentRelayPeer ?: return
                                    onReceiverProgress(peer, bytesTransferred, totalBytes, speedBytesPerSec)
                                }
                                override fun onCompleted(transferId: String, finalSha256: String) {
                                    val peer = currentRelayPeer ?: return
                                    activeSessionRegistry?.markCompleted(peer.fingerprint)
                                    onReceiverCompleted(peer)
                                }
                                override fun onError(errorCode: String, message: String) {
                                    val peer = currentRelayPeer ?: return
                                    peerFailureReported = true
                                    val isCancelByPeer = message.contains("CMD_CANCEL", ignoreCase = true) ||
                                        message.contains("hủy", ignoreCase = true)
                                    val isSecurityOrReject = errorCode == ErrorCode.ERR_DEVICE_REJECTED ||
                                        errorCode == ErrorCode.ERR_INVALID_CREDENTIAL ||
                                        errorCode == ErrorCode.ERR_SESSION_REVOKED ||
                                        errorCode == ErrorCode.ERR_SESSION_FULL ||
                                        errorCode == ErrorCode.ERR_MANIFEST_MISMATCH ||
                                        errorCode == ErrorCode.ERR_CRYPTO_TAMPERED ||
                                        errorCode == ErrorCode.ERR_CHECKSUM_MISMATCH
                                    if (isSecurityOrReject || isCancelByPeer) {
                                        activeSessionRegistry?.markFailed(peer.fingerprint)
                                        val err = when {
                                            errorCode == ErrorCode.ERR_DEVICE_REJECTED ->
                                                SecurityException("Đã từ chối thiết bị nhận")
                                            isCancelByPeer ->
                                                CancellationException("Máy nhận đã hủy phiên")
                                            else ->
                                                SecurityException(message.ifBlank { "Không gửi được tệp tới thiết bị này" })
                                        }
                                        onReceiverFailed(peer, err)
                                    } else {
                                        activeSessionRegistry?.markDisconnected(peer.fingerprint, null)
                                        onReceiverFailed(peer, IOException(message.ifBlank { "Mất kết nối Relay tạm thời" }))
                                    }
                                }
                                override fun onStateChanged(newState: TransferEngineState) {
                                    val peer = currentRelayPeer ?: return
                                    onReceiverStateChanged(peer, newState)
                                }
                                override fun onPauseOriginChanged(isPausedBySender: Boolean) {
                                    val peer = currentRelayPeer ?: return
                                    val existing = _uiState.value.receiverProgressMap[peer.fingerprint]
                                    val isPaused = existing?.status == ReceiverTransferStatus.PAUSED
                                    onReceiverPauseOriginChanged(
                                        peer,
                                        pausedBySender = isPausedBySender,
                                        pausedByReceiver = if (isPaused && !isPausedBySender) true else existing?.isPausedByReceiver == true
                                    )
                                }
                            },
                            ttlSeconds = ttl,
                            peerValidator = { peerAuth ->
                                val peerProfile = DeviceProfile(
                                    manufacturer = peerAuth.deviceManufacturer.ifBlank { "Android" },
                                    model = peerAuth.deviceModel.ifBlank { "Receiver Device" },
                                    fingerprint = peerAuth.deviceFingerprint
                                )
                                val admission = activeSessionRegistry?.requestAdmission(peerProfile)
                                when (admission) {
                                    is AdmissionResult.SessionFull -> {
                                        throw DomainError.SessionFull(maxCapacity = admission.maxCapacity)
                                    }
                                    is AdmissionResult.Rejected -> {
                                        if (admission.errorCode == ErrorCode.ERR_SESSION_EXPIRED) {
                                            throw DomainError.SessionExpired
                                        }
                                        throw DomainError.DeviceRejected
                                    }
                                    is AdmissionResult.Admitted, null -> {
                                        val isApproved = handleDeviceApproval(peerProfile)
                                        if (!isApproved) {
                                            activeSessionRegistry?.revoke(peerProfile.fingerprint)
                                        }
                                        isApproved
                                    }
                                }
                            },
                            onPeerConnected = { peerProfile ->
                                consecutiveRelayErrors = 0
                                currentRelayPeer = peerProfile
                                activeRelayPeerFingerprint = peerProfile.fingerprint
                                _uiState.update { it.copy(isRelayAvailable = true, relayDiagnosticNote = null) }
                                onDeviceConnectionRequested(peerProfile)
                            }
                        )
                        if (activeRelayPeerFingerprint == currentRelayPeer?.fingerprint) {
                            activeRelayPeerFingerprint = null
                        }
                        consecutiveRelayErrors = 0
                        _uiState.update { it.copy(isRelayAvailable = true, relayDiagnosticNote = null) }
                        val totalDone = activeSessionRegistry?.getCompletedCount() ?: 0
                        if (totalDone >= _uiState.value.maxReceivers) {
                            lanEngine?.cancel()
                            break
                        }
                    } catch (e: java.util.concurrent.CancellationException) {
                        if (activeRelayPeerFingerprint == currentRelayPeer?.fingerprint) {
                            activeRelayPeerFingerprint = null
                        }
                        break
                    } catch (e: Exception) {
                        val peer = currentRelayPeer
                        if (RelayClientEngine.isCryptoOrManifestTamperError(e)) {
                            if (peer != null && !peerFailureReported) {
                                peerFailureReported = true
                                activeSessionRegistry?.markFailed(peer.fingerprint)
                                onReceiverFailed(peer, e)
                            }
                            _uiState.update {
                                it.copy(
                                    isRelayAvailable = false,
                                    errorResId = R.string.err_0x306_manifest_mismatch,
                                    errorMessage = e.message,
                                    relayDiagnosticNote = e.message
                                )
                            }
                            break
                        }
                        val isRejection = RelayClientEngine.isNonRetryableSecurityRejection(e)
                        val isSessionFull = e.message?.contains(ErrorCode.ERR_SESSION_FULL) == true ||
                                e.message?.contains("0x105") == true ||
                                e.message?.contains("đã đầy", ignoreCase = true) == true
                        if (peer != null) {
                            if (activeRelayPeerFingerprint == peer.fingerprint) {
                                activeRelayPeerFingerprint = null
                            }
                            val supersededByLan = lanEngine?.hasActivePeer(peer.fingerprint) == true
                            if (!supersededByLan && !peerFailureReported) {
                                peerFailureReported = true
                                if (isRejection || isSessionFull) {
                                    activeSessionRegistry?.markFailed(peer.fingerprint)
                                    onReceiverFailed(peer, e)
                                } else {
                                    activeSessionRegistry?.markDisconnected(peer.fingerprint, null)
                                    onReceiverFailed(
                                        peer,
                                        IOException(e.message?.takeIf { it.isNotBlank() } ?: "Mất kết nối Relay tạm thời", e)
                                    )
                                }
                            }
                            consecutiveRelayErrors = 0
                        } else if (!isRejection && !isSessionFull && _uiState.value.isSharing) {
                            consecutiveRelayErrors++
                            _uiState.update {
                                it.copy(isRelayAvailable = false, relayDiagnosticNote = e.message)
                            }
                        } else {
                            consecutiveRelayErrors = 0
                        }
                    } finally {
                        activeRelayPeerFingerprint = null
                    }

                    if (isActive && _uiState.value.isSharing && (_uiState.value.remainingTtlSeconds > 0 || (activeSessionRegistry?.getInFlightCount() ?: 0) > 0)) {
                        val backoffMs = when {
                            consecutiveRelayErrors == 0 -> 500L
                            consecutiveRelayErrors == 1 -> 1000L
                            consecutiveRelayErrors == 2 -> 2500L
                            else -> 5000L
                        }
                        while (relayWakeupChannel.tryReceive().isSuccess) {}
                        withTimeoutOrNull(backoffMs) {
                            relayWakeupChannel.receive()
                        }
                    }
                }
                if (_uiState.value.isSharing && _uiState.value.isQrExpired && (activeSessionRegistry?.getInFlightCount() ?: 0) == 0) {
                    val completed = activeSessionRegistry?.getCompletedCount() ?: 0
                    finalizeBackgroundSharingSession(isExpired = completed < _uiState.value.maxReceivers)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(isRelayAvailable = false, relayDiagnosticNote = t.message)
                }
            }
        }
    }

    /**
     * Xử lý phê duyệt thiết bị (Auto Accept hoặc Manual Dialog có Session Cache & Mutex tuần tự hóa 1-N).
     */
    private suspend fun handleDeviceApproval(peerProfile: DeviceProfile): Boolean {
        if (approvedPeerFingerprints.contains(peerProfile.fingerprint)) {
            return true
        }
        if (rejectedPeerFingerprints.contains(peerProfile.fingerprint)) {
            return false
        }
        if (_uiState.value.approvalMode == ApprovalMode.AUTO_ACCEPT) {
            approvedPeerFingerprints.add(peerProfile.fingerprint)
            manageTrustedDevicesUseCase?.recordTrustedConnection(
                profile = peerProfile,
                sessionId = _uiState.value.sessionId,
                logAutoApproval = false
            )
            onDeviceConnectionRequested(peerProfile)
            return true
        }

        return approvalMutex.withLock {
            if (approvedPeerFingerprints.contains(peerProfile.fingerprint)) {
                return@withLock true
            }
            if (rejectedPeerFingerprints.contains(peerProfile.fingerprint)) {
                return@withLock false
            }
            if (_uiState.value.approvalMode == ApprovalMode.AUTO_ACCEPT) {
                approvedPeerFingerprints.add(peerProfile.fingerprint)
                manageTrustedDevicesUseCase?.recordTrustedConnection(
                    profile = peerProfile,
                    sessionId = _uiState.value.sessionId,
                    logAutoApproval = false
                )
                onDeviceConnectionRequested(peerProfile)
                return@withLock true
            }
            if (manageTrustedDevicesUseCase?.isDeviceTrusted(peerProfile.fingerprint) == true) {
                approvedPeerFingerprints.add(peerProfile.fingerprint)
                manageTrustedDevicesUseCase.recordTrustedConnection(
                    profile = peerProfile,
                    sessionId = _uiState.value.sessionId,
                    logAutoApproval = true
                )
                onDeviceConnectionRequested(peerProfile)
                return@withLock true
            }

            val deferred = CompletableDeferred<Boolean>()
            pendingApprovalDeferred = deferred
            _uiState.update { it.copy(pendingApprovalDevice = peerProfile) }
            val approved = try {
                deferred.await()
            } finally {
                if (pendingApprovalDeferred === deferred) {
                    pendingApprovalDeferred = null
                }
            }
            if (approved) {
                approvedPeerFingerprints.add(peerProfile.fingerprint)
            } else {
                rejectedPeerFingerprints.add(peerProfile.fingerprint)
            }
            approved
        }
    }

    /**
     * Bắt đầu đồng hồ đếm ngược hiệu lực mã QR (TTL do người dùng chọn).
     */
    private fun startTtlTimer() {
        ttlTimerJob?.cancel()
        ttlTimerJob = scope.launch {
            var timeLeft = _uiState.value.selectedTtlSeconds
            while (timeLeft > 0 && _uiState.value.isSharing) {
                delay(AppConstants.Timeout.COUNTDOWN_TICK_INTERVAL_MS)
                timeLeft--
                _uiState.update { it.copy(remainingTtlSeconds = timeLeft) }
            }
            if (timeLeft <= 0 && _uiState.value.isSharing) {
                activeSessionRegistry?.lockNewAdmissions()
                _uiState.update {
                    it.copy(
                        isQrExpired = true,
                        errorResId = R.string.msg_qr_expired,
                        errorMessage = null
                    )
                }

                val inFlightReceivers = activeSessionRegistry?.getInFlightCount() ?: 0
                // Chỉ đóng phiên khi KHÔNG còn thiết bị nào đang chờ duyệt / đang tải / tạm mất kết nối chờ resume
                if (inFlightReceivers == 0) {
                    finalizeBackgroundSharingSession(isExpired = true)
                }
            }
        }
    }

    private fun finalizeBackgroundSharingSession(isExpired: Boolean) {
        val sId = _uiState.value.sessionId
        ttlTimerJob?.cancel()
        ttlTimerJob = null
        serverJob?.cancel()
        serverJob = null
        relayJob?.cancel()
        relayJob = null
        pendingApprovalDeferred?.complete(false)
        pendingApprovalDeferred = null
        _uiState.update { it.copy(isSharing = false, pendingApprovalDevice = null) }
        serviceController?.notifyStateChanged(TransferEngineState.IDLE)
        try {
            serviceLauncher?.stopService()
        } catch (_: Exception) {}
        val pendingReceiverSave = synchronized(receiverSaveLock) { lastReceiverSaveJob }
        scope.launch(Dispatchers.IO) {
            lanEngine?.cancel()
            relayEngine?.cancel()
            runCatching { pendingReceiverSave?.join() }
            if (sId.isNotBlank()) {
                if (stopSharingSessionUseCase != null) {
                    stopSharingSessionUseCase(sId, isExpired = isExpired)
                } else if (transferRepository != null) {
                    StopSharingSessionUseCase(transferRepository)(sId, isExpired = isExpired)
                }
            }
        }
    }

    /**
     * Ghi nhận yêu cầu kết nối từ thiết bị nhận.
     */
    fun onDeviceConnectionRequested(device: DeviceProfile) {
        // Nếu thiết bị đã từng được duyệt (vừa duyệt qua onDeviceApproval hoặc là Reconnect)
        if (approvedPeerFingerprints.contains(device.fingerprint)) {
            saveSessionReceiver(device, SessionReceiverStatus.TRANSFERRING)
            val updatedList = _uiState.value.connectedDevices.toMutableList()
            if (updatedList.none { it.fingerprint == device.fingerprint }) {
                updatedList.add(device)
            }
            val updatedMap = _uiState.value.receiverProgressMap.toMutableMap()
            val existing = updatedMap[device.fingerprint]
            if (existing == null || existing.status == ReceiverTransferStatus.FAILED) {
                updatedMap[device.fingerprint] = ReceiverProgressInfo(
                    device = device,
                    bytesTransferred = existing?.bytesTransferred ?: 0L,
                    totalBytes = _uiState.value.totalBytes,
                    status = ReceiverTransferStatus.CONNECTING
                )
            }
            _uiState.update {
                it.copy(
                    pendingApprovalDevice = null,
                    connectedDevices = updatedList,
                    receiverProgressMap = updatedMap
                )
            }
            savePeerInfoToDatabase(device)
            return
        }

        // Nếu thiết bị đã bị từ chối
        if (rejectedPeerFingerprints.contains(device.fingerprint)) {
            return
        }

        // Thiết bị mới chưa qua duyệt trong phiên hiện tại
        val normalizedFp = com.filetransfer.app.domain.model.TrustedDevice.normalizeFingerprint(device.fingerprint)
        val isPreTrusted = _uiState.value.trustedDevicesByFingerprint.containsKey(normalizedFp)
        saveSessionReceiver(device, SessionReceiverStatus.TRANSFERRING)
        if (_uiState.value.approvalMode == ApprovalMode.MANUAL_APPROVAL && !isPreTrusted) {
            _uiState.update { it.copy(pendingApprovalDevice = device) }
        } else {
            // Tự động phê duyệt (AUTO_ACCEPT hoặc Thiết bị tin cậy đã lưu)
            approvedPeerFingerprints.add(device.fingerprint)
            if (isPreTrusted) {
                scope.launch(Dispatchers.IO) {
                    manageTrustedDevicesUseCase?.recordTrustedConnection(
                        profile = device,
                        sessionId = _uiState.value.sessionId,
                        logAutoApproval = false
                    )
                }
            }
            val updatedList = _uiState.value.connectedDevices.toMutableList()
            if (updatedList.none { it.fingerprint == device.fingerprint }) {
                updatedList.add(device)
            }
            val updatedMap = _uiState.value.receiverProgressMap.toMutableMap()
            val existing = updatedMap[device.fingerprint]
            if (existing == null || existing.status == ReceiverTransferStatus.FAILED) {
                updatedMap[device.fingerprint] = ReceiverProgressInfo(
                    device = device,
                    bytesTransferred = existing?.bytesTransferred ?: 0L,
                    totalBytes = _uiState.value.totalBytes,
                    status = ReceiverTransferStatus.CONNECTING
                )
            }
            _uiState.update {
                it.copy(
                    pendingApprovalDevice = null,
                    connectedDevices = updatedList,
                    receiverProgressMap = updatedMap
                )
            }
            savePeerInfoToDatabase(device)
        }
    }

    /**
     * Phê duyệt hoặc Từ chối thiết bị nhận đang chờ kết nối.
     */
    fun approvePendingDevice(
        device: DeviceProfile,
        accept: Boolean,
        trustForFuture: Boolean = false,
        alias: String = ""
    ) {
        val currentPending = _uiState.value.pendingApprovalDevice
        if (currentPending?.fingerprint == device.fingerprint) {
            val updatedList = _uiState.value.connectedDevices.toMutableList()
            val updatedMap = _uiState.value.receiverProgressMap.toMutableMap()
            if (accept && updatedList.none { it.fingerprint == device.fingerprint }) {
                updatedList.add(device)
                if (!updatedMap.containsKey(device.fingerprint)) {
                    updatedMap[device.fingerprint] = ReceiverProgressInfo(
                        device = device,
                        bytesTransferred = 0L,
                        totalBytes = _uiState.value.totalBytes,
                        status = ReceiverTransferStatus.CONNECTING
                    )
                }
            }
            if (accept) {
                approvedPeerFingerprints.add(device.fingerprint)
                savePeerInfoToDatabase(device)
                saveSessionReceiver(device, SessionReceiverStatus.TRANSFERRING)
                if (trustForFuture && manageTrustedDevicesUseCase != null) {
                    val sId = _uiState.value.sessionId
                    scope.launch(Dispatchers.IO) {
                        manageTrustedDevicesUseCase.trustDevice(
                            profile = device,
                            alias = alias,
                            sessionId = sId
                        )
                    }
                }
            } else {
                rejectedPeerFingerprints.add(device.fingerprint)
                saveSessionReceiver(device, SessionReceiverStatus.REJECTED, error = "Bị người gửi từ chối")
            }
            _uiState.update {
                it.copy(
                    pendingApprovalDevice = null,
                    connectedDevices = updatedList,
                    receiverProgressMap = updatedMap
                )
            }
            pendingApprovalDeferred?.complete(accept)
            pendingApprovalDeferred = null
        }
    }

    /**
     * Lưu thiết bị đang kết nối vào danh sách Thiết bị tin cậy cho các phiên chia sẻ sau.
     */
    fun trustConnectedDevice(device: DeviceProfile, alias: String = "") {
        val useCase = manageTrustedDevicesUseCase ?: return
        val sId = _uiState.value.sessionId
        scope.launch(Dispatchers.IO) {
            useCase.trustDevice(profile = device, alias = alias, sessionId = sId)
        }
    }

    /**
     * Gỡ thiết bị khỏi danh sách Thiết bị tin cậy (áp dụng cho các phiên sau).
     */
    fun untrustDevice(device: DeviceProfile) {
        val useCase = manageTrustedDevicesUseCase ?: return
        val sId = _uiState.value.sessionId
        val normalized = com.filetransfer.app.domain.model.TrustedDevice.normalizeFingerprint(device.fingerprint)
        val displayName = _uiState.value.trustedDevicesByFingerprint[normalized]?.displayName
            ?: com.filetransfer.app.domain.model.TrustedDevice.formatHardwareName(device.manufacturer, device.model)
        scope.launch(Dispatchers.IO) {
            useCase.removeDevice(
                fingerprint = device.fingerprint,
                displayName = displayName,
                sessionId = sId
            )
        }
    }

    private fun savePeerInfoToDatabase(device: DeviceProfile) {
        val sId = _uiState.value.sessionId
        if (sId.isNotBlank() && transferRepository != null) {
            val deviceName = if (device.model.contains(device.manufacturer, ignoreCase = true)) {
                device.model
            } else {
                "${device.manufacturer} ${device.model}".trim()
            }
            scope.launch {
                try {
                    transferRepository.updatePeerInfo(sId, deviceName, device.fingerprint)
                } catch (_: Exception) {}
            }
        }
    }

    private fun saveSessionReceiver(
        device: DeviceProfile,
        status: SessionReceiverStatus,
        bytes: Long = 0L,
        total: Long = _uiState.value.totalBytes,
        completed: Boolean = false,
        error: String? = null
    ) {
        val sId = _uiState.value.sessionId
        if (sId.isNotBlank() && transferRepository != null) {
            val channelSnapshot = _uiState.value.qrPayload?.channel ?: TransferChannel.DIRECT_LAN
            synchronized(receiverSaveLock) {
                val previousJob = lastReceiverSaveJob
                lastReceiverSaveJob = scope.launch(Dispatchers.IO) {
                    try {
                        previousJob?.join()
                        val receiver = SessionReceiver(
                            sessionId = sId,
                            receiverFingerprint = device.fingerprint,
                            deviceModel = device.model,
                            deviceManufacturer = device.manufacturer,
                            status = status,
                            channel = channelSnapshot,
                            bytesTransferred = bytes,
                            totalBytes = total,
                            connectedAt = System.currentTimeMillis(),
                            completedAt = if (completed) System.currentTimeMillis() else null,
                            errorMessage = error
                        )
                        transferRepository.upsertSessionReceiver(receiver)
                    } catch (_: Exception) {}
                }
            }
        }
    }

    fun onReceiverProgress(device: DeviceProfile, bytesTransferred: Long, totalBytes: Long, speed: Long = 0L) {
        val now = System.currentTimeMillis()
        val calculatedSpeed = if (speed > 0L) {
            speed
        } else {
            val prev = lastReceiverProgressTime[device.fingerprint]
            val s = if (prev != null && now > prev.second) {
                val deltaBytes = (bytesTransferred - prev.first).coerceAtLeast(0L)
                val deltaTimeSec = (now - prev.second) / 1000.0
                if (deltaTimeSec > 0) (deltaBytes / deltaTimeSec).toLong() else 0L
            } else 0L
            lastReceiverProgressTime[device.fingerprint] = Pair(bytesTransferred, now)
            s
        }

        _uiState.update { current ->
            val updatedMap = current.receiverProgressMap.toMutableMap()
            val existing = updatedMap[device.fingerprint]
            val resolvedTotal = if (totalBytes > 0L) totalBytes else current.totalBytes
            val isFinished = bytesTransferred >= resolvedTotal && resolvedTotal > 0L
            val keepPaused = !isFinished && existing?.status == ReceiverTransferStatus.PAUSED
            updatedMap[device.fingerprint] = ReceiverProgressInfo(
                device = device,
                bytesTransferred = bytesTransferred,
                totalBytes = resolvedTotal,
                speedBytesPerSec = if (isFinished || keepPaused) 0L else (if (calculatedSpeed > 0L) calculatedSpeed else existing?.speedBytesPerSec ?: 0L),
                status = when {
                    isFinished -> ReceiverTransferStatus.COMPLETED
                    keepPaused -> ReceiverTransferStatus.PAUSED
                    else -> ReceiverTransferStatus.TRANSFERRING
                }
            )
            val updatedDevices = current.connectedDevices.toMutableList()
            if (updatedDevices.none { it.fingerprint == device.fingerprint }) {
                updatedDevices.add(device)
            }
            current.copy(
                receiverProgressMap = updatedMap,
                connectedDevices = updatedDevices
            )
        }
        syncSenderNotificationProgress()
    }

    fun onReceiverCompleted(device: DeviceProfile) {
        lastReceiverProgressTime.remove(device.fingerprint)
        val currentTotal = _uiState.value.receiverProgressMap[device.fingerprint]?.totalBytes ?: _uiState.value.totalBytes
        saveSessionReceiver(device, SessionReceiverStatus.COMPLETED, bytes = currentTotal, total = currentTotal, completed = true)
        _uiState.update { current ->
            val updatedMap = current.receiverProgressMap.toMutableMap()
            val existing = updatedMap[device.fingerprint]
            val total = existing?.totalBytes ?: current.totalBytes
            updatedMap[device.fingerprint] = ReceiverProgressInfo(
                device = device,
                bytesTransferred = total,
                totalBytes = total,
                speedBytesPerSec = 0L,
                status = ReceiverTransferStatus.COMPLETED
            )
            current.copy(receiverProgressMap = updatedMap)
        }
        syncSenderNotificationProgress()

        // Nếu đã đạt giới hạn thiết bị nhận tối đa hoặc mã QR đã hết hạn và không còn máy đang tải, đóng nền an toàn
        val completedCount = activeSessionRegistry?.getCompletedCount() ?: 0
        val inFlightCount = activeSessionRegistry?.getInFlightCount() ?: 0
        if ((completedCount >= _uiState.value.maxReceivers && inFlightCount == 0) ||
            (_uiState.value.isQrExpired && inFlightCount == 0)
        ) {
            finalizeBackgroundSharingSession(isExpired = _uiState.value.isQrExpired && completedCount < _uiState.value.maxReceivers)
        }
    }

    fun onReceiverStateChanged(device: DeviceProfile, state: TransferEngineState) {
        val mapped = when (state) {
            TransferEngineState.PAUSED -> ReceiverTransferStatus.PAUSED
            TransferEngineState.VERIFYING -> ReceiverTransferStatus.VERIFYING
            TransferEngineState.TRANSFERRING -> ReceiverTransferStatus.TRANSFERRING
            else -> return
        }
        _uiState.update { current ->
            val updatedMap = current.receiverProgressMap.toMutableMap()
            val existing = updatedMap[device.fingerprint] ?: return@update current
            if (existing.status == ReceiverTransferStatus.COMPLETED || existing.status == ReceiverTransferStatus.FAILED) {
                return@update current
            }
            updatedMap[device.fingerprint] = existing.copy(
                speedBytesPerSec = if (mapped == ReceiverTransferStatus.TRANSFERRING) existing.speedBytesPerSec else 0L,
                status = mapped,
                isPausedBySender = if (mapped == ReceiverTransferStatus.PAUSED) current.isPausedBySender else false,
                isPausedByReceiver = when (mapped) {
                    ReceiverTransferStatus.PAUSED -> if (!current.isPausedBySender) true else existing.isPausedByReceiver
                    else -> false
                },
                isRetryableDisconnect = false
            )
            current.copy(receiverProgressMap = updatedMap)
        }
        syncSenderNotificationProgress()
    }

    fun onReceiverPauseOriginChanged(device: DeviceProfile, pausedBySender: Boolean, pausedByReceiver: Boolean) {
        _uiState.update { current ->
            val updatedMap = current.receiverProgressMap.toMutableMap()
            val existing = updatedMap[device.fingerprint] ?: return@update current
            if (existing.status == ReceiverTransferStatus.COMPLETED || existing.status == ReceiverTransferStatus.FAILED) {
                return@update current
            }
            val anyPaused = pausedBySender || pausedByReceiver
            updatedMap[device.fingerprint] = existing.copy(
                status = if (anyPaused) ReceiverTransferStatus.PAUSED else ReceiverTransferStatus.TRANSFERRING,
                speedBytesPerSec = if (anyPaused) 0L else existing.speedBytesPerSec,
                isPausedBySender = pausedBySender,
                isPausedByReceiver = pausedByReceiver
            )
            current.copy(receiverProgressMap = updatedMap)
        }
        syncSenderNotificationProgress()
    }

    fun togglePauseResume() {
        val currentState = _uiState.value
        val hasPausedOrTransferring = currentState.receiverProgressMap.values.any {
            it.status == ReceiverTransferStatus.PAUSED || it.status == ReceiverTransferStatus.TRANSFERRING
        }
        if (!hasPausedOrTransferring && !currentState.isPausedBySender) return
        val shouldResume = currentState.isPausedBySender
        scope.launch(Dispatchers.IO) {
            if (shouldResume) {
                lanEngine?.resume()
                relayEngine?.resume()
            } else {
                lanEngine?.pause()
                relayEngine?.pause()
            }
        }
        _uiState.update { current ->
            val nextSenderPaused = !shouldResume
            val updatedMap = current.receiverProgressMap.mapValues { (_, info) ->
                if (info.status == ReceiverTransferStatus.TRANSFERRING || info.status == ReceiverTransferStatus.PAUSED) {
                    if (shouldResume) {
                        // Khi người gửi mở khóa toàn phiên: máy nhận nào đã tự tạm dừng từ trước vẫn giữ trạng thái tạm dừng riêng
                        val stillSelfPaused = info.isPausedByReceiver
                        info.copy(
                            status = if (stillSelfPaused) ReceiverTransferStatus.PAUSED else ReceiverTransferStatus.TRANSFERRING,
                            isPausedBySender = false,
                            isPausedByReceiver = stillSelfPaused,
                            speedBytesPerSec = if (stillSelfPaused) 0L else info.speedBytesPerSec
                        )
                    } else {
                        info.copy(
                            status = ReceiverTransferStatus.PAUSED,
                            isPausedBySender = true,
                            speedBytesPerSec = 0L
                        )
                    }
                } else {
                    info
                }
            }
            current.copy(
                isPausedBySender = nextSenderPaused,
                receiverProgressMap = updatedMap
            )
        }
        syncSenderNotificationProgress()
    }

    fun onReceiverFailed(device: DeviceProfile, error: Throwable) {
        lastReceiverProgressTime.remove(device.fingerprint)
        val isCancelByPeer = error is CancellationException ||
            error.message?.contains("hủy", ignoreCase = true) == true ||
            error.message?.contains("CANCEL", ignoreCase = true) == true
        val isSecurityOrReject = error is SecurityException ||
            error is DomainError ||
            RelayClientEngine.isNonRetryableSecurityRejection(error)
        val isRetryableDisconnect = !isCancelByPeer && !isSecurityOrReject
        val friendlyMessage = when {
            isCancelByPeer -> "Máy nhận đã hủy phiên truyền"
            isRetryableDisconnect -> "Tạm gián đoạn kết nối — Chờ máy nhận nối lại"
            error.message?.contains("từ chối", ignoreCase = true) == true || error is DomainError.DeviceRejected ->
                "Đã từ chối thiết bị nhận"
            else -> error.message?.takeIf { it.isNotBlank() } ?: "Không gửi được tệp tới thiết bị này"
        }
        saveSessionReceiver(device, SessionReceiverStatus.FAILED, error = friendlyMessage)
        _uiState.update { current ->
            val updatedMap = current.receiverProgressMap.toMutableMap()
            val existing = updatedMap[device.fingerprint]
            updatedMap[device.fingerprint] = ReceiverProgressInfo(
                device = device,
                bytesTransferred = existing?.bytesTransferred ?: 0L,
                totalBytes = existing?.totalBytes ?: current.totalBytes,
                speedBytesPerSec = 0L,
                status = ReceiverTransferStatus.FAILED,
                errorMessage = friendlyMessage,
                isRetryableDisconnect = isRetryableDisconnect
            )
            current.copy(receiverProgressMap = updatedMap)
        }
        syncSenderNotificationProgress()

        // Nếu mã QR đã hết hạn hiệu lực và không còn thiết bị nào đang tải dở, tự động đóng phiên
        val inFlightCount = activeSessionRegistry?.getInFlightCount() ?: 0
        if (_uiState.value.isQrExpired && inFlightCount == 0) {
            finalizeBackgroundSharingSession(isExpired = true)
        }
    }

    private fun snapshotSessionFilesToWipe(): SessionCleanupSnapshot {
        val batchDir = activePreparedFile?.takeIf {
            it.isDirectory && it.name.startsWith(AppConstants.StorageDirectory.BATCH_DIR_PREFIX)
        }
        val relayZip = activeRelayZipFile
        val stagedSnapshot = stagedCacheFiles.toList()
        stagedSnapshot.forEach { stagedCacheFiles.remove(it) }
        activePreparedFile = null
        activeRelayZipFile = null
        lastReceiverProgressTime.clear()
        return SessionCleanupSnapshot(
            batchDir = batchDir,
            relayZip = relayZip,
            stagedFiles = stagedSnapshot.map { File(it) }
        )
    }

    private fun wipeStagedFileAndEmptySubdir(file: File) {
        SafeFileDeleter.wipeAndSanitizeFile(file)
        val parent = file.parentFile
        if (parent != null && parent.parentFile?.name == OUTGOING_SHARES_DIR && (parent.listFiles()?.isEmpty() == true)) {
            parent.delete()
        }
    }

    private suspend fun wipeSnapshotSafely(snapshot: SessionCleanupSnapshot) {
        cleanupMutex.withLock {
            try {
                snapshot.batchDir?.let { dir ->
                    SafeFileDeleter.wipeDirectory(dir)
                }
                snapshot.relayZip?.let { zip ->
                    if (zip.exists()) {
                        SafeFileDeleter.wipeAndSanitizeFile(zip)
                    }
                }
                snapshot.stagedFiles.forEach { staged ->
                    wipeStagedFileAndEmptySubdir(staged)
                }
            } catch (_: Exception) {}
        }
    }

    /**
     * Người gửi chủ động thu hồi (revoke) quyền kết nối của một thiết bị nhận khỏi phiên chia sẻ.
     * Thao tác này giải phóng 1 slot trong ReceiverRegistry để cho phép thiết bị khác kết nối,
     * theo đúng đặc tả kiến trúc v2.2.
     */
    fun revokeReceiver(fingerprint: String) {
        activeSessionRegistry?.revoke(fingerprint)
        val wasActiveRelayPeer = (activeRelayPeerFingerprint == fingerprint)
        if (wasActiveRelayPeer) {
            activeRelayPeerFingerprint = null
        }
        approvedPeerFingerprints.remove(fingerprint)
        rejectedPeerFingerprints.add(fingerprint)
        lastReceiverProgressTime.remove(fingerprint)
        _uiState.update { current ->
            val updatedDevices = current.connectedDevices.filterNot { it.fingerprint == fingerprint }
            val updatedMap = current.receiverProgressMap.toMutableMap()
            updatedMap.remove(fingerprint)
            current.copy(
                connectedDevices = updatedDevices,
                receiverProgressMap = updatedMap
            )
        }
        scope.launch(Dispatchers.IO) {
            lanEngine?.revokeReceiver(fingerprint)
            val relayRevoked = relayEngine?.revokeReceiver(fingerprint) == true
            if (wasActiveRelayPeer && !relayRevoked) {
                relayEngine?.cancel()
            }
        }
    }

    /**
     * Dừng và đóng phiên phát tệp.
     */
    fun stopSharingSession(onStopped: (() -> Unit)? = null): Job {
        val sessionId = _uiState.value.sessionId
        ttlTimerJob?.cancel()
        serverJob?.cancel()
        serverJob = null
        relayJob?.cancel()
        relayJob = null
        pendingApprovalDeferred?.complete(false)
        pendingApprovalDeferred = null
        approvedPeerFingerprints.clear()
        rejectedPeerFingerprints.clear()
        serviceController?.notifyStateChanged(TransferEngineState.IDLE)
        try {
            serviceLauncher?.stopService()
        } catch (_: Exception) {}

        val cleanupSnapshot = snapshotSessionFilesToWipe()
        val stagedSnapshot = cleanupSnapshot.stagedFiles.map { it.absolutePath }.toSet()
        activeSessionRegistry = null
        _uiState.update { current ->
            val remainingSelected = current.selectedFiles.filterNot {
                stagedSnapshot.contains(it.absolutePath) || isInsideOutgoingShares(it)
            }
            val remainingSources = current.selectedSources.filterNot { src ->
                val f = src.localFile
                f != null && (stagedSnapshot.contains(f.absolutePath) || isInsideOutgoingShares(f))
            }
            current.copy(
                selectedFiles = remainingSelected,
                selectedSources = remainingSources,
                totalBytes = if (remainingSources.isNotEmpty()) remainingSources.sumOf { it.sizeBytes } else remainingSelected.sumOf { calculateTotalBytes(it) },
                isPreparingSession = false,
                preparingStatusText = null,
                isSharing = false,
                isPausedBySender = false,
                isQrExpired = false,
                sessionId = "",
                qrBitmap = null,
                qrPayload = null,
                pendingApprovalDevice = null,
                connectedDevices = emptyList(),
                receiverProgressMap = emptyMap(),
                maxReceivers = current.defaultMaxReceivers,
                isRelayAvailable = true,
                relayDiagnosticNote = null
            )
        }
        onStopped?.invoke()
        val pendingReceiverSave = synchronized(receiverSaveLock) { lastReceiverSaveJob }
        return scope.launch(Dispatchers.IO) {
            lanEngine?.cancel()
            relayEngine?.cancel()
            wipeSnapshotSafely(cleanupSnapshot)
            runCatching { pendingReceiverSave?.join() }
            if (sessionId.isNotBlank()) {
                if (stopSharingSessionUseCase != null) {
                    stopSharingSessionUseCase(sessionId, isExpired = false)
                } else if (transferRepository != null) {
                    val stopUseCase = StopSharingSessionUseCase(transferRepository)
                    stopUseCase(sessionId, isExpired = false)
                } else {
                    cancelTransferSessionUseCase(sessionId)
                }
            }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null, errorResId = null) }
    }

    /**
     * Đánh thức ngầm máy chủ Relay từ xa (1 lần GET /health không hiển thị UI) khi người dùng mở màn Gửi tệp.
     * Tự động bỏ qua nếu server đã xác nhận thức trong cooldown (kể cả sau khi thoát app vào lại).
     */
    fun wakeUpRemoteRelayIfNeeded(context: android.content.Context) {
        if (relayEngine == null) return
        val appContext = context.applicationContext ?: context
        scope.launch(Dispatchers.IO) {
            NetworkConfig.wakeUpRemoteRelayIfNeeded(appContext)
        }
    }

    private fun syncSenderNotificationProgress() {
        val controller = serviceController ?: return
        val state = _uiState.value
        if (!state.isSharing) return

        val inFlight = state.receiverProgressMap.values.filter {
            it.status == ReceiverTransferStatus.TRANSFERRING ||
                it.status == ReceiverTransferStatus.VERIFYING ||
                it.status == ReceiverTransferStatus.PAUSED
        }
        val isActiveRelay = activeRelayPeerFingerprint != null &&
            inFlight.any { it.device.fingerprint == activeRelayPeerFingerprint }
        controller.updateChannel(isLan = !isActiveRelay)

        if (inFlight.isEmpty()) {
            // Không phát COMPLETED/FAILED trong phiên 1-N khi đang tiếp tục chia sẻ cho các máy khác
            controller.notifyStateChanged(TransferEngineState.CONNECTING)
            return
        }

        val totalSum = inFlight.sumOf { info ->
            if (info.totalBytes > 0L) info.totalBytes else state.totalBytes
        }.coerceAtLeast(state.totalBytes)
        val bytesSum = inFlight.sumOf { it.bytesTransferred }.coerceAtMost(totalSum.coerceAtLeast(0L))
        val speedSum = inFlight.sumOf { it.speedBytesPerSec }
        val allPaused = state.isPausedBySender || inFlight.all { it.status == ReceiverTransferStatus.PAUSED }

        controller.notifyProgress(
            bytesTransferred = bytesSum,
            totalBytes = totalSum,
            speedBytesPerSec = if (allPaused) 0L else speedSum
        )
        if (allPaused) {
            controller.notifyStateChanged(TransferEngineState.PAUSED)
        }
    }

    private fun calculateTotalBytes(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return 0L
    }

    override fun onCleared() {
        super.onCleared()
        ttlTimerJob?.cancel()
        serverJob?.cancel()
        relayJob?.cancel()
        pendingApprovalDeferred?.complete(false)
        pendingApprovalDeferred = null
        try {
            serviceLauncher?.stopService()
        } catch (_: Exception) {}
        val cleanupSnapshot = snapshotSessionFilesToWipe()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            lanEngine?.cancel()
            relayEngine?.cancel()
            wipeSnapshotSafely(cleanupSnapshot)
        }
    }
}
