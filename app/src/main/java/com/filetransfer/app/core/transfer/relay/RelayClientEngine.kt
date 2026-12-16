package com.filetransfer.app.core.transfer.relay

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.network.relay.AttachStreamRequest
import com.filetransfer.app.core.network.relay.AttachStreamResponse
import com.filetransfer.app.core.network.relay.RelayWebSocketConnection
import com.filetransfer.app.core.network.tls.TlsContextFactory
import com.filetransfer.app.core.network.tls.TlsSecureChannel
import com.filetransfer.app.core.platform.network.NetworkConfig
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
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.model.ISourceContentReader
import com.filetransfer.app.domain.model.OutgoingFileSource
import com.filetransfer.app.domain.model.TransferSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.json.JSONArray
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Động cơ Truyền tải Chuyển tiếp Internet Zero-Knowledge Relay (`ADR-03 [T1]`, `ADR-08 [8B]`).
 *
 * - Sử dụng cùng một lớp [TlsSecureChannel] (TLS mTLS + QR Certificate Pinning) như LAN TCP.
 * - Go Relay chỉ định tuyến bằng cặp vé một chiều (`relayTicketSender` + `peerTicketHash` / `relayTicketReceiver`)
 *   và chỉ nhìn thấy các bản ghi TLS 1.3/1.2 đã mã hóa (Zero-Knowledge 100%).
 * - Mọi khung tin điều khiển & dữ liệu (`0x01..0x09`) đều đi trong TLS Record Layer với `writeLock` an toàn đa luồng.
 * - Định danh thiết bị nhận (`fp_R`) lấy trực tiếp từ chứng chỉ mTLS đã kiểm chứng (xóa bỏ lỗi `"receiver_fp"`).
 */
