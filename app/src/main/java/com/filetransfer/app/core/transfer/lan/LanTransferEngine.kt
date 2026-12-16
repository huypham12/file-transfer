package com.filetransfer.app.core.transfer.lan

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.network.tls.TlsContextFactory
import com.filetransfer.app.core.network.tls.TlsSecureChannel
import com.filetransfer.app.core.network.tls.TlsSocketFactory
import com.filetransfer.app.core.network.transport.TcpByteTransport
import com.filetransfer.app.core.platform.storage.IStorageAuditor
import com.filetransfer.app.core.platform.storage.StatFsStorageAuditor
import com.filetransfer.app.core.protocol.ChunkAckPayload
import com.filetransfer.app.core.protocol.ChunkFrame
import com.filetransfer.app.core.protocol.ConnectAcceptedPayload
import com.filetransfer.app.core.protocol.ConnectPendingPayload
import com.filetransfer.app.core.protocol.ConnectRequestPayload
import com.filetransfer.app.core.protocol.ControlSignalPayload
import com.filetransfer.app.core.protocol.DataChunkPayload
import com.filetransfer.app.core.protocol.ErrorAlertPayload
import com.filetransfer.app.core.protocol.FrameSerializer
import com.filetransfer.app.core.protocol.ManifestItemPayload
import com.filetransfer.app.core.protocol.RequestStreamPayload
import com.filetransfer.app.core.protocol.VerifyResultPayload
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.security.keystore.IKeyManager
import com.filetransfer.app.core.security.keystore.SoftwareKeyManager
import com.filetransfer.app.core.security.sanitizer.FileRiskInspector
import com.filetransfer.app.core.security.sanitizer.FilenameSanitizer
import com.filetransfer.app.core.security.sanitizer.SafeLogger
import com.filetransfer.app.core.storage.saf.SafeFileDeleter
import com.filetransfer.app.core.transfer.SequentialBatchStreamer
import com.filetransfer.app.core.transfer.SharedTransferTempFiles
import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.core.transfer.TransferProgressCallback
import com.filetransfer.app.core.transfer.buffer.BufferPoolManager
import com.filetransfer.app.core.transfer.checkpoint.CheckpointTracker
import com.filetransfer.app.data.local.db.dao.TransferSessionDao
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.model.ISourceContentReader
import com.filetransfer.app.domain.model.LocalFileSourceContentReader
import com.filetransfer.app.domain.model.OutgoingFileSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Ngoại lệ chuyên biệt đánh dấu không thể thiết lập kết nối TCP tới thiết bị gửi trên LAN
 * (chỉ phát sinh ở bước TCP connect, tách bạch hoàn toàn với Read timeout khi chờ Manual Approval
 * hoặc lỗi bảo mật để kích hoạt Relay fallback chính xác — ADR-09 / Phase 5).
 */
class LanConnectUnreachableException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Động cơ Truyền tải Tệp tin mạng LAN 1-N bảo mật chuẩn TLS mTLS (`ADR-03 [T1]`, `ADR-05`, `ADR-06`).
 *
 * - 100% khung tin điều khiển và dữ liệu (`0x01..0x09`) được bảo vệ bởi TLS Record Layer (`TlsSecureChannel`).
 * - Receiver ghim cứng SHA-256 chứng chỉ Sender (`fp` từ QR v2) chống Active MitM trên LAN.
 * - Sender xác thực danh tính thiết bị Receiver (`fp_R`) trực tiếp từ chứng chỉ mTLS đã kiểm chứng bởi TLS engine.
 * - Xác thực `sessionToken` theo thời gian hằng (constant-time) bên trong kênh TLS, không ghi lộ token vào lỗi/log.
 */