class RelayClientEngine(
    private val bufferPool: BufferPoolManager = BufferPoolManager(),
    private val sessionDao: TransferSessionDao? = null,
    private val checkpointThresholdBytes: Long = AppConstants.FlowControl.CHECKPOINT_THRESHOLD_RELAY,
    private val keyManager: IKeyManager = SoftwareKeyManager(),
    private val storageAuditor: IStorageAuditor = StatFsStorageAuditor(),
    private val okHttpClient: OkHttpClient = RelayWebSocketConnection.defaultClient,
    private val sourceReader: ISourceContentReader? = null
) {
    companion object {
        fun isCryptoOrManifestTamperError(error: Throwable): Boolean {
            val msg = error.message ?: return false
            return msg.contains(ErrorCode.ERR_CRYPTO_TAMPERED) ||
                msg.contains("0x305") ||
                msg.contains(ErrorCode.ERR_MANIFEST_MISMATCH) ||
                msg.contains("0x306")
        }

        fun isNonRetryableSecurityRejection(error: Throwable): Boolean {
            if (error is SecurityException ||
                error is DomainError.InvalidCredential ||
                error is DomainError.DeviceRejected ||
                error is DomainError.SessionExpired ||
                error is DomainError.SessionRevoked ||
                error is DomainError.ManifestMismatch ||
                error is DomainError.InsufficientStorage ||
                error is DomainError.ProtocolVersionMismatch ||
                error is DomainError.SessionFull
            ) {
                return true
            }
            val msg = error.message ?: return false
            return msg.contains(ErrorCode.ERR_DEVICE_REJECTED) ||
                msg.contains("0x102") ||
                msg.contains(ErrorCode.ERR_INVALID_CREDENTIAL) ||
                msg.contains("0x101") ||
                msg.contains(ErrorCode.ERR_SESSION_EXPIRED) ||
                msg.contains("0x103") ||
                msg.contains(ErrorCode.ERR_SESSION_REVOKED) ||
                msg.contains("0x106") ||
                msg.contains(ErrorCode.ERR_SESSION_FULL) ||
                msg.contains("0x105") ||
                msg.contains(ErrorCode.ERR_INSUFFICIENT_STORAGE) ||
                msg.contains("0x302") ||
                msg.contains("từ chối", ignoreCase = true) ||
                isCryptoOrManifestTamperError(error)
        }
    }

    private val serializer = FrameSerializer()
    private val isSenderRole = AtomicBoolean(false)
    private val senderPaused = AtomicBoolean(false)
    private val receiverPaused = AtomicBoolean(false)
    private val pausedBySender = AtomicBoolean(false)
    private val pausedByLocalReceiver = AtomicBoolean(false)
    private val isCancelled = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val abortedWithoutWipe = AtomicBoolean(false)
    private val controlIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var activeConnection: RelayWebSocketConnection? = null
    @Volatile
    private var activeChannel: TlsSecureChannel? = null
    @Volatile
    private var activePeerFingerprint: String? = null
    @Volatile
    private var activePartFile: File? = null
    @Volatile
    private var activeCallback: TransferProgressCallback? = null

    @Volatile
    private var currentState: TransferEngineState = TransferEngineState.IDLE

    fun getState(): TransferEngineState = currentState

    fun wasCancelled(): Boolean = isCancelled.get()

    internal fun activeTransportReadTimeoutMsForTest(): Long? = activeConnection?.getTransportReadTimeout()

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

    fun resetSenderPauseState() {
        senderPaused.set(false)
        receiverPaused.set(false)
        isPaused.set(false)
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
        activeCallback?.onStateChanged(currentState)
        activeCallback?.onPauseOriginChanged(pausedByS)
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
        if (isSenderRole.get()) {
            senderPaused.set(true)
            isPaused.set(true)
            currentState = TransferEngineState.PAUSED
            activeCallback?.onStateChanged(currentState)
            activeCallback?.onPauseOriginChanged(true)
            val ch = activeChannel
            runControlIo {
                ch?.sendFrame(
                    serializer.buildControlSignalFrame(
                        1,
                        ControlSignalPayload(
                            command = ControlSignalPayload.CMD_PAUSE,
                            reasonCode = ControlSignalPayload.REASON_SENDER_PAUSE
                        )
                    )
                )
            }
        } else {
            pausedByLocalReceiver.set(true)
            syncReceiverPauseState()
            val ch = activeChannel
            runControlIo {
                ch?.sendFrame(
                    serializer.buildControlSignalFrame(
                        1,
                        ControlSignalPayload(
                            command = ControlSignalPayload.CMD_PAUSE,
                            reasonCode = ControlSignalPayload.REASON_RECEIVER_PAUSE
                        )
                    )
                )
            }
        }
    }

    fun resume() {
        if (isSenderRole.get()) {
            senderPaused.set(false)
            val stillSelfPaused = receiverPaused.get()
            isPaused.set(stillSelfPaused)
            currentState = if (stillSelfPaused) TransferEngineState.PAUSED else TransferEngineState.TRANSFERRING
            activeCallback?.onStateChanged(currentState)
            activeCallback?.onPauseOriginChanged(false)
            val ch = activeChannel
            runControlIo {
                ch?.sendFrame(
                    serializer.buildControlSignalFrame(
                        1,
                        ControlSignalPayload(
                            command = ControlSignalPayload.CMD_RESUME,
                            reasonCode = ControlSignalPayload.REASON_SENDER_PAUSE
                        )
                    )
                )
            }
        } else {
            if (pausedBySender.get()) {
                // Người gửi đang khóa tạm dừng toàn phiên: máy nhận không được phép tự mở khóa
                syncReceiverPauseState()
                return
            }
            pausedByLocalReceiver.set(false)
            syncReceiverPauseState()
            val ch = activeChannel
            runControlIo {
                ch?.sendFrame(
                    serializer.buildControlSignalFrame(
                        1,
                        ControlSignalPayload(
                            command = ControlSignalPayload.CMD_RESUME,
                            reasonCode = ControlSignalPayload.REASON_RECEIVER_PAUSE
                        )
                    )
                )
            }
        }
    }

    /**
     * Đóng kết nối WebSocket Relay đang chờ rảnh (hoặc cưỡng chế đóng nếu mạng vừa chuyển đổi/khôi phục hoàn toàn)
     * để vòng lặp phía Sender tái gắn kết nối mới ngay trên giao diện mạng hiện tại.
     */
    fun closeIdleConnectionForNetworkChange() {
        resetConnectionForNetworkChange(forceWhenActive = false)
    }

    fun resetConnectionForNetworkChange(forceWhenActive: Boolean = false) {
        if (!forceWhenActive && activePeerFingerprint != null) return
        val ch = activeChannel
        val conn = activeConnection ?: return
        runControlIo {
            if (forceWhenActive) {
                runCatching { ch?.close() }
                runCatching { conn.abort() }
            } else {
                runCatching { conn.close(1001, "Network changed") }
            }
        }
    }

    /**
     * Ngắt tức thì kết nối hiện tại khi phát hiện thiết bị vừa mất mạng,
     * không bật [abortedWithoutWipe] để vòng lặp retry tự động chuyển sang chờ mạng phục hồi.
     */
    fun interruptActiveAttemptForNetworkLoss() {
        val ch = activeChannel
        val conn = activeConnection
        runControlIo {
            runCatching { ch?.close() }
            runCatching { conn?.abort() }
        }
    }

    /**
     * Dừng nỗ lực kết nối/chờ nhận hiện tại mà KHÔNG xóa tệp tạm đã tải dở,
     * phục vụ nút "Dừng chờ" để người dùng có thể bấm "Tiếp tục nhận" lại sau.
     */
    fun abortAttemptKeepingTemp() {
        abortedWithoutWipe.set(true)
        val ch = activeChannel
        val conn = activeConnection
        activeChannel = null
        activeConnection = null
        runControlIo {
            runCatching { ch?.close() }
            runCatching { conn?.abort() }
        }
    }

    /**
     * Ngắt nhẹ kết nối Relay hiện tại khi cùng máy nhận đã chuyển về kết nối trực tiếp qua LAN,
     * không bật `isCancelled` và không gửi `CMD_REVOKE` để Receiver tiếp tục tải trên LAN.
     */
    fun abortActivePeerAttemptForReconnect(fingerprint: String): Boolean {
        if (activePeerFingerprint != fingerprint) return false
        val ch = activeChannel
        val conn = activeConnection
        activePeerFingerprint = null
        activeChannel = null
        activeConnection = null
        runControlIo {
            runCatching { ch?.close() }
            runCatching { conn?.close(1001, "Superseded by LAN reconnect") }
        }
        return true
    }

    /**
     * Thu hồi kết nối Relay đang hoạt động nếu khớp `fp_R` (đồng bộ Revoke xuyên LAN & Relay).
     */
    fun revokeReceiver(fingerprint: String): Boolean {
        if (activePeerFingerprint != fingerprint) return false
        isCancelled.set(true)
        val ch = activeChannel
        val conn = activeConnection
        activePeerFingerprint = null
        activeChannel = null
        activeConnection = null
        runControlIo {
            ch?.sendControlFrameBestEffortAndClose(
                serializer.buildControlSignalFrame(
                    1,
                    ControlSignalPayload(command = ControlSignalPayload.CMD_REVOKE, reasonCode = 0x106)
                )
            )
            runCatching { conn?.close(1000, "Receiver revoked") }
        }
        return true
    }

    fun cancel() {
        isCancelled.set(true)
        currentState = TransferEngineState.CANCELLED
        val ch = activeChannel
        val conn = activeConnection
        val partFile = activePartFile
        activeChannel = null
        activeConnection = null
        activePartFile = null
        runControlIo {
            ch?.sendControlFrameBestEffortAndClose(
                serializer.buildControlSignalFrame(
                    1,
                    ControlSignalPayload(command = ControlSignalPayload.CMD_CANCEL, reasonCode = 0)
                )
            )
            runCatching { conn?.close(1000, "Người dùng đã hủy phiên") }
            partFile?.let {
                runCatching { SafeFileDeleter.wipeAndSanitizeFile(it) }
            }
        }
    }

    internal fun resolvePreflightTimeoutMs(
        relayWsUrl: String,
        requestedTimeoutMs: Long? = null
    ): Long {
        if (requestedTimeoutMs != null) return requestedTimeoutMs
        return if (NetworkConfig.isRemoteSecureRelayUrl(relayWsUrl)) {
            AppConstants.Timeout.RELAY_REMOTE_PREFLIGHT_TIMEOUT_MS
        } else {
            AppConstants.Timeout.RELAY_PREFLIGHT_TIMEOUT_MS
        }
    }

    /**
     * Kiểm chứng khả năng hoạt động thực tế của một Relay Server (WebSocket ATTACH_STREAM probe).
     */
    suspend fun verifyRelayCapability(
        relayWsUrl: String,
        timeoutMs: Long? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (relayWsUrl.isBlank()) return@withContext false
        val effectiveTimeoutMs = resolvePreflightTimeoutMs(relayWsUrl, timeoutMs)
        val probeConn = RelayWebSocketConnection(okHttpClient)
        val ok = try {
            withTimeout(effectiveTimeoutMs) {
                probeConn.connect(relayWsUrl, effectiveTimeoutMs)
                val probeStreamId = "probe-${UUID.randomUUID()}"
                val probeReq = AttachStreamRequest(
                    streamId = probeStreamId,
                    role = "SENDER",
                    authTicket = "probe-ticket-${UUID.randomUUID()}",
                    ttlSeconds = 10
                )
                probeConn.sendText(probeReq.toJson())
                val respStr = probeConn.receiveText(effectiveTimeoutMs)
                val resp = AttachStreamResponse.fromJson(respStr)
                resp.isSuccess
            }
        } catch (_: TimeoutCancellationException) {
            false
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            false
        } finally {
            runCatching { probeConn.close(1000, "Probe complete") }
        }
        if (ok) {
            NetworkConfig.markRelayAwake(streamOrHealthUrl = relayWsUrl)
        }
        ok
    }

    suspend fun selectAvailableRelay(
        candidates: List<String>,
        timeoutMs: Long? = null
    ): String? {
        val uniqueCandidates = candidates.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (uniqueCandidates.isEmpty()) return null
        if (uniqueCandidates.size == 1) {
            val onlyUrl = uniqueCandidates.first()
            return onlyUrl.takeIf { verifyRelayCapability(it, timeoutMs) }
        }
        return coroutineScope {
            val jobs = uniqueCandidates.map { url ->
                async(Dispatchers.IO) {
                    if (verifyRelayCapability(url, timeoutMs)) url else null
                }
            }
            for (job in jobs) {
                val winner = job.await()
                if (!winner.isNullOrBlank()) {
                    jobs.forEach { if (it !== job) it.cancel() }
                    return@coroutineScope winner
                }
            }
            null
        }
    }

    // =========================================================================
    // SENDER FLOW VIA RELAY (DUAL-TICKET 8B + UNIFIED T1 TLS mTLS)
    // =========================================================================

    suspend fun sendFileViaRelayWithRetry(
        relayWsUrl: String,
        session: TransferSession,
        fileChannel: FileChannel? = null,
        expectedSha256: String,
        relayAuthTicket: String = session.sessionToken,
        peerTicketHash: String = "",
        callback: TransferProgressCallback? = null,
        peerValidator: (suspend (ConnectRequestPayload) -> Boolean)? = null,
        onPeerConnected: ((DeviceProfile) -> Unit)? = null,
        ttlSeconds: Int = 0,
        maxRetries: Int = AppConstants.Retry.MAX_RELAY_RETRIES,
        sources: List<OutgoingFileSource> = emptyList()
    ): Boolean {
        isCancelled.set(false)
        var attempt = 0
        val backoffDelays = AppConstants.Retry.BACKOFF_DELAYS_MS

        while (attempt <= maxRetries && !isCancelled.get()) {
            try {
                return sendFileViaRelay(
                    relayWsUrl = relayWsUrl,
                    session = session,
                    fileChannel = fileChannel,
                    expectedSha256 = expectedSha256,
                    relayAuthTicket = relayAuthTicket,
                    peerTicketHash = peerTicketHash,
                    callback = callback,
                    peerValidator = peerValidator,
                    onPeerConnected = onPeerConnected,
                    ttlSeconds = ttlSeconds,
                    sources = sources,
                    initialConnectState = if (attempt > 0) TransferEngineState.RECONNECTING else TransferEngineState.CONNECTING
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isCancelled.get()) return false
                if (isNonRetryableSecurityRejection(e)) {
                    currentState = TransferEngineState.FAILED
                    callback?.onStateChanged(currentState)
                    throw e
                }
                attempt++
                if (attempt > maxRetries) {
                    currentState = TransferEngineState.FAILED
                    callback?.onError(ErrorCode.ERR_RELAY_UNAVAILABLE, "ERR_RELAY_UNAVAILABLE: Không thể kết nối tới Relay sau $maxRetries lần thử lại")
                    callback?.onStateChanged(currentState)
                    throw e
                }
                val delayMs = backoffDelays.getOrElse(attempt - 1) { 4000L }
                currentState = TransferEngineState.RECONNECTING
                callback?.onStateChanged(currentState)
                callback?.onError(ErrorCode.ERR_RELAY_UNAVAILABLE, "Mất kết nối tới Relay. Thử lại sau ${delayMs / 1000} giây (Lần $attempt/$maxRetries)...")
                delay(delayMs)
            }
        }
        return false
    }

    suspend fun sendFileViaRelay(
        relayWsUrl: String,
        session: TransferSession,
        fileChannel: FileChannel? = null,
        expectedSha256: String,
        relayAuthTicket: String = session.sessionToken,
        peerTicketHash: String = "",
        callback: TransferProgressCallback? = null,
        peerValidator: (suspend (ConnectRequestPayload) -> Boolean)? = null,
        onPeerConnected: ((DeviceProfile) -> Unit)? = null,
        ttlSeconds: Int = 0,
        sources: List<OutgoingFileSource> = emptyList(),
        initialConnectState: TransferEngineState = TransferEngineState.CONNECTING
    ): Boolean = withContext(Dispatchers.IO) {
        require(sources.isNotEmpty() || fileChannel != null) {
            "Phải cung cấp sources hoặc fileChannel để truyền qua Relay"
        }
        isSenderRole.set(true)
        isCancelled.set(false)
        receiverPaused.set(false)
        isPaused.set(senderPaused.get())
        activeCallback = callback
        currentState = initialConnectState
        callback?.onStateChanged(currentState)

        if (!keyManager.hasKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)) {
            keyManager.generateDeviceKeyPair()
        }
        val serverSslContext = TlsContextFactory.createMtlsServerSslContext(
            keyManager.getTlsKeyManager(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)
        )

        val connection = RelayWebSocketConnection(okHttpClient)
        activeConnection = connection

        val initialOffset = sessionDao?.getSessionById(session.sessionId)?.confirmedOffset ?: session.confirmedOffset
        val confirmedOffset = AtomicLong(initialOffset)
        val connectionLost = AtomicBoolean(false)
        val verifyResultDeferred = CompletableDeferred<VerifyResultPayload>()
        var readerJob: Job? = null
        var tlsChannel: TlsSecureChannel? = null
        val streamIdInt = 1

        try {
            connection.connect(relayWsUrl)

            // 1. Gửi bản tin ATTACH_STREAM (ADR-08 [8B]: tách biệt relayTicketSender & peerTicketHash)
            val attachReq = AttachStreamRequest(
                streamId = session.sessionId,
                role = "SENDER",
                authTicket = relayAuthTicket,
                peerTicketHash = peerTicketHash.takeIf { it.isNotBlank() },
                ttlSeconds = ttlSeconds
            )
            connection.sendText(attachReq.toJson())

            val attachResp = AttachStreamResponse.fromJson(connection.receiveText())
            if (attachResp.isBusy) {
                val busyMsg = attachResp.message ?: "Kênh chuyển tiếp Relay đang bận phục vụ thiết bị khác. Vui lòng chờ lượt hoặc kết nối cùng Wi-Fi."
                throw IOException("${ErrorCode.ERR_RELAY_CHANNEL_BUSY}: $busyMsg")
            }
            if (!attachResp.isSuccess) {
                throw IOException("Relay từ chối gắn kết nối: ${attachResp.message}")
            }

            // 2. Nâng cấp trực tiếp luồng binary WebSocket lên TLS mTLS (`T1`)
            currentState = TransferEngineState.HANDSHAKING
            callback?.onStateChanged(currentState)

            val channel = TlsSecureChannel.openAsServer(
                transport = connection.asByteFrameTransport(
                    readTimeoutMs = maxOf(
                        AppConstants.Timeout.WS_STREAM_TIMEOUT_MS,
                        if (ttlSeconds > 0) ttlSeconds * 1000L else AppConstants.Timeout.QR_TTL_MS
                    )
                ),
                serverSslContext = serverSslContext
            )
            tlsChannel = channel
            activeChannel = channel
            val verifiedReceiverFp = channel.peerFingerprintHex
            activePeerFingerprint = verifiedReceiverFp
            connection.setTransportReadTimeout(AppConstants.Timeout.RELAY_HANDSHAKE_TIMEOUT_MS)

            // 3. Nhận 0x01 CONNECT_REQUEST bên trong kênh TLS
            val peerAuthFrame = channel.receiveFrame()
            if (peerAuthFrame.msgType == ChunkFrame.TYPE_ERROR_ALERT) {
                val errPayload = ErrorAlertPayload.fromBytes(peerAuthFrame.payload)
                callback?.onError(errPayload.errorCode, errPayload.errorMessage)
                throw SecurityException("${errPayload.errorCode}: ${errPayload.errorMessage}")
            }
            if (peerAuthFrame.msgType != ChunkFrame.TYPE_CONNECT_REQUEST) {
                throw IOException("Khung tin mong đợi CONNECT_REQUEST (0x01), nhận được: ${peerAuthFrame.msgType}")
            }
            val rawPeerAuth = ConnectRequestPayload.fromBytes(peerAuthFrame.payload)

            // Xác thực constant-time `sessionToken` bên trong TLS
            if (session.sessionToken.isNotBlank()) {
                val matched = MessageDigest.isEqual(
                    rawPeerAuth.sessionToken.toByteArray(Charsets.UTF_8),
                    session.sessionToken.toByteArray(Charsets.UTF_8)
                )
                if (!matched) {
                    runCatching {
                        channel.sendFrame(
                            serializer.buildErrorAlertFrame(
                                streamIdInt,
                                ErrorAlertPayload(ErrorCode.ERR_INVALID_CREDENTIAL, DomainError.InvalidCredential.technicalMessage)
                            )
                        )
                    }
                    callback?.onError(ErrorCode.ERR_INVALID_CREDENTIAL, "Mã xác thực phiên của bên nhận không hợp lệ")
                    throw DomainError.InvalidCredential
                }
            }

            // Thay thế fingerprint tự khai báo bằng `verifiedReceiverFp` do TLS mTLS chứng thực!
            val verifiedAuthPayload = rawPeerAuth.copy(deviceFingerprint = verifiedReceiverFp)

            // 4. Phê duyệt thiết bị (Manual Approval / ReceiverRegistry) SAU khi mTLS + Token đã xác thực
            if (peerValidator != null) {
                runCatching {
                    channel.sendFrame(
                        serializer.buildConnectPendingFrame(
                            streamIdInt,
                            ConnectPendingPayload(
                                timeoutSeconds = AppConstants.Timeout.APPROVAL_WAIT_TIMEOUT_MS / 1000,
                                message = "Đang chờ người gửi phê duyệt kết nối..."
                            )
                        )
                    )
                }
                val isApproved = try {
                    peerValidator.invoke(verifiedAuthPayload)
                } catch (e: DomainError.SessionFull) {
                    runCatching {
                        channel.sendFrame(
                            serializer.buildErrorAlertFrame(
                                streamIdInt,
                                ErrorAlertPayload(ErrorCode.ERR_SESSION_FULL, "Phiên chia sẻ đã đủ số lượng máy nhận tối đa (${e.maxCapacity} máy).")
                            )
                        )
                    }
                    throw e
                } catch (e: DomainError) {
                    val alertMsg = when (e) {
                        is DomainError.SessionExpired -> "Mã chia sẻ đã hết thời hạn hiệu lực. Nhờ người gửi tạo mã mới."
                        is DomainError.DeviceRejected -> "Yêu cầu kết nối của bạn đã bị người gửi từ chối."
                        else -> e.technicalMessage
                    }
                    runCatching {
                        channel.sendFrame(
                            serializer.buildErrorAlertFrame(
                                streamIdInt,
                                ErrorAlertPayload(e.code, alertMsg)
                            )
                        )
                    }
                    throw e
                }
                if (!isApproved) {
                    runCatching {
                        channel.sendFrame(
                            serializer.buildErrorAlertFrame(
                                streamIdInt,
                                ErrorAlertPayload(ErrorCode.ERR_DEVICE_REJECTED, "Yêu cầu kết nối của bạn đã bị người gửi từ chối.")
                            )
                        )
                    }
                    throw DomainError.DeviceRejected
                }
            }

            val peerProfile = DeviceProfile(
                manufacturer = verifiedAuthPayload.deviceManufacturer.ifBlank { "Android" },
                model = verifiedAuthPayload.deviceModel.ifBlank { "Receiver" },
                fingerprint = verifiedReceiverFp
            )
            onPeerConnected?.invoke(peerProfile)

            // 5. Gửi 0x02 CONNECT_ACCEPTED (SESSION_MANIFEST) bên trong kênh TLS
            val isSourceBatch = sources.size > 1
            val effectiveTransferType = when {
                sources.isNotEmpty() && isSourceBatch -> ConnectAcceptedPayload.TRANSFER_TYPE_BATCH_FILES
                sources.isNotEmpty() -> ConnectAcceptedPayload.TRANSFER_TYPE_SINGLE_FILE
                else -> session.transferType.name
            }
            val manifestItems = if (sources.isNotEmpty()) {
                sources.map { src ->
                    ManifestItemPayload(
                        relativePath = src.fileName,
                        fileSize = src.sizeBytes,
                        mimeType = src.mimeType,
                        sha256 = src.sha256.ifBlank { expectedSha256 }
                    )
                }
            } else {
                parseManifestItems(session, expectedSha256)
            }
            val acceptPayload = ConnectAcceptedPayload(
                status = ConnectAcceptedPayload.STATUS_APPROVED,
                transferType = effectiveTransferType,
                manifest = manifestItems
            )
            // Giữ timeout 90s cho bước chờ 0x03 REQUEST_STREAM (máy nhận có thể mở cảnh báo tệp rủi ro)
            connection.setTransportReadTimeout(AppConstants.Timeout.RELAY_VERIFY_RESULT_TIMEOUT_MS)
            channel.sendFrame(serializer.buildConnectAcceptedFrame(streamIdInt, acceptPayload))

            // 6. Chờ 0x03 REQUEST_STREAM mang startOffset (sau khi Receiver kiểm tra TOCTOU/StatFs/FileRisk)
            val streamReqFrame = channel.receiveFrame()
            if (streamReqFrame.msgType == ChunkFrame.TYPE_ERROR_ALERT) {
                val errPayload = ErrorAlertPayload.fromBytes(streamReqFrame.payload)
                callback?.onError(errPayload.errorCode, errPayload.errorMessage)
                throw SecurityException("${errPayload.errorCode}: ${errPayload.errorMessage}")
            }
            if (streamReqFrame.msgType == ChunkFrame.TYPE_CONTROL_SIGNAL) {
                val sig = ControlSignalPayload.fromBytes(streamReqFrame.payload)
                if (sig.command == ControlSignalPayload.CMD_CANCEL) {
                    isCancelled.set(true)
                    return@withContext false
                }
            }
            if (streamReqFrame.msgType != ChunkFrame.TYPE_REQUEST_STREAM) {
                throw IOException("Khung tin mong đợi REQUEST_STREAM (0x03), nhận được: ${streamReqFrame.msgType}")
            }
            val startOffset = RequestStreamPayload.fromBytes(streamReqFrame.payload).startOffset
            if (startOffset > confirmedOffset.get()) {
                confirmedOffset.set(startOffset)
            }

            // Hạ timeout đọc về SOCKET_READ_TIMEOUT_MS (15s) TRƯỚC khi launch readerJob để lượt đọc ACK đầu tiên không bị kẹt 300s
            connection.setTransportReadTimeout(AppConstants.Timeout.SOCKET_READ_TIMEOUT_MS.toLong())

            // 7. Coroutine đọc ACK / CONTROL_SIGNAL / VERIFY_RESULT song song trên TLS channel
            readerJob = launch(Dispatchers.IO) {
                try {
                    while (isActive && !isCancelled.get()) {
                        val frame = try {
                            channel.receiveFrame()
                        } catch (timeout: java.net.SocketTimeoutException) {
                            if (isPaused.get()) {
                                continue
                            }
                            throw timeout
                        }
                        when (frame.msgType) {
                            ChunkFrame.TYPE_CHUNK_ACK -> {
                                val ack = ChunkAckPayload.fromBytes(frame.payload)
                                confirmedOffset.set(ack.confirmedOffset)
                                sessionDao?.updateCheckpoint(session.sessionId, ack.confirmedOffset)
                            }
                            ChunkFrame.TYPE_VERIFY_RESULT -> {
                                verifyResultDeferred.complete(VerifyResultPayload.fromBytes(frame.payload))
                                break
                            }
                            ChunkFrame.TYPE_CONTROL_SIGNAL -> {
                                val sig = ControlSignalPayload.fromBytes(frame.payload)
                                when (sig.command) {
                                    ControlSignalPayload.CMD_PAUSE -> {
                                        receiverPaused.set(true)
                                        isPaused.set(true)
                                        currentState = TransferEngineState.PAUSED
                                        callback?.onStateChanged(currentState)
                                        callback?.onPauseOriginChanged(senderPaused.get())
                                    }
                                    ControlSignalPayload.CMD_RESUME -> {
                                        if (senderPaused.get()) {
                                            // Phiên đang bị người gửi khóa tạm dừng: giữ nguyên khóa và đồng bộ lại cho máy nhận
                                            runCatching {
                                                channel.sendFrame(
                                                    serializer.buildControlSignalFrame(
                                                        streamIdInt,
                                                        ControlSignalPayload(
                                                            command = ControlSignalPayload.CMD_PAUSE,
                                                            reasonCode = ControlSignalPayload.REASON_SENDER_PAUSE
                                                        )
                                                    )
                                                )
                                            }
                                            currentState = TransferEngineState.PAUSED
                                            callback?.onStateChanged(currentState)
                                            callback?.onPauseOriginChanged(true)
                                        } else {
                                            receiverPaused.set(false)
                                            isPaused.set(false)
                                            currentState = TransferEngineState.TRANSFERRING
                                            callback?.onStateChanged(currentState)
                                            callback?.onPauseOriginChanged(false)
                                        }
                                    }
                                    ControlSignalPayload.CMD_CANCEL, ControlSignalPayload.CMD_REVOKE -> {
                                        isCancelled.set(true)
                                        verifyResultDeferred.completeExceptionally(CancellationException("Phía nhận hủy phiên"))
                                        break
                                    }
                                }
                            }
                            ChunkFrame.TYPE_ERROR_ALERT -> {
                                val err = ErrorAlertPayload.fromBytes(frame.payload)
                                verifyResultDeferred.completeExceptionally(SecurityException("${err.errorCode}: ${err.errorMessage}"))
                                break
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (!verifyResultDeferred.isCompleted) {
                        connectionLost.set(true)
                        verifyResultDeferred.completeExceptionally(e)
                    }
                } finally {
                    if (!verifyResultDeferred.isCompleted) {
                        connectionLost.set(true)
                        verifyResultDeferred.completeExceptionally(EOFException("Kết nối Relay bị đóng trước khi nhận VERIFY_RESULT"))
                    }
                }
            }

            // 8. Stream dữ liệu tệp tin bên trong TLS Record Layer với Sliding Window Backpressure
            if (senderPaused.get()) {
                runCatching {
                    channel.sendFrame(
                        serializer.buildControlSignalFrame(
                            streamIdInt,
                            ControlSignalPayload(
                                command = ControlSignalPayload.CMD_PAUSE,
                                reasonCode = ControlSignalPayload.REASON_SENDER_PAUSE
                            )
                        )
                    )
                }
                currentState = TransferEngineState.PAUSED
                callback?.onStateChanged(currentState)
                callback?.onPauseOriginChanged(true)
            } else {
                currentState = TransferEngineState.TRANSFERRING
                callback?.onStateChanged(currentState)
            }

            if (sources.isNotEmpty()) {
                val totalSourceBytes = sources.sumOf { it.sizeBytes }
                val initialSeq = if (isSourceBatch) 0 else (startOffset / bufferPool.bufferSize).toInt()
                try {
                    SequentialBatchStreamer.streamSourcesToChannel(
                        sources = sources,
                        sourceReader = sourceReader,
                        channel = channel,
                        streamId = streamIdInt,
                        serializer = serializer,
                        bufferPool = bufferPool,
                        startOffset = startOffset,
                        totalBytes = totalSourceBytes,
                        initialChunkSeq = initialSeq,
                        isCancelled = { isCancelled.get() || connectionLost.get() || !connection.isOpen() },
                        isPaused = { senderPaused.get() || receiverPaused.get() },
                        waitForBackpressure = { offset ->
                            while (
                                offset - confirmedOffset.get() >= AppConstants.FlowControl.MAX_INFLIGHT_BYTES &&
                                !isCancelled.get() &&
                                !connectionLost.get() &&
                                connection.isOpen()
                            ) {
                                delay(AppConstants.Timeout.BACKPRESSURE_POLL_INTERVAL_MS)
                            }
                            !isCancelled.get() && !connectionLost.get() && connection.isOpen()
                        },
                        onProgress = { transferred, total, speed ->
                            callback?.onProgress(transferred, total, speed)
                        }
                    )
                } catch (ioe: IOException) {
                    if (ioe is SequentialBatchStreamer.SourceReadException) {
                        runCatching {
                            channel.sendFrame(
                                serializer.buildErrorAlertFrame(
                                    streamIdInt,
                                    ErrorAlertPayload(ErrorCode.ERR_MANIFEST_MISMATCH, ioe.message ?: "Lỗi đọc tệp nguồn")
                                )
                            )
                        }
                    }
                    throw ioe
                }
            } else {
                val rawChannel = fileChannel!!
                val totalBytes = rawChannel.size()
                var currentOffset = startOffset.coerceIn(0L, totalBytes)
                rawChannel.position(currentOffset)
                var chunkSeq = (currentOffset / bufferPool.bufferSize).toInt()
                var lastProgressTime = System.currentTimeMillis()
                var bytesSinceLastProgress = 0L

                while (currentOffset < totalBytes && !isCancelled.get() && !connectionLost.get() && connection.isOpen()) {
                    while ((senderPaused.get() || receiverPaused.get()) && !isCancelled.get() && !connectionLost.get() && connection.isOpen()) {
                        delay(AppConstants.Timeout.PAUSE_POLL_INTERVAL_MS)
                    }
                    if (isCancelled.get() || connectionLost.get() || !connection.isOpen()) break

                    // Sliding Window Flow Control (MAX_INFLIGHT_BYTES = 4 MB)
                    while (
                        currentOffset - confirmedOffset.get() >= AppConstants.FlowControl.MAX_INFLIGHT_BYTES &&
                        !isCancelled.get() &&
                        !connectionLost.get() &&
                        connection.isOpen()
                    ) {
                        delay(AppConstants.Timeout.BACKPRESSURE_POLL_INTERVAL_MS)
                    }
                    if (isCancelled.get() || connectionLost.get() || !connection.isOpen()) break

                    val buffer = bufferPool.acquire()
                    val chunkData = try {
                        val bytesRead = rawChannel.read(ByteBuffer.wrap(buffer))
                        if (bytesRead > 0) buffer.copyOfRange(0, bytesRead) else null
                    } finally {
                        bufferPool.release(buffer)
                    }
                    if (chunkData == null) break

                    val seq = chunkSeq++
                    channel.sendFrame(
                        serializer.buildDataChunkFrame(
                            streamIdInt,
                            DataChunkPayload(chunkSeq = seq, chunkOffset = currentOffset, chunkData = chunkData)
                        )
                    )

                    currentOffset += chunkData.size
                    bytesSinceLastProgress += chunkData.size
                    val now = System.currentTimeMillis()
                    val delta = now - lastProgressTime
                    if (delta >= AppConstants.Timeout.PROGRESS_THROTTLE_INTERVAL_MS || currentOffset >= totalBytes) {
                        val speed = (bytesSinceLastProgress * 1000L) / maxOf(delta, 1L)
                        callback?.onProgress(currentOffset, totalBytes, speed)
                        lastProgressTime = now
                        bytesSinceLastProgress = 0L
                    }
                }
            }

            if (isCancelled.get()) {
                return@withContext false
            }

            if (connectionLost.get() || !connection.isOpen()) {
                // Nếu luồng đọc đã đứt (EOF/timeout), chờ trực tiếp ngoại lệ từ readerJob mà không hiện VERIFYING giả
                verifyResultDeferred.await()
            }

            connection.setTransportReadTimeout(AppConstants.Timeout.RELAY_VERIFY_RESULT_TIMEOUT_MS)
            currentState = TransferEngineState.VERIFYING
            callback?.onStateChanged(currentState)

            val verifyResult = verifyResultDeferred.await()
            if (verifyResult.isSuccess) {
                currentState = TransferEngineState.COMPLETED
                callback?.onStateChanged(currentState)
                callback?.onCompleted(session.sessionId, verifyResult.actualSha256)
                true
            } else {
                currentState = TransferEngineState.FAILED
                callback?.onStateChanged(currentState)
                callback?.onError(ErrorCode.ERR_CHECKSUM_MISMATCH, "Sai lệch SHA-256 phía nhận: ${verifyResult.actualSha256}")
                false
            }
        } finally {
            readerJob?.cancel()
            activeCallback = null
            activePeerFingerprint = null
            activeChannel = null
            runCatching { tlsChannel?.close() }
            connection.close()
            activeConnection = null
        }
    }

    // =========================================================================
    // RECEIVER FLOW VIA RELAY (DUAL-TICKET 8B + UNIFIED T1 TLS mTLS + 11A)
    // =========================================================================

    suspend fun receiveFileViaRelayWithRetry(
        relayWsUrl: String,
        session: TransferSession,
        targetFile: File,
        expectedSha256: String,
        relayAuthTicket: String = session.sessionToken,
        relayClientId: String = "",
        expectedSenderCertSha256: ByteArray? = null,
        localProfile: DeviceProfile? = null,
        expectedTotalBytes: Long = -1L,
        callback: TransferProgressCallback? = null,
        onManifestRiskCheck: (suspend (List<String>) -> Boolean)? = null,
        tempDirectory: File? = null,
        maxRetries: Int = AppConstants.Retry.MAX_RELAY_RETRIES,
        handshakeTimeoutMs: Long = AppConstants.Timeout.RELAY_HANDSHAKE_TIMEOUT_MS,
        backoffDelays: List<Long> = AppConstants.Retry.BACKOFF_DELAYS_MS,
        initialConnectState: TransferEngineState = TransferEngineState.CONNECTING,
        beforeRetryAttempt: (suspend (attempt: Int) -> File?)? = null,
        isNetworkOnline: (() -> Boolean)? = null,
        awaitNetworkReady: (suspend () -> Boolean)? = null
    ): File? {
        isCancelled.set(false)
        abortedWithoutWipe.set(false)
        var attempt = 0

        while (attempt <= maxRetries && !isCancelled.get() && !abortedWithoutWipe.get()) {
            if (awaitNetworkReady != null) {
                val networkReady = awaitNetworkReady.invoke()
                if (!networkReady || isCancelled.get() || abortedWithoutWipe.get()) {
                    return null
                }
            }
            try {
                if (attempt > 0 && beforeRetryAttempt != null) {
                    val lanRecoveredFile = beforeRetryAttempt.invoke(attempt)
                    if (lanRecoveredFile != null) {
                        return lanRecoveredFile
                    }
                }
                if (isCancelled.get() || abortedWithoutWipe.get()) return null
                return receiveFileViaRelay(
                    relayWsUrl = relayWsUrl,
                    session = session,
                    targetFile = targetFile,
                    expectedSha256 = expectedSha256,
                    relayAuthTicket = relayAuthTicket,
                    relayClientId = relayClientId,
                    expectedSenderCertSha256 = expectedSenderCertSha256,
                    localProfile = localProfile,
                    expectedTotalBytes = expectedTotalBytes,
                    callback = callback,
                    onManifestRiskCheck = onManifestRiskCheck,
                    tempDirectory = tempDirectory,
                    initialConnectState = if (attempt > 0) TransferEngineState.RECONNECTING else initialConnectState,
                    handshakeTimeoutMs = handshakeTimeoutMs
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isCancelled.get() || abortedWithoutWipe.get()) return null
                if (isNonRetryableSecurityRejection(e)) {
                    currentState = TransferEngineState.FAILED
                    callback?.onStateChanged(currentState)
                    throw e
                }
                if (isNetworkOnline?.invoke() == false && awaitNetworkReady != null) {
                    currentState = TransferEngineState.RECONNECTING
                    callback?.onStateChanged(currentState)
                    callback?.onError(
                        ErrorCode.ERR_RELAY_UNAVAILABLE,
                        "Đang mất kết nối mạng — Sẽ tự động nối lại khi có Wi-Fi/4G."
                    )
                    continue
                }
                attempt++
                if (attempt > maxRetries) {
                    val finalCode = if (e.message?.contains(ErrorCode.ERR_RELAY_CHANNEL_BUSY) == true) {
                        ErrorCode.ERR_RELAY_CHANNEL_BUSY
                    } else {
                        ErrorCode.ERR_RELAY_UNAVAILABLE
                    }
                    val finalMessage = if (finalCode == ErrorCode.ERR_RELAY_CHANNEL_BUSY) {
                        e.message ?: DomainError.RelayChannelBusy.technicalMessage
                    } else {
                        "ERR_RELAY_UNAVAILABLE: Không thể nhận từ Relay sau $maxRetries lần thử lại"
                    }
                    currentState = TransferEngineState.FAILED
                    callback?.onStateChanged(currentState)
                    callback?.onError(finalCode, finalMessage)
                    throw e
                }
                val delayMs = backoffDelays.getOrElse(attempt - 1) { 4000L }
                currentState = TransferEngineState.RECONNECTING
                callback?.onStateChanged(currentState)
                callback?.onError(ErrorCode.ERR_RELAY_UNAVAILABLE, "Chưa thấy máy gửi. Thử lại sau ${delayMs / 1000} giây (Lần $attempt/$maxRetries)...")
                delay(delayMs)
            }
        }
        return null
    }

    suspend fun receiveFileViaRelay(
        relayWsUrl: String,
        session: TransferSession,
        targetFile: File,
        expectedSha256: String,
        relayAuthTicket: String = session.sessionToken,
        relayClientId: String = "",
        expectedSenderCertSha256: ByteArray? = null,
        localProfile: DeviceProfile? = null,
        expectedTotalBytes: Long = -1L,
        callback: TransferProgressCallback? = null,
        onManifestRiskCheck: (suspend (List<String>) -> Boolean)? = null,
        tempDirectory: File? = null,
        initialConnectState: TransferEngineState = TransferEngineState.CONNECTING,
        handshakeTimeoutMs: Long = AppConstants.Timeout.RELAY_HANDSHAKE_TIMEOUT_MS
    ): File? = withContext(Dispatchers.IO) {
        isSenderRole.set(false)
        isCancelled.set(false)
        pausedBySender.set(false)
        pausedByLocalReceiver.set(false)
        isPaused.set(false)
        activeCallback = callback
        currentState = initialConnectState
        callback?.onStateChanged(currentState)

        if (expectedSenderCertSha256 == null || expectedSenderCertSha256.size != AppConstants.Crypto.CERT_FINGERPRINT_BYTES) {
            callback?.onError(ErrorCode.ERR_INVALID_CREDENTIAL, "Thiếu dấu vân tay chứng chỉ TLS của người gửi (QR v2 bắt buộc)")
            throw DomainError.InvalidCredential
        }

        if (!keyManager.hasKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)) {
            keyManager.generateDeviceKeyPair()
        }
        val clientSslContext = TlsContextFactory.createPinnedMtlsClientSslContext(
            keyManager = keyManager.getTlsKeyManager(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS),
            expectedServerCertSha256 = expectedSenderCertSha256
        )

        val connection = RelayWebSocketConnection(okHttpClient)
        activeConnection = connection

        val effectiveTempDir = (tempDirectory ?: targetFile.parentFile)?.apply { mkdirs() }
        val directFallbackPart = File(effectiveTempDir, "${targetFile.name}.part")
        lateinit var partFile: File

        var raf: RandomAccessFile? = null
        var fileChannel: FileChannel? = null
        var tlsChannel: TlsSecureChannel? = null
        val streamIdInt = 1

        try {
            connection.connect(relayWsUrl)

            // 1. Gửi bản tin ATTACH_STREAM với vai trò RECEIVER (dùng relayTicketReceiver + clientId phiên)
            val attachReq = AttachStreamRequest(
                streamId = session.sessionId,
                role = "RECEIVER",
                authTicket = relayAuthTicket,
                clientId = relayClientId.takeIf { it.isNotBlank() }
            )
            connection.sendText(attachReq.toJson())

            val attachResp = AttachStreamResponse.fromJson(
                connection.receiveText(AppConstants.Timeout.RELAY_ATTACH_RESPONSE_TIMEOUT_MS)
            )
            if (attachResp.isBusy) {
                val busyMsg = attachResp.message ?: "Kênh chuyển tiếp Relay đang bận phục vụ thiết bị khác. Vui lòng chờ lượt hoặc kết nối cùng Wi-Fi."
                throw IOException("${ErrorCode.ERR_RELAY_CHANNEL_BUSY}: $busyMsg")
            }
            if (!attachResp.isSuccess) {
                throw IOException("Relay từ chối gắn kết nối: ${attachResp.message}")
            }

            // 2. Nâng cấp luồng binary WebSocket lên TLS mTLS + Certificate Pinning (`fp` từ QR v2)
            if (initialConnectState != TransferEngineState.RECONNECTING) {
                currentState = TransferEngineState.HANDSHAKING
                callback?.onStateChanged(currentState)
            }

            val channel = TlsSecureChannel.openAsClient(
                transport = connection.asByteFrameTransport(handshakeTimeoutMs),
                clientSslContext = clientSslContext
            )
            tlsChannel = channel
            activeChannel = channel

            // 3. Gửi 0x01 CONNECT_REQUEST bên trong kênh TLS đã xác thực `fp`
            val myManufacturer = localProfile?.manufacturer?.takeIf { it.isNotBlank() }
                ?: runCatching { android.os.Build.MANUFACTURER?.takeIf { it.isNotBlank() } }.getOrNull()
                ?: "Android"
            val myModel = localProfile?.model?.takeIf { it.isNotBlank() }
                ?: runCatching { android.os.Build.MODEL?.takeIf { it.isNotBlank() } }.getOrNull()
                ?: "Android Device"

            val connectPayload = ConnectRequestPayload(
                sessionToken = session.sessionToken,
                deviceModel = myModel,
                deviceManufacturer = myManufacturer,
                deviceFingerprint = localProfile?.fingerprint.orEmpty(),
                clientNonce = System.currentTimeMillis().toString()
            )
            channel.sendFrame(serializer.buildConnectRequestFrame(streamIdInt, connectPayload))

            // 4. Nhận 0x09 CONNECT_PENDING (nếu Manual Approval) hoặc 0x02 CONNECT_ACCEPTED (SESSION_MANIFEST)
            var nextFrame = channel.receiveFrame()
            if (nextFrame.msgType == ChunkFrame.TYPE_CONNECT_PENDING) {
                currentState = TransferEngineState.WAITING_APPROVAL
                callback?.onStateChanged(currentState)
                connection.setTransportReadTimeout(
                    AppConstants.Timeout.APPROVAL_WAIT_TIMEOUT_MS.toLong() + AppConstants.Timeout.RELAY_HANDSHAKE_TIMEOUT_MS
                )
                nextFrame = channel.receiveFrame()
            }
            if (nextFrame.msgType == ChunkFrame.TYPE_ERROR_ALERT) {
                val errPayload = ErrorAlertPayload.fromBytes(nextFrame.payload)
                callback?.onError(errPayload.errorCode, errPayload.errorMessage)
                throw DomainError.fromCode(errPayload.errorCode, errPayload.errorMessage)
            }
            if (nextFrame.msgType == ChunkFrame.TYPE_CONTROL_SIGNAL) {
                val sig = ControlSignalPayload.fromBytes(nextFrame.payload)
                if (sig.command == ControlSignalPayload.CMD_REVOKE) {
                    callback?.onError(ErrorCode.ERR_SESSION_REVOKED, DomainError.SessionRevoked.technicalMessage)
                    throw DomainError.SessionRevoked
                }
            }
            if (nextFrame.msgType != ChunkFrame.TYPE_CONNECT_ACCEPTED) {
                throw IOException("Khung tin mong đợi CONNECT_ACCEPTED (0x02), nhận được: ${nextFrame.msgType}")
            }

            val accepted = ConnectAcceptedPayload.fromBytes(nextFrame.payload)
            if (!accepted.isApproved) {
                val code = accepted.reasonCode ?: ErrorCode.ERR_DEVICE_REJECTED
                throw DomainError.fromCode(code, accepted.rejectionReason ?: "Bên gửi đã từ chối kết nối")
            }
            if (accepted.manifest.isNotEmpty()) {
                runCatching { sessionDao?.updateSessionManifest(session.sessionId, accepted.toManifestJson()) }
            }

            val isBatchPayload = accepted.transferType.equals(ConnectAcceptedPayload.TRANSFER_TYPE_BATCH_FILES, ignoreCase = true)
            val primaryManifest = accepted.manifest.firstOrNull()
            val totalFileSize = if (isBatchPayload) {
                accepted.manifest.sumOf { it.fileSize }
            } else {
                primaryManifest?.fileSize?.takeIf { it > 0 } ?: session.totalBytes
            }

            // 5A. TOCTOU Check: Đối chiếu dung lượng thực tế trong Manifest với QR preview
            if (expectedTotalBytes >= 0L && totalFileSize != expectedTotalBytes) {
                SafeLogger.w("RelayClientEngine", "TOCTOU cảnh báo trên Relay: Manifest size=$totalFileSize != QR size=$expectedTotalBytes")
                runCatching {
                    channel.sendFrame(
                        serializer.buildErrorAlertFrame(
                            streamIdInt,
                            ErrorAlertPayload(ErrorCode.ERR_MANIFEST_MISMATCH, DomainError.ManifestMismatch.technicalMessage)
                        )
                    )
                }
                callback?.onError(ErrorCode.ERR_MANIFEST_MISMATCH, DomainError.ManifestMismatch.technicalMessage)
                throw DomainError.ManifestMismatch
            }

            // 5B. StatFs Check trên dung lượng thực tế của Manifest (1x)
            val destDir = targetFile.parentFile ?: effectiveTempDir ?: File(".")
            if (!storageAuditor.hasSufficientSpace(totalFileSize, destDir)) {
                runCatching {
                    channel.sendFrame(
                        serializer.buildErrorAlertFrame(
                            streamIdInt,
                            ErrorAlertPayload(ErrorCode.ERR_INSUFFICIENT_STORAGE, DomainError.InsufficientStorage.technicalMessage)
                        )
                    )
                }
                callback?.onError(ErrorCode.ERR_INSUFFICIENT_STORAGE, DomainError.InsufficientStorage.technicalMessage)
                throw DomainError.InsufficientStorage
            }

            // 5C. ADR-11 [11A]: Chạy FileRiskInspector trên tên tệp trong SESSION_MANIFEST trước 0x03 REQUEST_STREAM
            val riskyNames = accepted.manifest
                .map { FilenameSanitizer.sanitize(it.relativePath) }
                .filter { FileRiskInspector.inspectFileName(it).isRisky }
            if (riskyNames.isNotEmpty() && onManifestRiskCheck != null) {
                val proceed = onManifestRiskCheck.invoke(riskyNames)
                if (!proceed) {
                    runCatching {
                        channel.sendFrame(
                            serializer.buildControlSignalFrame(streamIdInt, ControlSignalPayload(ControlSignalPayload.CMD_CANCEL))
                        )
                    }
                    throw CancellationException("Người dùng đã hủy tải tệp rủi ro cao qua Relay")
                }
            }

            // Kiểm tra mốc Resume từ tệp tạm `.part` hiện có và checkpoint DB
            val dbOffset = sessionDao?.getSessionById(session.sessionId)?.confirmedOffset ?: 0L

            if (isBatchPayload) {
                val completedBatchDir = if (
                    targetFile.name.startsWith(AppConstants.StorageDirectory.BATCH_DIR_PREFIX) &&
                    !targetFile.name.endsWith(AppConstants.StorageDirectory.ZIP_EXTENSION, ignoreCase = true)
                ) {
                    targetFile
                } else {
                    File(destDir, "${AppConstants.StorageDirectory.BATCH_DIR_PREFIX}${session.sessionId.take(8)}")
                }
                val batchTempDir = (effectiveTempDir ?: completedBatchDir.parentFile ?: File(".")).apply { mkdirs() }
                val resumePlan = try {
                    SequentialBatchStreamer.resolveBatchResumePlan(
                        manifest = accepted.manifest,
                        completedBatchDir = completedBatchDir,
                        tempDir = batchTempDir,
                        sessionId = session.sessionId,
                        confirmedDbOffset = dbOffset
                    )
                } catch (sec: SecurityException) {
                    runCatching {
                        channel.sendFrame(
                            serializer.buildErrorAlertFrame(
                                streamIdInt,
                                ErrorAlertPayload(ErrorCode.ERR_MANIFEST_MISMATCH, sec.message ?: DomainError.ManifestMismatch.technicalMessage)
                            )
                        )
                    }
                    callback?.onError(ErrorCode.ERR_MANIFEST_MISMATCH, sec.message ?: DomainError.ManifestMismatch.technicalMessage)
                    throw sec
                }

                SafeLogger.i(
                    "RelayClientEngine",
                    "Batch resume sid=${session.sessionId.take(8)} dbOffset=$dbOffset startOffset=${resumePlan.startOffset} fileIdx=${resumePlan.startFileIndex}/${accepted.manifest.size} total=$totalFileSize"
                )
                channel.sendFrame(
                    serializer.buildRequestStreamFrame(
                        streamIdInt,
                        RequestStreamPayload(sessionId = session.sessionId, startOffset = resumePlan.startOffset)
                    )
                )

                currentState = TransferEngineState.TRANSFERRING
                callback?.onStateChanged(currentState)
                connection.setTransportReadTimeout(AppConstants.Timeout.ACTIVE_TRANSFER_STALL_TIMEOUT_MS)

                val checkpointTracker = CheckpointTracker(
                    sessionId = session.sessionId,
                    sessionDao = sessionDao,
                    flushThreshold = checkpointThresholdBytes
                ).apply { initOffset(resumePlan.startOffset) }

                val resultDir = try {
                    SequentialBatchStreamer.receiveBatchStream(
                        manifest = accepted.manifest,
                        completedBatchDir = completedBatchDir,
                        tempDir = batchTempDir,
                        sessionId = session.sessionId,
                        streamId = streamIdInt,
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
                            callback?.onError(ErrorCode.ERR_SESSION_REVOKED, DomainError.SessionRevoked.technicalMessage)
                            throw DomainError.SessionRevoked
                        },
                        onCancelSignal = {
                            isCancelled.set(true)
                        },
                        onProgress = { transferred, total, speed ->
                            callback?.onProgress(transferred, total, speed)
                        },
                        onError = { code, msg ->
                            callback?.onError(code, msg)
                        },
                        onItemProgress = { itemIdx, totalItems, itemName ->
                            callback?.onItemProgress(itemIdx, totalItems, itemName)
                        },
                        onVerifying = {
                            currentState = TransferEngineState.VERIFYING
                            callback?.onStateChanged(currentState)
                        }
                    )
                } catch (ce: CancellationException) {
                    if (isCancelled.get()) {
                        currentState = TransferEngineState.CANCELLED
                        callback?.onStateChanged(currentState)
                    }
                    throw ce
                }
                delay(AppConstants.Timeout.VERIFY_FLUSH_DELAY_MS)
                sessionDao?.updateSessionFile(session.sessionId, resultDir.absolutePath)
                currentState = TransferEngineState.COMPLETED
                callback?.onStateChanged(currentState)
                callback?.onCompleted(resultDir.name, "")
                return@withContext resultDir
            }

            partFile = SharedTransferTempFiles.resolveSingleTempFile(
                sessionId = session.sessionId,
                tempDirectory = tempDirectory,
                directFallbackFile = directFallbackPart,
                totalFileSize = totalFileSize
            ).also { activePartFile = it }
            SharedTransferTempFiles.wipeOtherLegacySingleTempFiles(tempDirectory, session.sessionId, keepFile = partFile)
            val startOffset = SharedTransferTempFiles.resolveResumeOffset(
                tempFile = partFile,
                dbOffset = dbOffset,
                totalFileSize = totalFileSize
            )

            // 6. Gửi 0x03 REQUEST_STREAM mang startOffset bên trong TLS
            channel.sendFrame(
                serializer.buildRequestStreamFrame(
                    streamIdInt,
                    RequestStreamPayload(sessionId = session.sessionId, startOffset = startOffset)
                )
            )

            // 7. Chuẩn bị tệp `.part` và nhận DATA_CHUNK bên trong TLS Record Layer
            val openRaf = RandomAccessFile(partFile, "rw").also { raf = it }
            if (partFile.exists() && partFile.length() > startOffset) {
                openRaf.setLength(startOffset)
            }
            openRaf.seek(startOffset)
            val openChannel = openRaf.channel.also { fileChannel = it }

            val checkpointTracker = CheckpointTracker(
                sessionId = session.sessionId,
                sessionDao = sessionDao,
                flushThreshold = checkpointThresholdBytes
            ).apply { initOffset(startOffset) }

            currentState = TransferEngineState.TRANSFERRING
            callback?.onStateChanged(currentState)
            connection.setTransportReadTimeout(AppConstants.Timeout.ACTIVE_TRANSFER_STALL_TIMEOUT_MS)
            var totalBytesReceived = startOffset
            var expectedChunkSeq = (startOffset / bufferPool.bufferSize).toInt()
            var lastSpeedTimestamp = System.currentTimeMillis()
            var bytesSinceLastSpeed = 0L
            var connectionFailed = false
            var connectionError: Exception? = null

            while (totalBytesReceived < totalFileSize && !isCancelled.get()) {
                val frame = try {
                    channel.receiveFrame()
                } catch (e: Exception) {
                    if (e is java.net.SocketTimeoutException && isPaused.get()) {
                        continue
                    }
                    if (isNonRetryableSecurityRejection(e)) {
                        checkpointTracker.flushFinal(openChannel)
                        SafeFileDeleter.closeAndWipe(partFile, openChannel, openRaf)
                        fileChannel = null
                        raf = null
                        throw e
                    }
                    connectionFailed = true
                    connectionError = e
                    break
                }

                when (frame.msgType) {
                    ChunkFrame.TYPE_ERROR_ALERT -> {
                        val errPayload = ErrorAlertPayload.fromBytes(frame.payload)
                        callback?.onError(errPayload.errorCode, errPayload.errorMessage)
                        throw DomainError.fromCode(errPayload.errorCode, errPayload.errorMessage)
                    }
                    ChunkFrame.TYPE_CONTROL_SIGNAL -> {
                        val sig = ControlSignalPayload.fromBytes(frame.payload)
                        when (sig.command) {
                            ControlSignalPayload.CMD_REVOKE -> {
                                isCancelled.set(true)
                                SafeFileDeleter.closeAndWipe(partFile, openChannel, openRaf)
                                fileChannel = null
                                raf = null
                                callback?.onError(ErrorCode.ERR_SESSION_REVOKED, DomainError.SessionRevoked.technicalMessage)
                                throw DomainError.SessionRevoked
                            }
                            ControlSignalPayload.CMD_CANCEL -> {
                                isCancelled.set(true)
                                break
                            }
                            ControlSignalPayload.CMD_PAUSE -> applyRemotePause(sig.reasonCode)
                            ControlSignalPayload.CMD_RESUME -> applyRemoteResume(sig.reasonCode)
                        }
                        continue
                    }
                    ChunkFrame.TYPE_DATA_CHUNK -> {
                        val dataChunk = DataChunkPayload.fromBytes(frame.payload)
                        if (dataChunk.chunkSeq != expectedChunkSeq) {
                            SafeLogger.e("RelayClientEngine", "CẢNH BÁO AN NINH: Sai thứ tự chunk Relay (nhận #${dataChunk.chunkSeq}, kỳ vọng #$expectedChunkSeq)")
                            checkpointTracker.flushFinal(openChannel)
                            SafeFileDeleter.closeAndWipe(partFile, openChannel, openRaf)
                            fileChannel = null
                            raf = null
                            currentState = TransferEngineState.FAILED
                            callback?.onStateChanged(currentState)
                            callback?.onError(ErrorCode.ERR_CRYPTO_TAMPERED, "Phát hiện chèn hoặc hoán đổi gói tin trên kênh Relay")
                            throw DomainError.CryptoTampered
                        }
                        expectedChunkSeq++

                        val plaintextChunk = dataChunk.chunkData
                        openChannel.write(ByteBuffer.wrap(plaintextChunk))
                        totalBytesReceived += plaintextChunk.size
                        bytesSinceLastSpeed += plaintextChunk.size

                        val ackOffset = checkpointTracker.recordBytesWritten(openChannel, plaintextChunk.size)
                        if (ackOffset != null) {
                            channel.sendFrame(
                                serializer.buildChunkAckFrame(streamIdInt, ChunkAckPayload(confirmedOffset = ackOffset))
                            )
                        }

                        val now = System.currentTimeMillis()
                        val delta = now - lastSpeedTimestamp
                        if (delta >= AppConstants.Timeout.PROGRESS_THROTTLE_INTERVAL_MS || totalBytesReceived >= totalFileSize) {
                            val speed = (bytesSinceLastSpeed * 1000L) / maxOf(delta, 1L)
                            callback?.onProgress(totalBytesReceived, totalFileSize, speed)
                            lastSpeedTimestamp = now
                            bytesSinceLastSpeed = 0L
                        }
                    }
                    else -> continue
                }
            }

            if (isCancelled.get()) {
                SafeFileDeleter.closeAndWipe(partFile, openChannel, openRaf)
                fileChannel = null
                raf = null
                currentState = TransferEngineState.CANCELLED
                callback?.onStateChanged(currentState)
                return@withContext null
            }

            if (abortedWithoutWipe.get()) {
                checkpointTracker.flushFinal(openChannel)
                return@withContext null
            }

            if (connectionFailed || totalBytesReceived < totalFileSize) {
                checkpointTracker.flushFinal(openChannel)
                currentState = TransferEngineState.FAILED
                callback?.onStateChanged(currentState)
                callback?.onError(
                    ErrorCode.ERR_RELAY_UNAVAILABLE,
                    "Mất kết nối tới Relay Server khi đang truyền dữ liệu ($totalBytesReceived / $totalFileSize bytes)"
                )
                throw (connectionError ?: IOException("Mất kết nối với máy chủ chuyển tiếp Relay"))
            }

            // 8. Kiểm tra toàn vẹn SHA-256 & Đổi tên từ SESSION_MANIFEST (ADR-11 [11A])
            checkpointTracker.flushFinal(openChannel)
            openChannel.close()
            fileChannel = null
            openRaf.close()
            raf = null

            currentState = TransferEngineState.VERIFYING
            callback?.onStateChanged(currentState)
            val actualSha256 = Sha256StreamCalculator.calculateFileSha256(partFile)

            val manifestExpectedSha = primaryManifest?.sha256 ?: ""
            val targetExpectedSha = if (expectedSha256.isNotBlank()) expectedSha256 else manifestExpectedSha
            val isMatch = targetExpectedSha.isNotBlank() && actualSha256.equals(targetExpectedSha, ignoreCase = true)

            channel.sendFrame(
                serializer.buildVerifyResultFrame(
                    streamIdInt,
                    VerifyResultPayload(
                        sessionId = session.sessionId,
                        status = if (isMatch) VerifyResultPayload.STATUS_SUCCESS else VerifyResultPayload.STATUS_CHECKSUM_FAILED,
                        actualSha256 = actualSha256
                    )
                )
            )
            delay(AppConstants.Timeout.VERIFY_FLUSH_DELAY_MS)

            if (isMatch) {
                val manifestFileName = primaryManifest?.relativePath ?: ""
                val finalTargetFile = if (targetFile.name.startsWith(AppConstants.StorageDirectory.FILE_PREFIX) &&
                    manifestFileName.isNotBlank() && manifestFileName != targetFile.name
                ) {
                    File(targetFile.parentFile, FilenameSanitizer.sanitize(manifestFileName))
                } else {
                    targetFile
                }
                if (finalTargetFile.exists()) finalTargetFile.delete()
                val renamed = partFile.renameTo(finalTargetFile)
                if (!renamed) {
                    partFile.inputStream().use { input ->
                        finalTargetFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    SafeFileDeleter.wipeAndSanitizeFile(partFile)
                }
                sessionDao?.updateSessionFile(session.sessionId, finalTargetFile.absolutePath)
                currentState = TransferEngineState.COMPLETED
                callback?.onStateChanged(currentState)
                callback?.onCompleted(finalTargetFile.name, actualSha256)
                finalTargetFile
            } else {
                SafeFileDeleter.wipeAndSanitizeFile(partFile)
                currentState = TransferEngineState.FAILED
                callback?.onStateChanged(currentState)
                callback?.onError(ErrorCode.ERR_CHECKSUM_MISMATCH, "Sai lệch mã băm SHA-256 (Kỳ vọng: $targetExpectedSha, Thực tế: $actualSha256)")
                null
            }
        } finally {
            activeCallback = null
            activePartFile = null
            runCatching { fileChannel?.close() }
            runCatching { raf?.close() }
            activeChannel = null
            runCatching { tlsChannel?.close() }
            connection.close()
            activeConnection = null
        }
    }

    private fun parseManifestItems(session: TransferSession, expectedSha256: String): List<ManifestItemPayload> {
        if (session.manifestJson.isNotBlank() && session.manifestJson.trim().startsWith("[")) {
            val parsed = runCatching {
                val arr = JSONArray(session.manifestJson)
                val list = mutableListOf<ManifestItemPayload>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    list.add(
                        ManifestItemPayload(
                            relativePath = obj.optString("relativePath", "file_${session.sessionId.take(8)}"),
                            fileSize = obj.optLong("fileSize", session.totalBytes),
                            mimeType = obj.optString("mimeType", "application/octet-stream"),
                            sha256 = obj.optString("sha256", expectedSha256).ifBlank { expectedSha256 }
                        )
                    )
                }
                list
            }.getOrNull()
            if (!parsed.isNullOrEmpty()) {
                // Nếu là single file thì trả về item với kích thước và SHA chính xác của luồng truyền
                return if (parsed.size == 1) {
                    listOf(parsed[0].copy(fileSize = session.totalBytes.takeIf { it > 0 } ?: parsed[0].fileSize, sha256 = expectedSha256.ifBlank { parsed[0].sha256 }))
                } else {
                    parsed
                }
            }
        }
        val fallbackName = session.manifestJson.takeIf { it.isNotBlank() && it != "[]" }
            ?: session.tempFilePath.takeIf { it.isNotBlank() }?.let { File(it).name }?.takeIf { it.isNotBlank() }
            ?: "${AppConstants.StorageDirectory.FILE_PREFIX}${session.sessionId.take(8)}"
        return listOf(
            ManifestItemPayload(
                relativePath = fallbackName,
                fileSize = session.totalBytes,
                mimeType = "application/octet-stream",
                sha256 = expectedSha256
            )
        )
    }
}