class LanTransferEngine(
    private val bufferPool: BufferPoolManager = BufferPoolManager(),
    private val socketFactory: TlsSocketFactory = TlsSocketFactory(),
    private val serializer: FrameSerializer = FrameSerializer(),
    private val keyManager: IKeyManager = SoftwareKeyManager(),
    private val sessionDao: TransferSessionDao? = null,
    private val storageAuditor: IStorageAuditor = StatFsStorageAuditor(),
    private val sourceReader: ISourceContentReader? = null
) {
    companion object {
        const val DEFAULT_SERVER_TIMEOUT_MS = AppConstants.Timeout.SERVER_SOCKET_ACCEPT_TIMEOUT_MS
        val DEFAULT_LAN_PORT = com.filetransfer.app.core.platform.network.NetworkConfig.DEFAULT_LAN_PORT
    }

    private var activeServerSocket: ServerSocket? = null
    private var activeSocket: Socket? = null
    private var activeReceiverChannel: TlsSecureChannel? = null
    private val activeSockets = ConcurrentHashMap<String, Socket>()
    private val activeChannels = ConcurrentHashMap<String, TlsSecureChannel>()
    private val activeProfiles = ConcurrentHashMap<String, DeviceProfile>()
    private val clientPauseFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val receiverRegistry = ReceiverRegistry(maxCapacity = AppConstants.FlowControl.MAX_SESSION_RECEIVERS)
    private var activeSessionRegistry: ReceiverRegistry? = null
    @Volatile
    private var activeClientStateListener: ((DeviceProfile, TransferEngineState) -> Unit)? = null
    @Volatile
    private var activeClientPauseOriginListener: ((DeviceProfile, Boolean, Boolean) -> Unit)? = null
    @Volatile
    private var activeReceiverCallback: TransferProgressCallback? = null
    private val isSenderRole = AtomicBoolean(false)
    private val senderPaused = AtomicBoolean(false)
    private val pausedBySender = AtomicBoolean(false)
    private val pausedByLocalReceiver = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val isCancelled = AtomicBoolean(false)
    private val controlIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var currentState: TransferEngineState = TransferEngineState.IDLE

    fun getState(): TransferEngineState = currentState

    private fun runControlIo(block: () -> Unit) {
        val isAndroidMainThread = runCatching {
            android.os.Looper.getMainLooper()?.thread === Thread.currentThread()
        }.getOrDefault(false)
        if (isAndroidMainThread) {
            controlIoScope.launch { runCatching(block) }
        } else {
            runCatching(block)
        }
    }

    /** Trả về dấu vân tay SHA-256 (32B) chứng chỉ X.509 thiết bị hiện tại dùng cho TLS mTLS. */
    fun getLocalCertSha256(): ByteArray {
        if (!keyManager.hasKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)) {
            keyManager.generateDeviceKeyPair()
        }
        return keyManager.getDeviceCertificateSha256(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)
            ?: throw IllegalStateException("Không thể lấy SHA-256 chứng chỉ thiết bị")
    }

    private fun syncReceiverPauseState() {
        val pausedByS = pausedBySender.get()
        val pausedByR = pausedByLocalReceiver.get()
        val nowPaused = pausedByS || pausedByR
        isPaused.set(nowPaused)
        if (nowPaused) {
            currentState = TransferEngineState.PAUSED
        } else if (currentState == TransferEngineState.PAUSED) {
            currentState = TransferEngineState.TRANSFERRING
        }
        activeReceiverCallback?.onStateChanged(currentState)
        activeReceiverCallback?.onPauseOriginChanged(pausedByS)
    }

    private fun applyRemotePause(reasonCode: Int = ControlSignalPayload.REASON_UNSPECIFIED) {
        if (reasonCode == ControlSignalPayload.REASON_SENDER_PAUSE) {
            pausedBySender.set(true)
        } else {
            pausedByLocalReceiver.set(true)
        }
        syncReceiverPauseState()
    }

    private fun applyRemoteResume(reasonCode: Int = ControlSignalPayload.REASON_UNSPECIFIED) {
        if (reasonCode == ControlSignalPayload.REASON_SENDER_PAUSE) {
            pausedBySender.set(false)
        } else if (reasonCode == ControlSignalPayload.REASON_RECEIVER_PAUSE) {
            pausedByLocalReceiver.set(false)
        } else {
            pausedBySender.set(false)
            pausedByLocalReceiver.set(false)
        }
        syncReceiverPauseState()
    }

    fun pause() {
        val actingAsSender = isSenderRole.get() || activeChannels.isNotEmpty()
        if (actingAsSender) {
            senderPaused.set(true)
            isPaused.set(true)
            currentState = TransferEngineState.PAUSED
            activeClientStateListener?.let { listener ->
                activeProfiles.values.forEach { listener(it, TransferEngineState.PAUSED) }
            }
            activeClientPauseOriginListener?.let { listener ->
                activeProfiles.forEach { (fp, prof) ->
                    listener(prof, true, clientPauseFlags[fp]?.get() == true)
                }
            }
            val channelsSnapshot = ArrayList(activeChannels.values)
            runControlIo {
                val frame = serializer.buildControlSignalFrame(
                    1,
                    ControlSignalPayload(
                        command = ControlSignalPayload.CMD_PAUSE,
                        reasonCode = ControlSignalPayload.REASON_SENDER_PAUSE
                    )
                )
                channelsSnapshot.forEach { ch -> runCatching { ch.sendFrame(frame) } }
            }
        } else {
            pausedByLocalReceiver.set(true)
            syncReceiverPauseState()
            val recvChannel = activeReceiverChannel
            runControlIo {
                val frame = serializer.buildControlSignalFrame(
                    1,
                    ControlSignalPayload(
                        command = ControlSignalPayload.CMD_PAUSE,
                        reasonCode = ControlSignalPayload.REASON_RECEIVER_PAUSE
                    )
                )
                runCatching { recvChannel?.sendFrame(frame) }
            }
        }
    }

    fun resume() {
        val actingAsSender = isSenderRole.get() || activeChannels.isNotEmpty()
        if (actingAsSender) {
            senderPaused.set(false)
            val anyClientSelfPaused = activeChannels.keys.any { fp -> clientPauseFlags[fp]?.get() == true }
            isPaused.set(anyClientSelfPaused && activeChannels.keys.all { fp -> clientPauseFlags[fp]?.get() == true })
            if (!isPaused.get()) {
                currentState = TransferEngineState.TRANSFERRING
            }
            activeProfiles.forEach { (fp, prof) ->
                val selfPaused = clientPauseFlags[fp]?.get() == true
                val nextState = if (selfPaused) TransferEngineState.PAUSED else TransferEngineState.TRANSFERRING
                activeClientStateListener?.invoke(prof, nextState)
                activeClientPauseOriginListener?.invoke(prof, false, selfPaused)
            }
            val channelsSnapshot = ArrayList(activeChannels.values)
            runControlIo {
                val frame = serializer.buildControlSignalFrame(
                    1,
                    ControlSignalPayload(
                        command = ControlSignalPayload.CMD_RESUME,
                        reasonCode = ControlSignalPayload.REASON_SENDER_PAUSE
                    )
                )
                channelsSnapshot.forEach { ch -> runCatching { ch.sendFrame(frame) } }
            }
        } else {
            if (pausedBySender.get()) {
                // Người gửi đang khóa tạm dừng toàn phiên: máy nhận không được phép tự mở khóa
                syncReceiverPauseState()
                return
            }
            pausedByLocalReceiver.set(false)
            syncReceiverPauseState()
            val recvChannel = activeReceiverChannel
            runControlIo {
                val frame = serializer.buildControlSignalFrame(
                    1,
                    ControlSignalPayload(
                        command = ControlSignalPayload.CMD_RESUME,
                        reasonCode = ControlSignalPayload.REASON_RECEIVER_PAUSE
                    )
                )
                runCatching { recvChannel?.sendFrame(frame) }
            }
        }
    }

    fun cancel() {
        isCancelled.set(true)
        currentState = TransferEngineState.CANCELLED
        val recvChannel = activeReceiverChannel
        activeReceiverChannel = null
        val singleSocket = activeSocket
        val channelsSnapshot = ArrayList(activeChannels.values)
        activeChannels.clear()
        val socketsSnapshot = ArrayList(activeSockets.values)
        activeSockets.clear()
        getReceiverRegistry().clearAll()
        val serverSock = activeServerSocket
        activeServerSocket = null

        runControlIo {
            recvChannel?.sendControlFrameBestEffortAndClose(
                serializer.buildControlSignalFrame(1, ControlSignalPayload(ControlSignalPayload.CMD_CANCEL))
            )
            runCatching { singleSocket?.close() }
            channelsSnapshot.forEach { ch ->
                ch.sendControlFrameBestEffortAndClose(
                    serializer.buildControlSignalFrame(1, ControlSignalPayload(ControlSignalPayload.CMD_CANCEL))
                )
            }
            socketsSnapshot.forEach { runCatching { it.close() } }
            runCatching { serverSock?.close() }
        }
    }

    /**
     * Dừng nỗ lực kết nối LAN hiện tại của máy nhận mà KHÔNG bật `isCancelled`,
     * giữ nguyên tệp tạm để có thể bấm "Tiếp tục nhận" lại sau.
     */
    fun abortReceiverAttemptKeepingTemp() {
        val recvChannel = activeReceiverChannel
        activeReceiverChannel = null
        val sock = activeSocket
        activeSocket = null
        runControlIo {
            runCatching { recvChannel?.close() }
            runCatching { sock?.close() }
        }
    }

    /**
     * Người gửi chủ động thu hồi slot của một thiết bị nhận theo `fp_R` đã xác thực mTLS.
     * Gửi khung tin `[TLS] CONTROL_SIGNAL(CMD_REVOKE, 0x106)` trước khi ngắt kết nối (an toàn ngoài Main Thread).
     */
    fun revokeReceiver(fingerprint: String): Boolean {
        getReceiverRegistry().revoke(fingerprint) ?: return false
        val ch = activeChannels.remove(fingerprint)
        val sock = activeSockets.remove(fingerprint)
        runControlIo {
            ch?.sendControlFrameBestEffortAndClose(
                serializer.buildControlSignalFrame(
                    1,
                    ControlSignalPayload(
                        command = ControlSignalPayload.CMD_REVOKE,
                        reasonCode = 0x106
                    )
                )
            )
            runCatching { sock?.close() }
        }
        return true
    }

    fun getReceiverRegistry(): ReceiverRegistry = activeSessionRegistry ?: receiverRegistry

    fun hasActivePeer(fingerprint: String): Boolean = activeChannels.containsKey(fingerprint)

    // =====================================================================================
    // CHẾ ĐỘ MÁY CHỦ GỬI DỮ LIỆU (SENDER SERVER MODE - 1-N LAN TLS mTLS)
    // =====================================================================================

    suspend fun startSenderServer(
        port: Int = DEFAULT_LAN_PORT,
        sessionToken: String,
        file: File? = null,
        sessionId: String,
        expectedSha256: String? = null,
        approvalMode: ApprovalMode = ApprovalMode.AUTO_ACCEPT,
        onDeviceApproval: (suspend (DeviceProfile) -> Boolean)? = null,
        onPeerConnected: ((DeviceProfile) -> Unit)? = null,
        serverTimeoutMs: Int = DEFAULT_SERVER_TIMEOUT_MS,
        maxReceivers: Int = AppConstants.FlowControl.MAX_SESSION_RECEIVERS,
        callback: TransferProgressCallback? = null,
        onClientProgress: ((DeviceProfile, Long, Long, Long) -> Unit)? = null,
        onClientCompleted: ((DeviceProfile) -> Unit)? = null,
        onClientFailed: ((DeviceProfile, Throwable) -> Unit)? = null,
        sharedRegistry: ReceiverRegistry? = null,
        onReady: (() -> Unit)? = null,
        onStartupFailed: ((Throwable) -> Unit)? = null,
        sources: List<OutgoingFileSource> = emptyList(),
        onClientStateChanged: ((DeviceProfile, TransferEngineState) -> Unit)? = null,
        inactivityTimeoutMs: Long = AppConstants.Timeout.SESSION_INACTIVITY_TIMEOUT_MS,
        keepAcceptingDisconnectedAfterTimeout: Boolean = (sharedRegistry != null),
        onClientPauseOriginChanged: ((DeviceProfile, Boolean, Boolean) -> Unit)? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        require(
            sources.isNotEmpty() ||
                (file != null && file.exists() && (file.isFile || file.isDirectory))
        ) {
            "Nguồn tệp hoặc thư mục không tồn tại"
        }

        val resolvedSources = resolveOutgoingSources(sources, file, expectedSha256)

        // Khởi tạo sẵn SSLContext mTLS cho Server từ Keystore phần cứng (TEE/StrongBox)
        val serverSslContext = try {
            if (!keyManager.hasKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)) {
                keyManager.generateDeviceKeyPair()
            }
            TlsContextFactory.createMtlsServerSslContext(
                keyManager.getTlsKeyManager(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)
            )
        } catch (e: Throwable) {
            currentState = TransferEngineState.FAILED
            callback?.onStateChanged(currentState)
            val startupError = IOException(
                "${ErrorCode.ERR_SERVER_BIND_ERROR}: Không thể khởi tạo TLS mTLS cho ServerSocket: ${e.message}",
                e
            )
            callback?.onError(ErrorCode.ERR_SERVER_BIND_ERROR, startupError.message ?: "TLS server initialization failed")
            onStartupFailed?.invoke(startupError)
            return@withContext Result.failure(startupError)
        }

        isSenderRole.set(true)
        senderPaused.set(false)
        activeSessionRegistry = sharedRegistry
        activeClientStateListener = onClientStateChanged
        activeClientPauseOriginListener = onClientPauseOriginChanged
        val registry = getReceiverRegistry()
        registry.reset(newCapacity = maxReceivers)
        isCancelled.set(false)
        isPaused.set(false)
        clientPauseFlags.clear()
        activeReceiverCallback = callback
        currentState = TransferEngineState.CONNECTING
        callback?.onStateChanged(currentState)

        val serverSocket = try {
            socketFactory.createServerSocket(port = port, useTls = false).also {
                activeServerSocket = it
            }
        } catch (e: Exception) {
            currentState = TransferEngineState.FAILED
            callback?.onStateChanged(currentState)
            val bindError = IOException(
                "${ErrorCode.ERR_SERVER_BIND_ERROR}: Không thể mở ServerSocket tại cổng $port: ${e.message}",
                e
            )
            callback?.onError(ErrorCode.ERR_SERVER_BIND_ERROR, bindError.message ?: "LAN server bind failed")
            onStartupFailed?.invoke(bindError)
            return@withContext Result.failure(bindError)
        }

        // Chỉ sau khi ServerSocket đã bind thành công mới cho phép Presentation phát QR.
        onReady?.invoke()

        val acceptDeadlineMs = if (serverTimeoutMs > 0) {
            System.currentTimeMillis() + serverTimeoutMs.toLong()
        } else {
            Long.MAX_VALUE
        }
        try {
            val clientSemaphore = Semaphore(permits = maxReceivers.coerceAtLeast(1))
            val lastSuccessSha = AtomicReference<String?>(null)
            val lastError = AtomicReference<Throwable?>(null)

            coroutineScope {
                val inactivityJob = launch(Dispatchers.IO) {
                    while (isActive && !isCancelled.get()) {
                        delay(5000L)
                        if (registry.isSessionInactive(inactivityTimeoutMs)) {
                            runCatching { serverSocket.close() }
                            cancel()
                            break
                        }
                    }
                }

                try {
                    while (isActive && !isCancelled.get() && registry.getCompletedCount() < maxReceivers) {
                        val hasKeepAliveInFlight = registry.getActiveCount() > 0 ||
                            registry.getAllSlots().any { it.status == ReceiverSlotStatus.PENDING } ||
                            (keepAcceptingDisconnectedAfterTimeout && registry.getInFlightCount() > 0)
                        val remainingBeforeDeadline = if (acceptDeadlineMs == Long.MAX_VALUE) {
                            5000L
                        } else {
                            acceptDeadlineMs - System.currentTimeMillis()
                        }
                        if (!hasKeepAliveInFlight && (registry.isLocked() || remainingBeforeDeadline <= 0L)) {
                            if (registry.getCompletedCount() == 0 && registry.getOccupiedCount() == 0) {
                                currentState = TransferEngineState.FAILED
                                callback?.onStateChanged(currentState)
                                lastError.set(java.net.SocketTimeoutException("Accept timed out"))
                            }
                            break
                        }
                        if (serverTimeoutMs > 0 || hasKeepAliveInFlight) {
                            val pollTimeoutMs = when {
                                hasKeepAliveInFlight -> 5000
                                remainingBeforeDeadline > 0L ->
                                    remainingBeforeDeadline.coerceAtMost(5000L).toInt().coerceAtLeast(1)
                                else -> 5000
                            }
                            serverSocket.soTimeout = pollTimeoutMs
                        }

                        val clientSocket = try {
                            serverSocket.accept().also { activeSocket = it }
                        } catch (_: java.net.SocketTimeoutException) {
                            if (isCancelled.get() || registry.getCompletedCount() >= maxReceivers) break
                            val stillKeepAlive = registry.getActiveCount() > 0 ||
                                registry.getAllSlots().any { it.status == ReceiverSlotStatus.PENDING } ||
                                (keepAcceptingDisconnectedAfterTimeout && registry.getInFlightCount() > 0)
                            if (stillKeepAlive) continue
                            if (!registry.isLocked() && System.currentTimeMillis() < acceptDeadlineMs) continue
                            if (registry.getCompletedCount() > 0 || registry.getOccupiedCount() > 0) break
                            currentState = TransferEngineState.FAILED
                            callback?.onStateChanged(currentState)
                            lastError.set(java.net.SocketTimeoutException("Accept timed out"))
                            break
                        } catch (e: Exception) {
                            if (isCancelled.get() || serverSocket.isClosed || registry.getCompletedCount() >= maxReceivers) break
                            val canKeepAccepting = (keepAcceptingDisconnectedAfterTimeout && registry.getInFlightCount() > 0) ||
                                (!registry.isLocked() && System.currentTimeMillis() < acceptDeadlineMs)
                            if (canKeepAccepting) {
                                SafeLogger.w("LanTransferEngine", "Lỗi tạm thời khi chờ kết nối LAN (${e.message}), tiếp tục lắng nghe...")
                                delay(300L)
                                continue
                            }
                            if (registry.getCompletedCount() > 0 || registry.getOccupiedCount() > 0) break
                            currentState = TransferEngineState.FAILED
                            callback?.onStateChanged(currentState)
                            lastError.set(e)
                            break
                        }

                        launch(Dispatchers.IO) {
                            val res = handleSenderClient(
                                socket = clientSocket,
                                serverSslContext = serverSslContext,
                                sessionToken = sessionToken,
                                sources = resolvedSources,
                                sessionId = sessionId,
                                approvalMode = approvalMode,
                                onDeviceApproval = onDeviceApproval,
                                onPeerConnected = onPeerConnected,
                                callback = callback,
                                onClientProgress = onClientProgress,
                                onClientCompleted = onClientCompleted,
                                onClientFailed = onClientFailed,
                                onClientStateChanged = onClientStateChanged,
                                clientSemaphore = clientSemaphore
                            )
                            if (res.isSuccess) {
                                lastSuccessSha.set(res.getOrNull())
                                if (registry.getCompletedCount() >= maxReceivers) {
                                    runCatching { serverSocket.close() }
                                }
                            } else {
                                lastError.set(res.exceptionOrNull())
                            }
                        }
                    }
                } finally {
                    inactivityJob.cancel()
                }
            }

            val finalSha = lastSuccessSha.get()
            if (finalSha != null) {
                Result.success(finalSha)
            } else {
                Result.failure(lastError.get() ?: IOException("Không có máy nhận nào hoàn tất truyền tải"))
            }
        } catch (e: Exception) {
            currentState = if (isCancelled.get()) TransferEngineState.CANCELLED else TransferEngineState.FAILED
            callback?.onStateChanged(currentState)
            Result.failure(e)
        } finally {
            runCatching { activeSocket?.close() }
            activeChannels.values.forEach { runCatching { it.close() } }
            activeChannels.clear()
            activeSockets.values.forEach { runCatching { it.close() } }
            activeSockets.clear()
            if (sharedRegistry == null) {
                getReceiverRegistry().clearAll()
            }
            runCatching { serverSocket.close() }
            activeSocket = null
            activeServerSocket = null
            activeSessionRegistry = null
            activeClientStateListener = null
            activeReceiverCallback = null
            clientPauseFlags.clear()
            activeProfiles.clear()
        }
    }

    private fun resolveOutgoingSources(
        sources: List<OutgoingFileSource>,
        file: File?,
        expectedSha256: String?
    ): List<OutgoingFileSource> {
        val raw = if (sources.isNotEmpty()) {
            sources
        } else if (file != null && file.isDirectory) {
            SequentialBatchStreamer.collectSourcesFromDirectory(file)
        } else if (file != null) {
            val sha = expectedSha256?.takeIf { it.isNotBlank() }
                ?: Sha256StreamCalculator.calculateFileSha256(file)
            listOf(OutgoingFileSource.fromFile(file).copy(sha256 = sha))
        } else {
            emptyList()
        }

        val reader = sourceReader ?: LocalFileSourceContentReader
        return raw.map { src ->
            if (src.sha256.isNotBlank()) {
                src
            } else {
                val stream = reader.openInputStream(src)
                    ?: throw IOException("Không thể đọc tệp nguồn: ${src.fileName}")
                val (sha, count) = Sha256StreamCalculator.calculateStreamSha256WithCount(stream)
                src.copy(
                    sizeBytes = if (src.sizeBytes > 0L) src.sizeBytes else count,
                    sha256 = sha
                )
            }
        }
    }

    private suspend fun handleSenderClient(
        socket: Socket,
        serverSslContext: javax.net.ssl.SSLContext,
        sessionToken: String,
        sources: List<OutgoingFileSource>,
        sessionId: String,
        approvalMode: ApprovalMode,
        onDeviceApproval: (suspend (DeviceProfile) -> Boolean)?,
        onPeerConnected: ((DeviceProfile) -> Unit)?,
        callback: TransferProgressCallback?,
        onClientProgress: ((DeviceProfile, Long, Long, Long) -> Unit)? = null,
        onClientCompleted: ((DeviceProfile) -> Unit)? = null,
        onClientFailed: ((DeviceProfile, Throwable) -> Unit)? = null,
        onClientStateChanged: ((DeviceProfile, TransferEngineState) -> Unit)? = null,
        clientSemaphore: Semaphore? = null
    ): Result<String> = coroutineScope {
        var peerProfile: DeviceProfile? = null
        var connectionGen = 1L
        val clientCancelled = AtomicBoolean(false)
        val clientPaused = AtomicBoolean(false)
        var tlsChannel: TlsSecureChannel? = null

        try {
            socket.tcpNoDelay = true
            socket.soTimeout = AppConstants.Timeout.SOCKET_READ_TIMEOUT_MS
            val streamId = 1

            // 1. Thiết lập TLS mTLS (T1): xác thực mật mã thiết bị nhận & mã hóa toàn bộ luồng
            currentState = TransferEngineState.HANDSHAKING
            callback?.onStateChanged(currentState)

            val channel = TlsSecureChannel.openAsServer(TcpByteTransport(socket), serverSslContext)
            tlsChannel = channel
            val verifiedReceiverFp = channel.peerFingerprintHex

            // 2. Nhận 0x01 CONNECT_REQUEST (đã mã hóa bên trong TLS Record Layer)
            val connectFrame = channel.receiveFrame()
            if (connectFrame.msgType != ChunkFrame.TYPE_CONNECT_REQUEST) {
                throw IOException("Khung tin mong đợi CONNECT_REQUEST (0x01), nhận được: ${connectFrame.msgType}")
            }
            val connectReq = ConnectRequestPayload.fromBytes(connectFrame.payload)

            // Xác thực sessionToken theo thời gian hằng (constant-time), KHÔNG ghi lộ token vào lỗi/log!
            val tokenMatched = MessageDigest.isEqual(
                connectReq.sessionToken.toByteArray(Charsets.UTF_8),
                sessionToken.toByteArray(Charsets.UTF_8)
            )
            if (!tokenMatched) {
                runCatching {
                    channel.sendFrame(
                        serializer.buildConnectAcceptedFrame(
                            streamId,
                            ConnectAcceptedPayload(
                                status = ConnectAcceptedPayload.STATUS_REJECTED,
                                rejectionReason = "${ErrorCode.ERR_INVALID_CREDENTIAL}: ${DomainError.InvalidCredential.technicalMessage}",
                                reasonCode = ErrorCode.ERR_INVALID_CREDENTIAL
                            )
                        )
                    )
                }
                val err = "${ErrorCode.ERR_INVALID_CREDENTIAL}: Mã xác thực phiên không hợp lệ"
                callback?.onError(ErrorCode.ERR_INVALID_CREDENTIAL, err)
                throw SecurityException(err)
            }

            // ADR-05 [T1]: Danh tính thiết bị nhận lấy 100% từ chứng chỉ mTLS đã kiểm chứng (`verifiedReceiverFp`)
            val profile = DeviceProfile(
                manufacturer = connectReq.deviceManufacturer.ifBlank { "Android" },
                model = connectReq.deviceModel.ifBlank { "Thiết bị nhận" },
                fingerprint = verifiedReceiverFp
            )
            peerProfile = profile

            // 3. Thẩm định giới hạn thiết bị (Admission Check) qua ReceiverRegistry
            val admission = getReceiverRegistry().requestAdmission(
                profile = profile,
                initialStatus = if (approvalMode == ApprovalMode.MANUAL_APPROVAL) ReceiverSlotStatus.PENDING else ReceiverSlotStatus.ACTIVE
            )

            val isReconnect = when (admission) {
                is AdmissionResult.SessionFull -> {
                    runCatching {
                        channel.sendFrame(
                            serializer.buildConnectAcceptedFrame(
                                streamId,
                                ConnectAcceptedPayload(
                                    status = ConnectAcceptedPayload.STATUS_REJECTED,
                                    rejectionReason = "ERR_SESSION_FULL: Phiên chia sẻ đã đạt giới hạn tối đa ${admission.maxCapacity} thiết bị",
                                    reasonCode = ErrorCode.ERR_SESSION_FULL
                                )
                            )
                        )
                    }
                    val err = "Từ chối thiết bị ${profile.model}: phiên đã đầy (${admission.currentOccupied}/${admission.maxCapacity})"
                    callback?.onError(ErrorCode.ERR_SESSION_FULL, err)
                    throw DomainError.SessionFull(maxCapacity = admission.maxCapacity)
                }
                is AdmissionResult.Rejected -> {
                    runCatching {
                        channel.sendFrame(
                            serializer.buildConnectAcceptedFrame(
                                streamId,
                                ConnectAcceptedPayload(
                                    status = ConnectAcceptedPayload.STATUS_REJECTED,
                                    rejectionReason = "${admission.errorCode}: ${admission.reason}",
                                    reasonCode = admission.errorCode
                                )
                            )
                        )
                    }
                    callback?.onError(admission.errorCode, admission.reason)
                    throw SecurityException(admission.reason)
                }
                is AdmissionResult.Admitted -> {
                    connectionGen = admission.slot.connectionGeneration
                    activeSockets[profile.fingerprint] = socket
                    activeChannels[profile.fingerprint] = channel
                    activeProfiles[profile.fingerprint] = profile
                    clientPauseFlags[profile.fingerprint] = clientPaused
                    admission.isReconnect
                }
            }

            // 4. Phê duyệt thiết bị (Auto / Manual Approval)
            if (approvalMode == ApprovalMode.MANUAL_APPROVAL && !isReconnect) {
                runCatching {
                    channel.sendFrame(
                        serializer.buildConnectPendingFrame(
                            streamId,
                            ConnectPendingPayload(
                                timeoutSeconds = AppConstants.Timeout.APPROVAL_WAIT_TIMEOUT_MS / 1000,
                                message = "Đang chờ người gửi phê duyệt kết nối..."
                            )
                        )
                    )
                }

                val isApproved = onDeviceApproval?.invoke(profile) ?: false
                if (!isApproved) {
                    getReceiverRegistry().revoke(profile.fingerprint)
                    runCatching {
                        channel.sendFrame(
                            serializer.buildConnectAcceptedFrame(
                                streamId,
                                ConnectAcceptedPayload(
                                    status = ConnectAcceptedPayload.STATUS_REJECTED,
                                    rejectionReason = "${ErrorCode.ERR_DEVICE_REJECTED}: ${DomainError.DeviceRejected.technicalMessage}",
                                    reasonCode = ErrorCode.ERR_DEVICE_REJECTED
                                )
                            )
                        )
                    }
                    val err = "${ErrorCode.ERR_DEVICE_REJECTED}: Người gửi từ chối kết nối từ thiết bị ${profile.model}"
                    callback?.onError(ErrorCode.ERR_DEVICE_REJECTED, err)
                    throw SecurityException(err)
                }
            }

            onPeerConnected?.invoke(profile)

            // 5. Gửi 0x02 CONNECT_ACCEPTED kèm Manifest (đã mã hóa trong TLS — tên tệp không lộ trên QR!)
            val isBatch = sources.size > 1
            val transferType = if (isBatch) {
                ConnectAcceptedPayload.TRANSFER_TYPE_BATCH_FILES
            } else {
                ConnectAcceptedPayload.TRANSFER_TYPE_SINGLE_FILE
            }
            val totalFileSize = sources.sumOf { it.sizeBytes }
            val manifestItems = sources.map { src ->
                ManifestItemPayload(
                    relativePath = src.fileName,
                    fileSize = src.sizeBytes,
                    mimeType = src.mimeType,
                    sha256 = src.sha256
                )
            }
            channel.sendFrame(
                serializer.buildConnectAcceptedFrame(
                    streamId,
                    ConnectAcceptedPayload(
                        status = ConnectAcceptedPayload.STATUS_APPROVED,
                        transferType = transferType,
                        manifest = manifestItems
                    )
                )
            )

            // 6. Đợi 0x03 REQUEST_STREAM từ Receiver (tăng read timeout cho bước kiểm tra rủi ro tệp 11A nếu có)
            socket.soTimeout = AppConstants.Timeout.APPROVAL_WAIT_TIMEOUT_MS
            val requestStreamFrame = channel.receiveFrame()
            socket.soTimeout = AppConstants.Timeout.SOCKET_READ_TIMEOUT_MS

            if (requestStreamFrame.msgType == ChunkFrame.TYPE_ERROR_ALERT) {
                val alert = ErrorAlertPayload.fromBytes(requestStreamFrame.payload)
                throw IOException("${alert.errorCode}: ${alert.errorMessage}")
            }
            if (requestStreamFrame.msgType == ChunkFrame.TYPE_CONTROL_SIGNAL) {
                val sig = ControlSignalPayload.fromBytes(requestStreamFrame.payload)
                if (sig.command == ControlSignalPayload.CMD_CANCEL) {
                    throw CancellationException("Máy nhận đã hủy trước khi tải tệp")
                }
            }
            if (requestStreamFrame.msgType != ChunkFrame.TYPE_REQUEST_STREAM) {
                throw IOException("Khung tin mong đợi REQUEST_STREAM (0x03), nhận được: ${requestStreamFrame.msgType}")
            }

            val streamReq = RequestStreamPayload.fromBytes(requestStreamFrame.payload)
            val currentOffset = streamReq.startOffset.coerceIn(0L, totalFileSize)

            // 7. Truyền tải dữ liệu song song với clientSemaphore (1-N)
            val executeTransfer: suspend () -> Result<String> = {
                getReceiverRegistry().markActive(profile.fingerprint, socket, coroutineContext[Job], connectionGen)

                if (senderPaused.get()) {
                    runCatching {
                        channel.sendFrame(
                            serializer.buildControlSignalFrame(
                                streamId,
                                ControlSignalPayload(
                                    command = ControlSignalPayload.CMD_PAUSE,
                                    reasonCode = ControlSignalPayload.REASON_SENDER_PAUSE
                                )
                            )
                        )
                    }
                    currentState = TransferEngineState.PAUSED
                    callback?.onStateChanged(currentState)
                    onClientStateChanged?.invoke(profile, TransferEngineState.PAUSED)
                    activeClientPauseOriginListener?.invoke(profile, true, clientPaused.get())
                } else {
                    currentState = TransferEngineState.TRANSFERRING
                    callback?.onStateChanged(currentState)
                }

                val verifyResultDeferred = CompletableDeferred<VerifyResultPayload>()

                val receiverJob = launch(Dispatchers.IO) {
                    try {
                        while (isActive && !isCancelled.get()) {
                            val ackOrVerifyFrame = try {
                                channel.receiveFrame()
                            } catch (timeout: java.net.SocketTimeoutException) {
                                if (senderPaused.get() || clientPaused.get()) {
                                    continue
                                }
                                throw timeout
                            }
                            when (ackOrVerifyFrame.msgType) {
                                ChunkFrame.TYPE_CHUNK_ACK -> {
                                    val ack = ChunkAckPayload.fromBytes(ackOrVerifyFrame.payload)
                                    sessionDao?.updateCheckpoint(sessionId, ack.confirmedOffset)
                                    getReceiverRegistry().updateLastActivity(profile.fingerprint)
                                }
                                ChunkFrame.TYPE_VERIFY_RESULT -> {
                                    val res = VerifyResultPayload.fromBytes(ackOrVerifyFrame.payload)
                                    verifyResultDeferred.complete(res)
                                    break
                                }
                                ChunkFrame.TYPE_CONTROL_SIGNAL -> {
                                    val signal = ControlSignalPayload.fromBytes(ackOrVerifyFrame.payload)
                                    when (signal.command) {
                                        ControlSignalPayload.CMD_PAUSE -> {
                                            clientPaused.set(true)
                                            onClientStateChanged?.invoke(profile, TransferEngineState.PAUSED)
                                            activeClientPauseOriginListener?.invoke(profile, senderPaused.get(), true)
                                        }
                                        ControlSignalPayload.CMD_RESUME -> {
                                            if (senderPaused.get()) {
                                                // Phiên đang bị người gửi khóa tạm dừng: giữ nguyên trạng thái và đồng bộ lại cho máy nhận
                                                runCatching {
                                                    channel.sendFrame(
                                                        serializer.buildControlSignalFrame(
                                                            streamId,
                                                            ControlSignalPayload(
                                                                command = ControlSignalPayload.CMD_PAUSE,
                                                                reasonCode = ControlSignalPayload.REASON_SENDER_PAUSE
                                                            )
                                                        )
                                                    )
                                                }
                                                onClientStateChanged?.invoke(profile, TransferEngineState.PAUSED)
                                                activeClientPauseOriginListener?.invoke(profile, true, clientPaused.get())
                                            } else {
                                                clientPaused.set(false)
                                                currentState = TransferEngineState.TRANSFERRING
                                                onClientStateChanged?.invoke(profile, TransferEngineState.TRANSFERRING)
                                                activeClientPauseOriginListener?.invoke(profile, false, false)
                                            }
                                        }
                                        ControlSignalPayload.CMD_CANCEL, ControlSignalPayload.CMD_REVOKE -> {
                                            clientCancelled.set(true)
                                            break
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        if (!verifyResultDeferred.isCompleted) {
                            verifyResultDeferred.completeExceptionally(e)
                        }
                    } finally {
                        if (!verifyResultDeferred.isCompleted) {
                            verifyResultDeferred.completeExceptionally(
                                java.io.EOFException("Kết nối bị đóng bởi máy nhận trước khi nhận VERIFY_RESULT")
                            )
                        }
                    }
                }

                try {
                    val initialSeq = if (isBatch) 0 else (currentOffset / bufferPool.bufferSize).toInt()
                    try {
                        SequentialBatchStreamer.streamSourcesToChannel(
                            sources = sources,
                            sourceReader = sourceReader,
                            channel = channel,
                            streamId = streamId,
                            serializer = serializer,
                            bufferPool = bufferPool,
                            startOffset = currentOffset,
                            totalBytes = totalFileSize,
                            initialChunkSeq = initialSeq,
                            isCancelled = { isCancelled.get() || clientCancelled.get() },
                            isPaused = { senderPaused.get() || clientPaused.get() },
                            onProgress = { sent, total, speed ->
                                callback?.onProgress(sent, total, speed)
                                peerProfile?.let { prof -> onClientProgress?.invoke(prof, sent, total, speed) }
                            }
                        )
                    } catch (ioe: IOException) {
                        if (ioe is SequentialBatchStreamer.SourceReadException) {
                            runCatching {
                                channel.sendFrame(
                                    serializer.buildErrorAlertFrame(
                                        streamId,
                                        ErrorAlertPayload(ErrorCode.ERR_MANIFEST_MISMATCH, ioe.message ?: "Lỗi đọc tệp nguồn")
                                    )
                                )
                            }
                        }
                        throw ioe
                    }

                    if (isCancelled.get() || clientCancelled.get()) {
                        runCatching {
                            channel.sendFrame(
                                serializer.buildControlSignalFrame(streamId, ControlSignalPayload(ControlSignalPayload.CMD_CANCEL))
                            )
                        }
                        val reason = if (clientCancelled.get()) "bởi máy nhận ${peerProfile?.model ?: ""}" else "bởi người dùng"
                        throw CancellationException("Phiên gửi đã bị hủy $reason")
                    }

                    currentState = TransferEngineState.VERIFYING
                    callback?.onStateChanged(currentState)
                    onClientStateChanged?.invoke(profile, TransferEngineState.VERIFYING)

                    val verifyResult = verifyResultDeferred.await()
                    if (verifyResult.isSuccess) {
                        getReceiverRegistry().markCompleted(profile.fingerprint)
                        currentState = TransferEngineState.COMPLETED
                        callback?.onStateChanged(currentState)
                        callback?.onCompleted(sessionId, verifyResult.actualSha256)
                        peerProfile?.let { prof -> onClientCompleted?.invoke(prof) }
                        Result.success(verifyResult.actualSha256)
                    } else {
                        getReceiverRegistry().markFailed(profile.fingerprint)
                        currentState = TransferEngineState.FAILED
                        callback?.onStateChanged(currentState)
                        val err = "Máy nhận thông báo thất bại: mã băm thực tế ${verifyResult.actualSha256}"
                        callback?.onError(ErrorCode.ERR_CHECKSUM_MISMATCH, err)
                        val exc = SecurityException(err)
                        peerProfile?.let { prof -> onClientFailed?.invoke(prof, exc) }
                        Result.failure(exc)
                    }
                } finally {
                    receiverJob.cancel()
                }
            }

            if (clientSemaphore != null) {
                clientSemaphore.withPermit { executeTransfer() }
            } else {
                executeTransfer()
            }
        } catch (e: Exception) {
            val currentSlot = peerProfile?.let { getReceiverRegistry().getSlot(it.fingerprint) }
            val isSupersededByNewerConnection = currentSlot != null && currentSlot.connectionGeneration > connectionGen
            if (e !is CancellationException) {
                SafeLogger.e("LanTransferEngine", "Lỗi xử lý máy nhận ${peerProfile?.model ?: "chưa định danh"}: ${e.message}")
            }
            peerProfile?.let { prof ->
                if (!isSupersededByNewerConnection) {
                    if (e is DomainError || e is SecurityException) {
                        getReceiverRegistry().markFailed(prof.fingerprint)
                    } else {
                        getReceiverRegistry().markDisconnected(prof.fingerprint, connectionGen)
                    }
                    onClientFailed?.invoke(prof, e)
                }
            }
            if (!isSupersededByNewerConnection) {
                currentState = if (isCancelled.get() || clientCancelled.get()) TransferEngineState.CANCELLED else TransferEngineState.FAILED
                callback?.onStateChanged(currentState)
            }
            Result.failure(e)
        } finally {
            peerProfile?.let { prof ->
                val currentSlot = getReceiverRegistry().getSlot(prof.fingerprint)
                val isSuperseded = currentSlot != null && currentSlot.connectionGeneration > connectionGen
                if (!isSuperseded && activeSockets[prof.fingerprint] === socket) {
                    activeChannels.remove(prof.fingerprint)
                    activeSockets.remove(prof.fingerprint)
                    activeProfiles.remove(prof.fingerprint)
                    clientPauseFlags.remove(prof.fingerprint)
                    getReceiverRegistry().markDisconnected(prof.fingerprint, connectionGen)
                }
            }
            runCatching { tlsChannel?.close() }
            runCatching { socket.close() }
        }
    }

    // =====================================================================================
    // CHẾ ĐỘ MÁY KHÁCH NHẬN DỮ LIỆU (RECEIVER CLIENT MODE - LAN TLS mTLS + QR PINNING)
    // =====================================================================================

    suspend fun connectReceiver(
        host: String,
        port: Int = DEFAULT_LAN_PORT,
        sessionToken: String,
        sessionId: String,
        targetDirectory: File,
        expectedSenderCertSha256: ByteArray? = null,
        expectedTotalBytes: Long = -1L,
        deviceModel: String = "Android Device",
        deviceManufacturer: String = "Generic",
        deviceFingerprint: String = "",
        timeoutMs: Int = com.filetransfer.app.core.platform.network.NetworkConfig.LAN_FAST_PROBE_TIMEOUT_MS,
        callback: TransferProgressCallback? = null,
        onManifestRiskCheck: (suspend (List<String>) -> Boolean)? = null,
        tempDirectory: File? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        isSenderRole.set(false)
        isCancelled.set(false)
        pausedBySender.set(false)
        pausedByLocalReceiver.set(false)
        isPaused.set(false)
        clientPauseFlags.clear()
        activeReceiverCallback = callback
        currentState = TransferEngineState.CONNECTING
        callback?.onStateChanged(currentState)

        if (expectedSenderCertSha256 == null || expectedSenderCertSha256.size != AppConstants.Crypto.CERT_FINGERPRINT_BYTES) {
            callback?.onError(ErrorCode.ERR_INVALID_CREDENTIAL, "Thiếu dấu vân tay chứng chỉ TLS của người gửi (QR v2 bắt buộc)")
            return@withContext Result.failure(DomainError.InvalidCredential)
        }

        if (!targetDirectory.exists()) {
            targetDirectory.mkdirs()
        }

        // Bước 1: Thiết lập TCP connect thuần — mọi lỗi tại đây ném LanConnectUnreachableException
        // để RequestConnectionUseCase quyết định chuyển sang Relay dự phòng hoặc báo lỗi kết nối phù hợp.
        val socket = try {
            socketFactory.createSocket(
                host = host,
                port = port,
                useTls = false,
                timeoutMs = timeoutMs,
                readTimeoutMs = AppConstants.Timeout.SOCKET_READ_TIMEOUT_MS
            ).also {
                it.tcpNoDelay = true
                activeSocket = it
            }
        } catch (e: Exception) {
            currentState = TransferEngineState.FAILED
            val unreachable = LanConnectUnreachableException("Không thể kết nối TCP tới máy gửi $host:$port - ${e.message}", e)
            return@withContext Result.failure(unreachable)
        }

        var tempFile: File? = null
        var tlsChannel: TlsSecureChannel? = null
        var errorReported = false
        fun reportErrorOnce(errorCode: String, message: String) {
            if (!errorReported) {
                errorReported = true
                callback?.onError(errorCode, message)
            }
        }

        try {
            if (!keyManager.hasKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)) {
                keyManager.generateDeviceKeyPair()
            }
            val clientSslContext = TlsContextFactory.createPinnedMtlsClientSslContext(
                keyManager = keyManager.getTlsKeyManager(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS),
                expectedServerCertSha256 = expectedSenderCertSha256
            )

            // Bước 2: Bắt tay TLS mTLS + Certificate Pinning (`fp` từ QR v2)
            currentState = TransferEngineState.HANDSHAKING
            callback?.onStateChanged(currentState)

            val channel = TlsSecureChannel.openAsClient(TcpByteTransport(socket), clientSslContext)
            tlsChannel = channel
            activeReceiverChannel = channel
            val streamId = 1

            // Bước 3: Gửi 0x01 CONNECT_REQUEST bên trong kênh TLS đã xác thực `fp`
            val connectReq = ConnectRequestPayload(
                sessionToken = sessionToken,
                deviceModel = deviceModel,
                deviceManufacturer = deviceManufacturer,
                deviceFingerprint = deviceFingerprint,
                clientNonce = System.currentTimeMillis().toString()
            )
            channel.sendFrame(serializer.buildConnectRequestFrame(streamId, connectReq))

            // Bước 4: Nhận phản hồi 0x09 CONNECT_PENDING hoặc 0x02 CONNECT_ACCEPTED
            var initialFrame = channel.receiveFrame()
            if (initialFrame.msgType == ChunkFrame.TYPE_CONNECT_PENDING) {
                currentState = TransferEngineState.WAITING_APPROVAL
                callback?.onStateChanged(currentState)
                socket.soTimeout = AppConstants.Timeout.APPROVAL_WAIT_TIMEOUT_MS
                initialFrame = channel.receiveFrame()
                socket.soTimeout = AppConstants.Timeout.SOCKET_READ_TIMEOUT_MS
            }

            if (initialFrame.msgType == ChunkFrame.TYPE_ERROR_ALERT) {
                val errPayload = ErrorAlertPayload.fromBytes(initialFrame.payload)
                reportErrorOnce(errPayload.errorCode, errPayload.errorMessage)
                throw DomainError.fromCode(errPayload.errorCode, errPayload.errorMessage)
            }

            if (initialFrame.msgType == ChunkFrame.TYPE_CONTROL_SIGNAL) {
                val sig = ControlSignalPayload.fromBytes(initialFrame.payload)
                if (sig.command == ControlSignalPayload.CMD_REVOKE) {
                    reportErrorOnce(ErrorCode.ERR_SESSION_REVOKED, DomainError.SessionRevoked.technicalMessage)
                    throw DomainError.SessionRevoked
                }
            }

            if (initialFrame.msgType != ChunkFrame.TYPE_CONNECT_ACCEPTED) {
                throw IOException("Khung tin mong đợi CONNECT_ACCEPTED (0x02), nhận được: ${initialFrame.msgType}")
            }

            val acceptedPayload = ConnectAcceptedPayload.fromBytes(initialFrame.payload)
            if (!acceptedPayload.isApproved) {
                val errorCode = acceptedPayload.reasonCode ?: ErrorCode.ERR_DEVICE_REJECTED
                val reason = acceptedPayload.rejectionReason ?: "$errorCode: ${DomainError.DeviceRejected.technicalMessage}"
                reportErrorOnce(errorCode, reason)
                throw SecurityException(reason)
            }
            if (acceptedPayload.manifest.isNotEmpty()) {
                runCatching { sessionDao?.updateSessionManifest(sessionId, acceptedPayload.toManifestJson()) }
            }

            val manifestItem = acceptedPayload.manifest.firstOrNull()
                ?: throw IOException("Manifest rỗng từ máy gửi")

            val isBatchPayload = acceptedPayload.transferType.equals(ConnectAcceptedPayload.TRANSFER_TYPE_BATCH_FILES, ignoreCase = true)
            val totalManifestBytes = if (isBatchPayload) {
                acceptedPayload.manifest.sumOf { it.fileSize }
            } else {
                manifestItem.fileSize
            }

            // Bước 5A (TOCTOU Check): Kiểm tra tổng kích thước thực tế so với QR preview
            if (expectedTotalBytes >= 0L && totalManifestBytes != expectedTotalBytes) {
                SafeLogger.w("LanTransferEngine", "TOCTOU cảnh báo: Manifest size=$totalManifestBytes != QR size=$expectedTotalBytes")
                runCatching {
                    channel.sendFrame(
                        serializer.buildErrorAlertFrame(
                            streamId,
                            ErrorAlertPayload(ErrorCode.ERR_MANIFEST_MISMATCH, DomainError.ManifestMismatch.technicalMessage)
                        )
                    )
                }
                reportErrorOnce(ErrorCode.ERR_MANIFEST_MISMATCH, DomainError.ManifestMismatch.technicalMessage)
                throw DomainError.ManifestMismatch
            }

            // Bước 5B (StatFs Check): Kiểm toán dung lượng đĩa thực tế trên kích thước Manifest (1x)
            if (!storageAuditor.hasSufficientSpace(totalManifestBytes, targetDirectory)) {
                runCatching {
                    channel.sendFrame(
                        serializer.buildErrorAlertFrame(
                            streamId,
                            ErrorAlertPayload(ErrorCode.ERR_INSUFFICIENT_STORAGE, DomainError.InsufficientStorage.technicalMessage)
                        )
                    )
                }
                val err = "${ErrorCode.ERR_INSUFFICIENT_STORAGE}: Thiết bị không đủ bộ nhớ trống (cần $totalManifestBytes bytes kèm 50MB an toàn)"
                reportErrorOnce(ErrorCode.ERR_INSUFFICIENT_STORAGE, err)
                throw IOException(err)
            }

            // Bước 5C (ADR-11 [11A]): Chạy FileRiskInspector sau khi giải mã SESSION_MANIFEST, trước REQUEST_STREAM
            val sanitizedName = FilenameSanitizer.sanitize(manifestItem.relativePath)
            val riskyNames = acceptedPayload.manifest
                .map { FilenameSanitizer.sanitize(it.relativePath) }
                .filter { FileRiskInspector.inspectFileName(it).isRisky }
            if (riskyNames.isNotEmpty() && onManifestRiskCheck != null) {
                val proceed = onManifestRiskCheck.invoke(riskyNames)
                if (!proceed) {
                    runCatching {
                        channel.sendFrame(serializer.buildControlSignalFrame(streamId, ControlSignalPayload(ControlSignalPayload.CMD_CANCEL)))
                    }
                    throw CancellationException("Người dùng đã hủy tải tệp có rủi ro cao: ${riskyNames.joinToString()}")
                }
            }

            val effectiveTempDir = (tempDirectory ?: targetDirectory).apply { mkdirs() }
            val confirmedDbOffset = sessionDao?.getSessionById(sessionId)?.confirmedOffset ?: 0L

            if (isBatchPayload) {
                val completedBatchDir = File(targetDirectory, "${AppConstants.StorageDirectory.BATCH_DIR_PREFIX}${sessionId.take(8)}")
                val resumePlan = try {
                    SequentialBatchStreamer.resolveBatchResumePlan(
                        manifest = acceptedPayload.manifest,
                        completedBatchDir = completedBatchDir,
                        tempDir = effectiveTempDir,
                        sessionId = sessionId,
                        confirmedDbOffset = confirmedDbOffset
                    )
                } catch (sec: SecurityException) {
                    runCatching {
                        channel.sendFrame(
                            serializer.buildErrorAlertFrame(
                                streamId,
                                ErrorAlertPayload(ErrorCode.ERR_MANIFEST_MISMATCH, sec.message ?: DomainError.ManifestMismatch.technicalMessage)
                            )
                        )
                    }
                    reportErrorOnce(ErrorCode.ERR_MANIFEST_MISMATCH, sec.message ?: DomainError.ManifestMismatch.technicalMessage)
                    throw sec
                }

                channel.sendFrame(
                    serializer.buildRequestStreamFrame(
                        streamId,
                        RequestStreamPayload(sessionId = sessionId, startOffset = resumePlan.startOffset)
                    )
                )

                currentState = TransferEngineState.TRANSFERRING
                callback?.onStateChanged(currentState)
                socket.soTimeout = AppConstants.Timeout.ACTIVE_TRANSFER_STALL_TIMEOUT_MS.toInt()

                val checkpointTracker = CheckpointTracker(
                    sessionId = sessionId,
                    sessionDao = sessionDao,
                    flushThreshold = CheckpointTracker.LAN_FLUSH_THRESHOLD
                ).apply { initOffset(resumePlan.startOffset) }

                val resultDir = SequentialBatchStreamer.receiveBatchStream(
                    manifest = acceptedPayload.manifest,
                    completedBatchDir = completedBatchDir,
                    tempDir = effectiveTempDir,
                    sessionId = sessionId,
                    streamId = streamId,
                    channel = channel,
                    serializer = serializer,
                    checkpointTracker = checkpointTracker,
                    resumePlan = resumePlan,
                    isCancelled = { isCancelled.get() },
                    isPaused = { isPaused.get() },
                    onPauseSignal = { reasonCode -> applyRemotePause(reasonCode) },
                    onResumeSignal = { reasonCode -> applyRemoteResume(reasonCode) },
                    onRevokeSignal = {
                        isCancelled.set(true)
                        reportErrorOnce(ErrorCode.ERR_SESSION_REVOKED, DomainError.SessionRevoked.technicalMessage)
                        throw DomainError.SessionRevoked
                    },
                    onCancelSignal = {
                        cancel()
                        throw IOException("Phía gửi yêu cầu CANCEL phiên truyền")
                    },
                    onProgress = { transferred, total, speed ->
                        callback?.onProgress(transferred, total, speed)
                    },
                    onError = { code, msg ->
                        reportErrorOnce(code, msg)
                    },
                    onItemProgress = { itemIdx, totalItems, itemName ->
                        callback?.onItemProgress(itemIdx, totalItems, itemName)
                    },
                    onVerifying = {
                        currentState = TransferEngineState.VERIFYING
                        callback?.onStateChanged(currentState)
                    }
                )
                sessionDao?.updateSessionFile(sessionId, resultDir.absolutePath)
                currentState = TransferEngineState.COMPLETED
                callback?.onStateChanged(currentState)
                callback?.onCompleted(sessionId, "")
                return@withContext Result.success(resultDir)
            }

            val directLanTempFile = File(effectiveTempDir, "$sanitizedName.tmp")
            val finalTargetFile = File(targetDirectory, sanitizedName)
            val tempTargetFile = SharedTransferTempFiles.resolveSingleTempFile(
                sessionId = sessionId,
                tempDirectory = tempDirectory,
                directFallbackFile = directLanTempFile,
                totalFileSize = manifestItem.fileSize
            ).also { tempFile = it }
            SharedTransferTempFiles.wipeOtherLegacySingleTempFiles(tempDirectory, sessionId, keepFile = tempTargetFile)

            val startOffset = SharedTransferTempFiles.resolveResumeOffset(
                tempFile = tempTargetFile,
                dbOffset = confirmedDbOffset,
                totalFileSize = manifestItem.fileSize
            )

            if (tempTargetFile.exists() && tempTargetFile.length() > startOffset) {
                runCatching { RandomAccessFile(tempTargetFile, "rw").use { it.setLength(startOffset) } }
            }

            // Bước 6: Gửi 0x03 REQUEST_STREAM bên trong TLS
            channel.sendFrame(
                serializer.buildRequestStreamFrame(
                    streamId,
                    RequestStreamPayload(sessionId = sessionId, startOffset = startOffset)
                )
            )

            // Bước 7: Nhận luồng DATA_CHUNK (0x04) trong TLS Record Layer
            currentState = TransferEngineState.TRANSFERRING
            callback?.onStateChanged(currentState)
            socket.soTimeout = AppConstants.Timeout.ACTIVE_TRANSFER_STALL_TIMEOUT_MS.toInt()

            val checkpointTracker = CheckpointTracker(
                sessionId = sessionId,
                sessionDao = sessionDao,
                flushThreshold = CheckpointTracker.LAN_FLUSH_THRESHOLD
            ).apply { initOffset(startOffset) }

            val raf = RandomAccessFile(tempTargetFile, "rw")
            raf.seek(startOffset)
            val fileChannel = raf.channel

            var receivedBytesTotal = startOffset
            var expectedChunkSeq = (startOffset / bufferPool.bufferSize).toInt()
            var lastSpeedTimestamp = System.currentTimeMillis()
            var bytesSinceLastSpeed = 0L

            try {
                while (receivedBytesTotal < manifestItem.fileSize && !isCancelled.get()) {
                    val frame = try {
                        channel.receiveFrame()
                    } catch (timeout: java.net.SocketTimeoutException) {
                        if (isPaused.get()) {
                            continue
                        }
                        throw timeout
                    }
                    when (frame.msgType) {
                        ChunkFrame.TYPE_DATA_CHUNK -> {
                            val chunk = DataChunkPayload.fromBytes(frame.payload)
                            if (chunk.chunkSeq != expectedChunkSeq) {
                                SafeLogger.e("LanTransferEngine", "CẢNH BÁO AN NINH: Sai thứ tự chunk LAN (nhận #${chunk.chunkSeq}, kỳ vọng #$expectedChunkSeq)")
                                checkpointTracker.flushFinal(fileChannel)
                                SafeFileDeleter.closeAndWipe(tempTargetFile, fileChannel, raf)
                                currentState = TransferEngineState.FAILED
                                callback?.onStateChanged(currentState)
                                reportErrorOnce(ErrorCode.ERR_CRYPTO_TAMPERED, "Phát hiện chèn hoặc hoán đổi gói tin trên đường truyền LAN")
                                throw SecurityException("${ErrorCode.ERR_CRYPTO_TAMPERED}: Chunk sequence mismatch")
                            }
                            expectedChunkSeq++

                            val plaintextData = chunk.chunkData
                            fileChannel.write(ByteBuffer.wrap(plaintextData))

                            val dataLen = plaintextData.size
                            receivedBytesTotal += dataLen
                            bytesSinceLastSpeed += dataLen

                            val ackOffset = checkpointTracker.recordBytesWritten(fileChannel, dataLen)
                            if (ackOffset != null) {
                                channel.sendFrame(serializer.buildChunkAckFrame(frame.streamId, ChunkAckPayload(ackOffset)))
                            }

                            val now = System.currentTimeMillis()
                            val timeDelta = now - lastSpeedTimestamp
                            if (timeDelta >= AppConstants.Timeout.PROGRESS_THROTTLE_INTERVAL_MS) {
                                val speed = (bytesSinceLastSpeed * 1000L) / maxOf(timeDelta, 1L)
                                callback?.onProgress(receivedBytesTotal, manifestItem.fileSize, speed)
                                lastSpeedTimestamp = now
                                bytesSinceLastSpeed = 0L
                            }
                        }

                        ChunkFrame.TYPE_CONTROL_SIGNAL -> {
                            val signal = ControlSignalPayload.fromBytes(frame.payload)
                            when (signal.command) {
                                ControlSignalPayload.CMD_PAUSE -> applyRemotePause(signal.reasonCode)
                                ControlSignalPayload.CMD_RESUME -> applyRemoteResume(signal.reasonCode)
                                ControlSignalPayload.CMD_REVOKE -> {
                                    isCancelled.set(true)
                                    SafeFileDeleter.closeAndWipe(tempTargetFile, fileChannel, raf)
                                    reportErrorOnce(ErrorCode.ERR_SESSION_REVOKED, DomainError.SessionRevoked.technicalMessage)
                                    throw DomainError.SessionRevoked
                                }
                                ControlSignalPayload.CMD_CANCEL -> {
                                    cancel()
                                    throw IOException("Phía gửi yêu cầu CANCEL phiên truyền")
                                }
                            }
                        }

                        ChunkFrame.TYPE_ERROR_ALERT -> {
                            val err = ErrorAlertPayload.fromBytes(frame.payload)
                            reportErrorOnce(err.errorCode, err.errorMessage)
                            throw SecurityException("${err.errorCode}: ${err.errorMessage}")
                        }
                    }
                }

                if (isCancelled.get()) {
                    throw CancellationException("Phiên truyền đã bị người dùng hủy")
                }

                // Bước 8: Xác thực toàn vẹn tệp SHA-256
                currentState = TransferEngineState.VERIFYING
                callback?.onStateChanged(currentState)

                checkpointTracker.flushFinal(fileChannel)
                fileChannel.close()
                raf.close()

                val calculatedSha256 = Sha256StreamCalculator.calculateFileSha256(tempTargetFile)
                val isVerified = calculatedSha256.equals(manifestItem.sha256, ignoreCase = true)

                if (isVerified) {
                    if (finalTargetFile.exists()) finalTargetFile.delete()
                    val renameSuccess = tempTargetFile.renameTo(finalTargetFile)
                    if (!renameSuccess) {
                        tempTargetFile.inputStream().use { input ->
                            finalTargetFile.outputStream().use { output -> input.copyTo(output) }
                        }
                        SafeFileDeleter.wipeAndSanitizeFile(tempTargetFile)
                    }
                    val finalResultFile = finalTargetFile
                    sessionDao?.updateSessionFile(sessionId, finalResultFile.absolutePath)

                    channel.sendFrame(
                        serializer.buildVerifyResultFrame(
                            streamId = streamId,
                            payload = VerifyResultPayload(sessionId, VerifyResultPayload.STATUS_SUCCESS, calculatedSha256)
                        )
                    )

                    currentState = TransferEngineState.COMPLETED
                    callback?.onStateChanged(currentState)
                    callback?.onCompleted(sessionId, calculatedSha256)

                    Result.success(finalResultFile)
                } else {
                    channel.sendFrame(
                        serializer.buildVerifyResultFrame(
                            streamId = streamId,
                            payload = VerifyResultPayload(sessionId, VerifyResultPayload.STATUS_CHECKSUM_FAILED, calculatedSha256)
                        )
                    )
                    SafeFileDeleter.wipeAndSanitizeFile(tempTargetFile)
                    currentState = TransferEngineState.FAILED
                    callback?.onStateChanged(currentState)
                    val err = "Sai lệch mã băm SHA-256: kỳ vọng ${manifestItem.sha256}, thực tế $calculatedSha256"
                    reportErrorOnce(ErrorCode.ERR_CHECKSUM_MISMATCH, err)
                    Result.failure(SecurityException(err))
                }
            } catch (streamErr: Exception) {
                if (!isCancelled.get() &&
                    streamErr !is SecurityException &&
                    streamErr !is DomainError &&
                    streamErr !is CancellationException &&
                    fileChannel.isOpen
                ) {
                    runCatching { checkpointTracker.flushFinal(fileChannel) }
                }
                throw streamErr
            } finally {
                runCatching { fileChannel.close() }
                runCatching { raf.close() }
            }
        } catch (e: Exception) {
            currentState = if (isCancelled.get()) TransferEngineState.CANCELLED else TransferEngineState.FAILED
            callback?.onStateChanged(currentState)
            if (!isCancelled.get()) {
                val (code, friendlyMsg) = classifyLanReceiverError(e)
                reportErrorOnce(code, friendlyMsg)
            }
            if (tempFile != null && tempFile!!.exists() && isCancelled.get()) {
                SafeFileDeleter.wipeAndSanitizeFile(tempFile!!)
            }
            Result.failure(e)
        } finally {
            activeReceiverCallback = null
            activeReceiverChannel = null
            runCatching { tlsChannel?.close() }
            runCatching { socket.close() }
            activeSocket = null
        }
    }

    private fun classifyLanReceiverError(e: Exception): Pair<String, String> {
        return when {
            e is DomainError -> e.code to e.technicalMessage
            e is java.net.SocketTimeoutException ->
                ErrorCode.ERR_SERVER_TIMEOUT to "Không nhận được dữ liệu từ máy gửi (quá thời gian chờ). Kiểm tra kết nối mạng và bấm «Tiếp tục nhận»."
            e.cause is DomainError.InvalidCredential || e.message?.contains(ErrorCode.ERR_INVALID_CREDENTIAL) == true ->
                ErrorCode.ERR_INVALID_CREDENTIAL to (e.message?.takeIf { it.isNotBlank() } ?: DomainError.InvalidCredential.technicalMessage)
            e.cause is DomainError.CryptoTampered || e.message?.contains(ErrorCode.ERR_CRYPTO_TAMPERED) == true ->
                ErrorCode.ERR_CRYPTO_TAMPERED to (e.message?.takeIf { it.isNotBlank() } ?: DomainError.CryptoTampered.technicalMessage)
            else ->
                ErrorCode.ERR_SYSTEM_EXCEPTION to "Kết nối Wi-Fi nội bộ bị ngắt trước khi hoàn tất phiên."
        }
    }
}
