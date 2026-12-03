package com.filetransfer.app.core.transfer.lan

import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.core.transfer.TransferProgressCallback

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.ErrorCode

import com.filetransfer.app.core.network.tls.TlsSocketFactory
import com.filetransfer.app.core.protocol.BinaryFrameParser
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
import com.filetransfer.app.core.platform.storage.IStorageAuditor
import com.filetransfer.app.core.platform.storage.StatFsStorageAuditor
import com.filetransfer.app.core.security.crypto.E2EEncryptionManager
import com.filetransfer.app.core.security.crypto.E2EKeyExchangePayload
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.security.keystore.IKeyManager
import com.filetransfer.app.core.security.sanitizer.FilenameSanitizer
import com.filetransfer.app.core.security.sanitizer.SafeLogger
import com.filetransfer.app.core.storage.saf.SafeFileDeleter
import javax.crypto.AEADBadTagException
import com.filetransfer.app.core.transfer.buffer.BufferPoolManager
import com.filetransfer.app.core.transfer.checkpoint.CheckpointTracker
import com.filetransfer.app.core.transfer.zip.SafeStreamExtractor
import com.filetransfer.app.core.transfer.zip.ZipStreamPacker
import com.filetransfer.app.data.local.db.dao.TransferSessionDao
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.DeviceProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.PublicKey
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Động cơ Truyền tải Tệp tin mạng LAN tốc độ cao và bảo mật (LanTransferEngine).
 * Thực thi giao thức khung tin nhị phân 11 bytes, quản lý bộ đệm 64KB (tối đa 4MB),
 * điểm kiểm tra Checkpoint 2MB (fsync SSD), và xác minh toàn vẹn SHA-256 theo chuẩn SDD Chương 6.2 & 8.1.
 */
class LanTransferEngine(
    private val bufferPool: BufferPoolManager = BufferPoolManager(),
    private val socketFactory: TlsSocketFactory = TlsSocketFactory(),
    private val serializer: FrameSerializer = FrameSerializer(),
    private val parser: BinaryFrameParser = BinaryFrameParser(),
    private val keyManager: IKeyManager? = null,
    private val sessionDao: TransferSessionDao? = null,
    private val storageAuditor: IStorageAuditor = StatFsStorageAuditor()
) {
    companion object {
        const val DEFAULT_SERVER_TIMEOUT_MS = AppConstants.Timeout.SERVER_SOCKET_ACCEPT_TIMEOUT_MS
        val DEFAULT_LAN_PORT = com.filetransfer.app.core.platform.network.NetworkConfig.DEFAULT_LAN_PORT
    }

    private var activeServerSocket: ServerSocket? = null
    private var activeSocket: Socket? = null
    private val activeSockets = java.util.concurrent.ConcurrentHashMap<String, Socket>()
    private val receiverRegistry = ReceiverRegistry(maxCapacity = AppConstants.FlowControl.MAX_SESSION_RECEIVERS)
    private var activeSessionRegistry: ReceiverRegistry? = null
    private val isPaused = AtomicBoolean(false)
    private val isCancelled = AtomicBoolean(false)

    @Volatile
    private var currentState: TransferEngineState = TransferEngineState.IDLE

    fun getState(): TransferEngineState = currentState

    fun pause() {
        isPaused.set(true)
        currentState = TransferEngineState.PAUSED
    }

    fun resume() {
        isPaused.set(false)
        currentState = TransferEngineState.TRANSFERRING
    }

    fun cancel() {
        isCancelled.set(true)
        currentState = TransferEngineState.CANCELLED
        try {
            activeSocket?.close()
        } catch (_: Exception) {}
        activeSockets.values.forEach { try { it.close() } catch (_: Exception) {} }
        activeSockets.clear()
        getReceiverRegistry().clearAll()
        try {
            activeServerSocket?.close()
        } catch (_: Exception) {}
    }

    /**
     * Người gửi chủ động thu hồi slot của một thiết bị nhận theo fingerprint.
     * Giải phóng 1 slot trong ReceiverRegistry theo đặc tả kiến trúc v2.2.
     */
    fun revokeReceiver(fingerprint: String): Boolean {
        val slot = getReceiverRegistry().revoke(fingerprint) ?: return false
        activeSockets.remove(fingerprint)?.let { try { it.close() } catch (_: Exception) {} }
        return true
    }

    fun getReceiverRegistry(): ReceiverRegistry = activeSessionRegistry ?: receiverRegistry

    private fun parseHexOrBytes(hexOrStr: String): ByteArray {
        return try {
            val clean = hexOrStr.trim()
            if (clean.length % 2 == 0 && clean.matches(Regex("^[0-9a-fA-F]+$"))) {
                ByteArray(clean.length / 2) { i ->
                    clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
            } else {
                clean.toByteArray(Charsets.UTF_8)
            }
        } catch (_: Exception) {
            hexOrStr.toByteArray(Charsets.UTF_8)
        }
    }

    // =====================================================================================
    // CHẾ ĐỘ MÁY CHỦ GỬI DỮ LIỆU (SENDER SERVER MODE - SDD MỤC 8.1)
    // Người gửi chọn tệp, mở ServerSocket cổng 8889, phát QR. Máy nhận quét QR và kết nối tới.
    // =====================================================================================

    suspend fun startSenderServer(
        port: Int = DEFAULT_LAN_PORT,
        sessionToken: String,
        file: File,
        sessionId: String,
        expectedSha256: String? = null,
        approvalMode: ApprovalMode = ApprovalMode.AUTO_ACCEPT,
        onDeviceApproval: (suspend (DeviceProfile) -> Boolean)? = null,
        onPeerConnected: ((DeviceProfile) -> Unit)? = null,
        useTls: Boolean = false,
        requireE2ee: Boolean = true,
        serverTimeoutMs: Int = DEFAULT_SERVER_TIMEOUT_MS,
        maxReceivers: Int = AppConstants.FlowControl.MAX_SESSION_RECEIVERS,
        callback: TransferProgressCallback? = null,
        onClientProgress: ((DeviceProfile, Long, Long, Long) -> Unit)? = null,
        onClientCompleted: ((DeviceProfile) -> Unit)? = null,
        onClientFailed: ((DeviceProfile, Throwable) -> Unit)? = null,
        sharedRegistry: ReceiverRegistry? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        require(file.exists() && (file.isFile || file.isDirectory)) { "Tệp hoặc thư mục nguồn không tồn tại: ${file.absolutePath}" }

        activeSessionRegistry = sharedRegistry
        val registry = getReceiverRegistry()
        registry.reset(newCapacity = maxReceivers)
        isCancelled.set(false)
        isPaused.set(false)
        currentState = TransferEngineState.CONNECTING
        callback?.onStateChanged(currentState)

        val serverSocket = try {
            socketFactory.createServerSocket(port = port, useTls = useTls).also {
                activeServerSocket = it
            }
        } catch (e: Exception) {
            currentState = TransferEngineState.FAILED
            callback?.onStateChanged(currentState)
            callback?.onError(ErrorCode.ERR_SERVER_BIND_ERROR, "Không thể mở ServerSocket tại cổng $port: ${e.message}")
            return@withContext Result.failure(e)
        }

        try {
            if (serverTimeoutMs > 0) {
                serverSocket.soTimeout = serverTimeoutMs
            }

            // Chế độ 1-N Đa người nhận (Kiến trúc v2.2 - Cấp phát Semaphore theo số lượng máy nhận maxReceivers)
            val clientSemaphore = Semaphore(permits = maxReceivers.coerceAtLeast(1))
            val lastSuccessSha = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val lastError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)

            coroutineScope {
                // Giám sát thời gian chờ không hoạt động (Inactivity Timeout 15 phút)
                val inactivityJob = launch(Dispatchers.IO) {
                    while (isActive && !isCancelled.get()) {
                        delay(5000L)
                        if (registry.isSessionInactive(AppConstants.Timeout.SESSION_INACTIVITY_TIMEOUT_MS)) {
                            cancel()
                            break
                        }
                    }
                }

                try {
                    while (isActive && !isCancelled.get() && registry.getCompletedCount() < maxReceivers) {
                        val clientSocket = try {
                            serverSocket.accept().also { activeSocket = it }
                        } catch (e: Exception) {
                            if (isCancelled.get() || registry.getCompletedCount() > 0 || registry.getOccupiedCount() > 0) break
                            currentState = TransferEngineState.FAILED
                            callback?.onStateChanged(currentState)
                            lastError.set(e)
                            break
                        }

                        // Chấp nhận socket ngay lập tức để thực hiện Handshake và Admission Check,
                        // không bị phong tỏa bởi clientSemaphore ở bước accept().
                        launch(Dispatchers.IO) {
                            val res = handleSenderClient(
                                socket = clientSocket,
                                sessionToken = sessionToken,
                                file = file,
                                sessionId = sessionId,
                                expectedSha256 = expectedSha256,
                                approvalMode = approvalMode,
                                requireE2ee = requireE2ee,
                                onDeviceApproval = onDeviceApproval,
                                onPeerConnected = onPeerConnected,
                                callback = callback,
                                onClientProgress = onClientProgress,
                                onClientCompleted = onClientCompleted,
                                onClientFailed = onClientFailed,
                                clientSemaphore = clientSemaphore
                            )
                            if (res.isSuccess) {
                                lastSuccessSha.set(res.getOrNull())
                                if (registry.getCompletedCount() >= maxReceivers) {
                                    try { serverSocket.close() } catch (_: Exception) {}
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
            try { activeSocket?.close() } catch (_: Exception) {}
            activeSockets.values.forEach { try { it.close() } catch (_: Exception) {} }
            activeSockets.clear()
            getReceiverRegistry().clearAll()
            try { serverSocket.close() } catch (_: Exception) {}
            activeSocket = null
            activeServerSocket = null
            activeSessionRegistry = null
        }
    }

    private suspend fun handleSenderClient(
        socket: Socket,
        sessionToken: String,
        file: File,
        sessionId: String,
        expectedSha256: String?,
        approvalMode: ApprovalMode,
        requireE2ee: Boolean = true,
        onDeviceApproval: (suspend (DeviceProfile) -> Boolean)?,
        onPeerConnected: ((DeviceProfile) -> Unit)?,
        callback: TransferProgressCallback?,
        onClientProgress: ((DeviceProfile, Long, Long, Long) -> Unit)? = null,
        onClientCompleted: ((DeviceProfile) -> Unit)? = null,
        onClientFailed: ((DeviceProfile, Throwable) -> Unit)? = null,
        clientSemaphore: Semaphore? = null
    ): Result<String> = coroutineScope {
        var peerProfile: DeviceProfile? = null
        var connectionGen: Long = 1L
        val clientCancelled = AtomicBoolean(false)
        val clientPaused = AtomicBoolean(false)
        val clientE2e = E2EEncryptionManager()
        try {
            val inputStream = BufferedInputStream(socket.getInputStream(), AppConstants.Buffer.STREAM_INPUT_BUFFER_BYTES)
            val outputStream = BufferedOutputStream(socket.getOutputStream(), AppConstants.Buffer.STREAM_INPUT_BUFFER_BYTES)
            val streamId = 1

            // 1. Nhận gói 0x01 CONNECT_REQUEST từ Receiver
            currentState = TransferEngineState.HANDSHAKING
            callback?.onStateChanged(currentState)

            val connectFrame = parser.parseNextFrame(inputStream)
                ?: throw IOException("Kết nối bị đóng trước khi nhận CONNECT_REQUEST")

            if (connectFrame.msgType != ChunkFrame.TYPE_CONNECT_REQUEST) {
                throw IOException("Khung tin mong đợi CONNECT_REQUEST (0x01), nhận được: ${connectFrame.msgType}")
            }

            val connectReq = ConnectRequestPayload.fromBytes(connectFrame.payload)

            // Thẩm định sessionToken
            if (connectReq.sessionToken != sessionToken) {
                val rejectFrame = serializer.buildConnectAcceptedFrame(
                    streamId,
                    ConnectAcceptedPayload(
                        status = ConnectAcceptedPayload.STATUS_REJECTED,
                        rejectionReason = "${ErrorCode.ERR_INVALID_CREDENTIAL}: ${DomainError.InvalidCredential.technicalMessage}",
                        reasonCode = ErrorCode.ERR_INVALID_CREDENTIAL
                    )
                )
                serializer.serializeTo(rejectFrame, outputStream)
                val err = "Session token không khớp: nhận được ${connectReq.sessionToken}"
                callback?.onError(ErrorCode.ERR_INVALID_CREDENTIAL, err)
                throw SecurityException(err)
            }

            // Kiểm tra thông số trao đổi khóa Ephemeral ECDH từ Receiver
            val peerE2ePayload: E2EKeyExchangePayload? = if (connectReq.e2ePublicKeyHex.isNotBlank() && connectReq.e2eNonceHex.isNotBlank()) {
                try {
                    E2EKeyExchangePayload(
                        streamId = sessionId,
                        ephemeralPublicKeyBytes = E2EKeyExchangePayload.hexToBytes(connectReq.e2ePublicKeyHex),
                        clientNonce = E2EKeyExchangePayload.hexToBytes(connectReq.e2eNonceHex),
                        timestamp = System.currentTimeMillis()
                    )
                } catch (e: Exception) {
                    val rejectFrame = serializer.buildConnectAcceptedFrame(
                        streamId,
                        ConnectAcceptedPayload(
                            status = ConnectAcceptedPayload.STATUS_REJECTED,
                            rejectionReason = "${ErrorCode.ERR_CRYPTO_MALFORMED}: Thông số khóa E2EE từ máy nhận không hợp lệ",
                            reasonCode = ErrorCode.ERR_CRYPTO_MALFORMED
                        )
                    )
                    serializer.serializeTo(rejectFrame, outputStream)
                    callback?.onError(ErrorCode.ERR_CRYPTO_MALFORMED, "Thông số khóa E2EE không hợp lệ")
                    throw SecurityException("${ErrorCode.ERR_CRYPTO_MALFORMED}: Thông số khóa E2EE không hợp lệ", e)
                }
            } else if (requireE2ee) {
                val rejectFrame = serializer.buildConnectAcceptedFrame(
                    streamId,
                    ConnectAcceptedPayload(
                        status = ConnectAcceptedPayload.STATUS_REJECTED,
                        rejectionReason = "${ErrorCode.ERR_CRYPTO_MALFORMED}: Kênh Direct LAN bắt buộc trao đổi khóa E2EE",
                        reasonCode = ErrorCode.ERR_CRYPTO_MALFORMED
                    )
                )
                serializer.serializeTo(rejectFrame, outputStream)
                callback?.onError(ErrorCode.ERR_CRYPTO_MALFORMED, "Thiếu thông số trao đổi khóa E2EE trên LAN")
                throw SecurityException("${ErrorCode.ERR_CRYPTO_MALFORMED}: Thiếu thông số trao đổi khóa E2EE")
            } else {
                null
            }

            val profile = DeviceProfile(
                manufacturer = connectReq.deviceManufacturer,
                model = connectReq.deviceModel,
                fingerprint = connectReq.deviceFingerprint
            )
            peerProfile = profile

            // 2. Thẩm định giới hạn 5 thiết bị (Admission Check) qua ReceiverRegistry
            val admission = getReceiverRegistry().requestAdmission(
                profile = profile,
                initialStatus = if (approvalMode == ApprovalMode.MANUAL_APPROVAL) ReceiverSlotStatus.PENDING else ReceiverSlotStatus.ACTIVE
            )

            val isReconnect = when (admission) {
                is AdmissionResult.SessionFull -> {
                    val rejectFrame = serializer.buildConnectAcceptedFrame(
                        streamId,
                        ConnectAcceptedPayload(
                            status = ConnectAcceptedPayload.STATUS_REJECTED,
                            rejectionReason = "ERR_SESSION_FULL: Phiên chia sẻ đã đạt giới hạn tối đa ${admission.maxCapacity} thiết bị",
                            reasonCode = ErrorCode.ERR_SESSION_FULL
                        )
                    )
                    serializer.serializeTo(rejectFrame, outputStream)
                    val err = "Từ chối thiết bị ${profile.model} (${profile.fingerprint}): phiên đã đầy (${admission.currentOccupied}/${admission.maxCapacity} slots)"
                    callback?.onError(ErrorCode.ERR_SESSION_FULL, err)
                    throw DomainError.SessionFull(maxCapacity = admission.maxCapacity)
                }
                is AdmissionResult.Rejected -> {
                    val rejectFrame = serializer.buildConnectAcceptedFrame(
                        streamId,
                        ConnectAcceptedPayload(
                            status = ConnectAcceptedPayload.STATUS_REJECTED,
                            rejectionReason = "${admission.errorCode}: ${admission.reason}",
                            reasonCode = admission.errorCode
                        )
                    )
                    serializer.serializeTo(rejectFrame, outputStream)
                    callback?.onError(admission.errorCode, admission.reason)
                    throw SecurityException(admission.reason)
                }
                is AdmissionResult.Admitted -> {
                    connectionGen = admission.slot.connectionGeneration
                    activeSockets[profile.fingerprint] = socket
                    admission.isReconnect
                }
            }

            // 3. Phê duyệt thiết bị (Auto / Manual Dialog theo SDD 7.4 & 8.1)
            // Chỉ yêu cầu manual approval nếu đây không phải là phiên Reconnect
            if (approvalMode == ApprovalMode.MANUAL_APPROVAL && !isReconnect) {
                try {
                    val pendingPayload = ConnectPendingPayload(
                        timeoutSeconds = AppConstants.Timeout.APPROVAL_WAIT_TIMEOUT_MS / 1000,
                        message = "Đang chờ người gửi phê duyệt kết nối..."
                    )
                    val pendingFrame = serializer.buildConnectPendingFrame(streamId, pendingPayload)
                    serializer.serializeTo(pendingFrame, outputStream)
                } catch (_: Exception) {}

                val isApproved = onDeviceApproval?.invoke(profile) ?: false
                if (!isApproved) {
                    getReceiverRegistry().revoke(profile.fingerprint)
                    val rejectFrame = serializer.buildConnectAcceptedFrame(
                        streamId,
                        ConnectAcceptedPayload(
                            status = ConnectAcceptedPayload.STATUS_REJECTED,
                            rejectionReason = "${ErrorCode.ERR_DEVICE_REJECTED}: ${DomainError.DeviceRejected.technicalMessage}",
                            reasonCode = ErrorCode.ERR_DEVICE_REJECTED
                        )
                    )
                    serializer.serializeTo(rejectFrame, outputStream)
                    val err = "Người gửi từ chối kết nối từ thiết bị ${profile.model}"
                    callback?.onError(ErrorCode.ERR_DEVICE_REJECTED, err)
                    throw SecurityException(err)
                }
            }

            // Luôn thông báo thiết bị đã bắt tay thành công lên tầng UI
            onPeerConnected?.invoke(profile)

            // 4. Gửi 0x02 CONNECT_ACCEPTED kèm Manifest
            val isFolder = file.isDirectory
            val transferType = if (isFolder) "BATCH_FILES" else "SINGLE_FILE"
            val (calculatedSha, totalFileSize) = if (isFolder) {
                val zipMeta = ZipStreamPacker.calculateZipMetadata(file, bufferPool)
                Pair(zipMeta.sha256, zipMeta.totalCompressedBytes)
            } else {
                val sha = if (!expectedSha256.isNullOrBlank()) {
                    expectedSha256
                } else {
                    Sha256StreamCalculator.calculateFileSha256(file)
                }
                Pair(sha, file.length())
            }

            val manifestItem = ManifestItemPayload(
                relativePath = file.name,
                fileSize = totalFileSize,
                mimeType = if (isFolder) "application/zip" else "application/octet-stream",
                sha256 = calculatedSha
            )

            // Thiết lập khóa phiên E2EE Ephemeral ECDH cho client LAN này
            var senderE2ePubHex = ""
            var senderE2eNonceHex = ""
            if (peerE2ePayload != null) {
                try {
                    val localE2e = clientE2e.initSession(sessionId)
                    val sas = clientE2e.completeKeyExchange(peerE2ePayload)
                    senderE2ePubHex = E2EKeyExchangePayload.bytesToHex(localE2e.ephemeralPublicKeyBytes)
                    senderE2eNonceHex = E2EKeyExchangePayload.bytesToHex(localE2e.clientNonce)
                    callback?.onSasGenerated(sas)
                } catch (e: Exception) {
                    val rejectFrame = serializer.buildConnectAcceptedFrame(
                        streamId,
                        ConnectAcceptedPayload(
                            status = ConnectAcceptedPayload.STATUS_REJECTED,
                            rejectionReason = "${ErrorCode.ERR_CRYPTO_MALFORMED}: Không thể thiết lập khóa phiên E2EE",
                            reasonCode = ErrorCode.ERR_CRYPTO_MALFORMED
                        )
                    )
                    serializer.serializeTo(rejectFrame, outputStream)
                    callback?.onError(ErrorCode.ERR_CRYPTO_MALFORMED, "Lỗi đàm phán khóa E2EE: ${e.message}")
                    throw SecurityException("${ErrorCode.ERR_CRYPTO_MALFORMED}: Lỗi đàm phán khóa E2EE", e)
                }
            }

            val acceptFrame = serializer.buildConnectAcceptedFrame(
                streamId,
                ConnectAcceptedPayload(
                    status = ConnectAcceptedPayload.STATUS_APPROVED,
                    transferType = transferType,
                    manifest = listOf(manifestItem),
                    e2ePublicKeyHex = senderE2ePubHex,
                    e2eNonceHex = senderE2eNonceHex
                )
            )
            serializer.serializeTo(acceptFrame, outputStream)

            // 5. Đợi 0x03 REQUEST_STREAM từ Receiver
            val requestStreamFrame = parser.parseNextFrame(inputStream)
                ?: throw IOException("Kết nối bị ngắt trước khi nhận REQUEST_STREAM")

            if (requestStreamFrame.msgType != ChunkFrame.TYPE_REQUEST_STREAM) {
                throw IOException("Khung tin mong đợi REQUEST_STREAM (0x03), nhận được: ${requestStreamFrame.msgType}")
            }

            val streamReq = RequestStreamPayload.fromBytes(requestStreamFrame.payload)
            var currentOffset = streamReq.startOffset

            // 6. Quản lý việc truyền dữ liệu qua clientSemaphore và ReceiverRegistry
            val executeTransfer: suspend () -> Result<String> = {
                getReceiverRegistry().markActive(profile.fingerprint, socket, coroutineContext[Job], connectionGen)

                currentState = TransferEngineState.TRANSFERRING
                callback?.onStateChanged(currentState)

                val pipedOut = if (isFolder) PipedOutputStream() else null
                val pipedIn = if (isFolder) PipedInputStream(pipedOut, AppConstants.Buffer.STREAM_PIPE_BYTES) else null
                val folderPackJob = if (isFolder) {
                    launch(Dispatchers.IO) {
                        try {
                            ZipStreamPacker.packDirectoryToStream(file, pipedOut!!, bufferPool)
                        } finally {
                            try { pipedOut?.close() } catch (_: Exception) {}
                        }
                    }
                } else null

                val raf = if (!isFolder) {
                    RandomAccessFile(file, "r").also {
                        it.seek(currentOffset)
                    }
                } else null
                val fileChannel = raf?.channel

                if (isFolder && currentOffset > 0) {
                    pipedIn?.skip(currentOffset)
                }

                var chunkSeq = (currentOffset / bufferPool.bufferSize).toInt()
                var lastSpeedTimestamp = System.currentTimeMillis()
                var bytesSinceLastSpeed = 0L

                val verifyResultDeferred = CompletableDeferred<VerifyResultPayload>()

                // Luồng phụ nhận ACK và VERIFY_RESULT từ Receiver
                val receiverJob = launch(Dispatchers.IO) {
                    try {
                        while (isActive && !isCancelled.get()) {
                            val ackOrVerifyFrame = parser.parseNextFrame(inputStream) ?: break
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
                                        ControlSignalPayload.CMD_PAUSE -> clientPaused.set(true)
                                        ControlSignalPayload.CMD_RESUME -> clientPaused.set(false)
                                        ControlSignalPayload.CMD_CANCEL -> {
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
                    while (currentOffset < totalFileSize && !isCancelled.get() && !clientCancelled.get()) {
                        while ((isPaused.get() || clientPaused.get()) && !isCancelled.get() && !clientCancelled.get()) {
                            delay(AppConstants.Timeout.PAUSE_POLL_INTERVAL_MS)
                        }
                        if (isCancelled.get() || clientCancelled.get()) break

                        val buffer = bufferPool.acquire()
                        val dataToSend = try {
                            val bytesRead = if (isFolder) {
                                pipedIn!!.read(buffer)
                            } else {
                                val byteBuffer = ByteBuffer.wrap(buffer)
                                fileChannel!!.read(byteBuffer)
                            }
                            if (bytesRead > 0) {
                                buffer.copyOfRange(0, bytesRead)
                            } else null
                        } finally {
                            bufferPool.release(buffer)
                        }

                        if (dataToSend == null) break

                        val currentSeq = chunkSeq++
                        val chunkBytes = if (clientE2e.isEstablished()) {
                            clientE2e.encryptChunk(
                                chunkIndex = currentSeq.toLong(),
                                plaintext = dataToSend
                            )
                        } else {
                            dataToSend
                        }
                        val chunkPayload = DataChunkPayload(
                            chunkSeq = currentSeq,
                            chunkOffset = currentOffset,
                            chunkData = chunkBytes
                        )
                        val chunkFrame = serializer.buildDataChunkFrame(streamId, chunkPayload)
                        serializer.serializeTo(chunkFrame, outputStream, autoFlush = false)

                        val bytesCount = dataToSend.size
                        currentOffset += bytesCount
                        bytesSinceLastSpeed += bytesCount

                        val now = System.currentTimeMillis()
                        val delta = now - lastSpeedTimestamp
                        if (delta >= AppConstants.Timeout.PROGRESS_THROTTLE_INTERVAL_MS) {
                            try { outputStream.flush() } catch (_: Exception) {}
                            val speed = (bytesSinceLastSpeed * 1000L) / maxOf(delta, 1L)
                            callback?.onProgress(currentOffset, totalFileSize, speed)
                            peerProfile?.let { prof -> onClientProgress?.invoke(prof, currentOffset, totalFileSize, speed) }
                            lastSpeedTimestamp = now
                            bytesSinceLastSpeed = 0L
                        }
                    }

                    try { outputStream.flush() } catch (_: Exception) {}

                    if (isCancelled.get() || clientCancelled.get()) {
                        val cancelSignal = ControlSignalPayload(command = ControlSignalPayload.CMD_CANCEL)
                        try {
                            serializer.serializeTo(serializer.buildControlSignalFrame(streamId, cancelSignal), outputStream)
                        } catch (_: Exception) {}
                        val reason = if (clientCancelled.get()) "bởi máy nhận ${peerProfile?.model ?: ""}" else "bởi người dùng"
                        throw CancellationException("Phiên gửi đã bị hủy $reason")
                    }

                    // Chờ kết quả VERIFY_RESULT từ Receiver
                    currentState = TransferEngineState.VERIFYING
                    callback?.onStateChanged(currentState)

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
                    folderPackJob?.cancel()
                    try { fileChannel?.close() } catch (_: Exception) {}
                    try { raf?.close() } catch (_: Exception) {}
                    try { pipedIn?.close() } catch (_: Exception) {}
                    try { pipedOut?.close() } catch (_: Exception) {}
                }
            }

            if (clientSemaphore != null) {
                clientSemaphore.withPermit {
                    executeTransfer()
                }
            } else {
                executeTransfer()
            }
        } catch (e: Exception) {
            peerProfile?.let { prof -> onClientFailed?.invoke(prof, e) }
            currentState = if (isCancelled.get() || clientCancelled.get()) TransferEngineState.CANCELLED else TransferEngineState.FAILED
            callback?.onStateChanged(currentState)
            Result.failure(e)
        } finally {
            clientE2e.clear()
            peerProfile?.let { prof ->
                activeSockets.remove(prof.fingerprint)
                getReceiverRegistry().markDisconnected(prof.fingerprint, connectionGen)
            }
            try { socket.close() } catch (_: Exception) {}
        }
    }

    // =====================================================================================
    // CHẾ ĐỘ MÁY KHÁCH NHẬN DỮ LIỆU (RECEIVER CLIENT MODE - SDD MỤC 8.1)
    // Người nhận quét QR, lấy IP/Port/Token của Sender, kết nối Socket và kéo luồng dữ liệu.
    // =====================================================================================

    suspend fun connectReceiver(
        host: String,
        port: Int = DEFAULT_LAN_PORT,
        sessionToken: String,
        sessionId: String,
        targetDirectory: File,
        deviceModel: String = "Android Device",
        deviceManufacturer: String = "Generic",
        deviceFingerprint: String = "fingerprint",
        useTls: Boolean = false,
        requireE2ee: Boolean = true,
        timeoutMs: Int = com.filetransfer.app.core.platform.network.NetworkConfig.LAN_FAST_PROBE_TIMEOUT_MS,
        callback: TransferProgressCallback? = null,
        tempDirectory: File? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        isCancelled.set(false)
        isPaused.set(false)
        currentState = TransferEngineState.CONNECTING
        callback?.onStateChanged(currentState)

        if (!targetDirectory.exists()) {
            targetDirectory.mkdirs()
        }

        val socket = try {
            socketFactory.createSocket(
                host = host,
                port = port,
                useTls = useTls,
                timeoutMs = timeoutMs,
                readTimeoutMs = AppConstants.Timeout.SOCKET_READ_TIMEOUT_MS
            ).also {
                activeSocket = it
            }
        } catch (e: Exception) {
            currentState = TransferEngineState.FAILED
            callback?.onStateChanged(currentState)
            callback?.onError(ErrorCode.ERR_SERVER_BIND_ERROR, "Không thể kết nối đến máy gửi $host:$port - ${e.message}")
            return@withContext Result.failure(e)
        }

        var tempFile: File? = null
        val receiverE2e = E2EEncryptionManager()

        try {
            val inputStream = BufferedInputStream(socket.getInputStream(), AppConstants.Buffer.STREAM_INPUT_BUFFER_BYTES)
            val outputStream = BufferedOutputStream(socket.getOutputStream(), AppConstants.Buffer.STREAM_INPUT_BUFFER_BYTES)
            val streamId = 1

            // 1. Gửi 0x01 CONNECT_REQUEST tới Sender kèm khóa công khai Ephemeral ECDH
            currentState = TransferEngineState.HANDSHAKING
            callback?.onStateChanged(currentState)

            val localE2e = receiverE2e.initSession(sessionId)
            val connectReq = ConnectRequestPayload(
                sessionToken = sessionToken,
                deviceModel = deviceModel,
                deviceManufacturer = deviceManufacturer,
                deviceFingerprint = deviceFingerprint,
                clientNonce = System.currentTimeMillis().toString(),
                e2ePublicKeyHex = E2EKeyExchangePayload.bytesToHex(localE2e.ephemeralPublicKeyBytes),
                e2eNonceHex = E2EKeyExchangePayload.bytesToHex(localE2e.clientNonce)
            )
            val reqFrame = serializer.buildConnectRequestFrame(streamId, connectReq)
            serializer.serializeTo(reqFrame, outputStream)

            // 2. Nhận phản hồi từ Sender: có thể là 0x09 CONNECT_PENDING hoặc 0x02 CONNECT_ACCEPTED
            var initialFrame = parser.parseNextFrame(inputStream)
                ?: throw IOException("Kết nối bị đóng trước khi nhận phản hồi kết nối")

            if (initialFrame.msgType == ChunkFrame.TYPE_CONNECT_PENDING) {
                currentState = TransferEngineState.WAITING_APPROVAL
                callback?.onStateChanged(currentState)
                // Kéo dài read timeout để người gửi có đủ thời gian bấm Dialog phê duyệt
                socket.soTimeout = AppConstants.Timeout.APPROVAL_WAIT_TIMEOUT_MS
                initialFrame = parser.parseNextFrame(inputStream)
                    ?: throw IOException("Kết nối bị đóng trong khi chờ người gửi phê duyệt")
                socket.soTimeout = AppConstants.Timeout.SOCKET_READ_TIMEOUT_MS
            }

            if (initialFrame.msgType != ChunkFrame.TYPE_CONNECT_ACCEPTED) {
                throw IOException("Khung tin mong đợi CONNECT_ACCEPTED (0x02), nhận được: ${initialFrame.msgType}")
            }

            val acceptedPayload = ConnectAcceptedPayload.fromBytes(initialFrame.payload)
            if (!acceptedPayload.isApproved) {
                val errorCode = acceptedPayload.reasonCode ?: ErrorCode.ERR_DEVICE_REJECTED
                val reason = acceptedPayload.rejectionReason ?: "$errorCode: ${DomainError.DeviceRejected.technicalMessage}"
                callback?.onError(errorCode, reason)
                throw SecurityException(reason)
            }

            if (acceptedPayload.e2ePublicKeyHex.isNotBlank() && acceptedPayload.e2eNonceHex.isNotBlank()) {
                try {
                    val peerE2e = E2EKeyExchangePayload(
                        streamId = sessionId,
                        ephemeralPublicKeyBytes = E2EKeyExchangePayload.hexToBytes(acceptedPayload.e2ePublicKeyHex),
                        clientNonce = E2EKeyExchangePayload.hexToBytes(acceptedPayload.e2eNonceHex),
                        timestamp = System.currentTimeMillis()
                    )
                    val sas = receiverE2e.completeKeyExchange(peerE2e)
                    callback?.onSasGenerated(sas)
                } catch (e: Exception) {
                    callback?.onError(ErrorCode.ERR_CRYPTO_MALFORMED, "Thông số khóa E2EE từ máy gửi không hợp lệ")
                    throw SecurityException("${ErrorCode.ERR_CRYPTO_MALFORMED}: Thông số khóa E2EE không hợp lệ", e)
                }
            } else if (requireE2ee) {
                val err = "${ErrorCode.ERR_CRYPTO_MALFORMED}: Máy gửi không hỗ trợ trao đổi khóa E2EE bắt buộc trên LAN"
                callback?.onError(ErrorCode.ERR_CRYPTO_MALFORMED, err)
                throw SecurityException(err)
            }

            val manifestItem = acceptedPayload.manifest.firstOrNull()
                ?: throw IOException("Manifest rỗng từ máy gửi")

            // Kiểm toán dung lượng đĩa trống thực tế (StatFs) theo SDD 8.5 & FR-RCV-02
            val isSpaceSufficient = storageAuditor.hasSufficientSpace(manifestItem.fileSize, targetDirectory)
            if (!isSpaceSufficient) {
                val errFrame = serializer.buildErrorAlertFrame(
                    streamId = streamId,
                    payload = ErrorAlertPayload(
                        errorCode = ErrorCode.ERR_INSUFFICIENT_STORAGE,
                        errorMessage = "ERR_INSUFFICIENT_STORAGE: ${DomainError.InsufficientStorage.technicalMessage}"
                    )
                )
                try { serializer.serializeTo(errFrame, outputStream) } catch (_: Exception) {}
                val err = "${ErrorCode.ERR_INSUFFICIENT_STORAGE}: Thiết bị không đủ bộ nhớ trống (cần ${manifestItem.fileSize} bytes kèm 50MB an toàn)"
                callback?.onError(ErrorCode.ERR_INSUFFICIENT_STORAGE, err)
                throw IOException(err)
            }

            val sanitizedName = FilenameSanitizer.sanitize(manifestItem.relativePath)
            val effectiveTempDir = (tempDirectory ?: targetDirectory).apply { mkdirs() }
            val tempFileName = if (tempDirectory != null) {
                "${sessionId.take(8)}_$sanitizedName.tmp"
            } else {
                "$sanitizedName.tmp"
            }
            val finalTargetFile = File(targetDirectory, sanitizedName)
            val tempTargetFile = File(effectiveTempDir, tempFileName).also { tempFile = it }

            // Kiểm tra khả năng Resume: Sử dụng giá trị nhỏ hơn giữa confirmed offset trong CSDL và kích thước tệp vật lý thực tế
            val confirmedDbOffset = sessionDao?.getSessionById(sessionId)?.confirmedOffset ?: 0L
            val physicalLen = if (tempTargetFile.exists()) tempTargetFile.length() else 0L
            val startOffset = if (tempTargetFile.exists() && physicalLen > 0 && confirmedDbOffset > 0) {
                minOf(confirmedDbOffset, physicalLen)
            } else if (tempTargetFile.exists() && physicalLen < manifestItem.fileSize) {
                physicalLen
            } else {
                if (tempTargetFile.exists()) tempTargetFile.delete()
                0L
            }

            // Cắt gọn file vật lý đúng bằng startOffset nếu file dài hơn (loại bỏ dữ liệu rác chưa commit)
            if (tempTargetFile.exists() && tempTargetFile.length() > startOffset) {
                try {
                    RandomAccessFile(tempTargetFile, "rw").use { it.setLength(startOffset) }
                } catch (_: Exception) {}
            }

            // 3. Gửi 0x03 REQUEST_STREAM
            val streamReq = RequestStreamPayload(sessionId = sessionId, startOffset = startOffset)
            val streamReqFrame = serializer.buildRequestStreamFrame(streamId, streamReq)
            serializer.serializeTo(streamReqFrame, outputStream)

            // 4. Nhận luồng DATA_CHUNK (0x04) và ghi Checkpoint
            currentState = TransferEngineState.TRANSFERRING
            callback?.onStateChanged(currentState)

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
                    while (isPaused.get() && !isCancelled.get()) {
                        delay(AppConstants.Timeout.PAUSE_POLL_INTERVAL_MS)
                    }
                    if (isCancelled.get()) break

                    val frame = parser.parseNextFrame(inputStream)
                        ?: throw IOException("Luồng truyền bị ngắt khi tệp mới nhận được $receivedBytesTotal / ${manifestItem.fileSize} bytes")

                    when (frame.msgType) {
                        ChunkFrame.TYPE_DATA_CHUNK -> {
                            val chunk = DataChunkPayload.fromBytes(frame.payload)
                            val plaintextData = if (receiverE2e.isEstablished()) {
                                if (chunk.chunkSeq != expectedChunkSeq) {
                                    SafeLogger.e("LanTransferEngine", "CẢNH BÁO AN NINH: Sai thứ tự chunk LAN (nhận #${chunk.chunkSeq}, kỳ vọng #$expectedChunkSeq)")
                                    checkpointTracker.flushFinal(fileChannel)
                                    SafeFileDeleter.closeAndWipe(tempTargetFile, fileChannel, raf)
                                    currentState = TransferEngineState.FAILED
                                    callback?.onStateChanged(currentState)
                                    callback?.onError(
                                        ErrorCode.ERR_CRYPTO_TAMPERED,
                                        "Phát hiện chèn hoặc hoán đổi gói tin trên đường truyền LAN"
                                    )
                                    throw SecurityException("${ErrorCode.ERR_CRYPTO_TAMPERED}: Chunk sequence mismatch")
                                }
                                expectedChunkSeq++
                                try {
                                    receiverE2e.decryptChunk(
                                        chunkIndex = chunk.chunkSeq.toLong(),
                                        encryptedPacket = chunk.chunkData
                                    )
                                } catch (e: AEADBadTagException) {
                                    SafeLogger.e("LanTransferEngine", "CẢNH BÁO AN NINH: Sai AEAD Tag trên kênh LAN tại chunk #${chunk.chunkSeq}")
                                    checkpointTracker.flushFinal(fileChannel)
                                    SafeFileDeleter.closeAndWipe(tempTargetFile, fileChannel, raf)
                                    currentState = TransferEngineState.FAILED
                                    callback?.onStateChanged(currentState)
                                    callback?.onError(
                                        ErrorCode.ERR_CRYPTO_TAMPERED,
                                        "Phát hiện can thiệp dữ liệu trái phép trên kênh LAN (chunk #${chunk.chunkSeq})"
                                    )
                                    throw SecurityException("${ErrorCode.ERR_CRYPTO_TAMPERED}: AEAD Tag verification failed", e)
                                } catch (e: IllegalArgumentException) {
                                    SafeLogger.e("LanTransferEngine", "Lỗi gói tin mã hóa LAN sai định dạng tại chunk #${chunk.chunkSeq}: ${e.message}")
                                    checkpointTracker.flushFinal(fileChannel)
                                    SafeFileDeleter.closeAndWipe(tempTargetFile, fileChannel, raf)
                                    currentState = TransferEngineState.FAILED
                                    callback?.onStateChanged(currentState)
                                    callback?.onError(
                                        ErrorCode.ERR_CRYPTO_MALFORMED,
                                        "Gói tin mã hóa LAN bị sai cấu trúc tại chunk #${chunk.chunkSeq}"
                                    )
                                    throw e
                                }
                            } else {
                                chunk.chunkData
                            }

                            val byteBuffer = ByteBuffer.wrap(plaintextData)
                            fileChannel.write(byteBuffer)

                            val dataLen = plaintextData.size
                            receivedBytesTotal += dataLen
                            bytesSinceLastSpeed += dataLen

                            val ackOffset = checkpointTracker.recordBytesWritten(fileChannel, dataLen)
                            if (ackOffset != null) {
                                val ackFrame = serializer.buildChunkAckFrame(frame.streamId, ChunkAckPayload(ackOffset))
                                serializer.serializeTo(ackFrame, outputStream)
                            }

                            val now = System.currentTimeMillis()
                            val timeDelta = now - lastSpeedTimestamp
                            if (timeDelta >= 500) {
                                val speed = (bytesSinceLastSpeed * 1000L) / maxOf(timeDelta, 1L)
                                callback?.onProgress(receivedBytesTotal, manifestItem.fileSize, speed)
                                lastSpeedTimestamp = now
                                bytesSinceLastSpeed = 0L
                            }
                        }

                        ChunkFrame.TYPE_CONTROL_SIGNAL -> {
                            val signal = ControlSignalPayload.fromBytes(frame.payload)
                            when (signal.command) {
                                ControlSignalPayload.CMD_PAUSE -> pause()
                                ControlSignalPayload.CMD_RESUME -> resume()
                                ControlSignalPayload.CMD_CANCEL -> {
                                    cancel()
                                    throw IOException("Phía gửi yêu cầu CANCEL phiên truyền")
                                }
                            }
                        }
                    }
                }

                try { outputStream.flush() } catch (_: Exception) {}

                if (isCancelled.get()) {
                    throw CancellationException("Phiên truyền đã bị người dùng hủy")
                }

                // 5. Xác thực toàn vẹn tệp SHA-256
                currentState = TransferEngineState.VERIFYING
                callback?.onStateChanged(currentState)

                checkpointTracker.flushFinal(fileChannel)
                fileChannel.close()
                raf.close()

                val calculatedSha256 = Sha256StreamCalculator.calculateFileSha256(tempTargetFile)
                val isVerified = calculatedSha256.equals(manifestItem.sha256, ignoreCase = true)

                if (isVerified) {
                    val finalResultFile: File
                    if (acceptedPayload.transferType == "FOLDER_ZIP" || acceptedPayload.transferType == "BATCH_FILES") {
                        val extractDir = File(targetDirectory, sanitizedName)
                        extractDir.mkdirs()
                        try {
                            SafeStreamExtractor.extractZipFile(
                                zipFile = tempTargetFile,
                                destinationDir = extractDir,
                                bufferPool = bufferPool
                            )
                            finalResultFile = extractDir
                        } finally {
                            SafeFileDeleter.wipeAndSanitizeFile(tempTargetFile)
                        }
                    } else {
                        if (finalTargetFile.exists()) finalTargetFile.delete()
                        val renameSuccess = tempTargetFile.renameTo(finalTargetFile)
                        if (!renameSuccess) {
                            tempTargetFile.inputStream().use { input ->
                                finalTargetFile.outputStream().use { output ->
                                    input.copyTo(output)
                                }
                            }
                            SafeFileDeleter.wipeAndSanitizeFile(tempTargetFile)
                        }
                        finalResultFile = finalTargetFile
                    }
                    sessionDao?.updateSessionFile(sessionId, finalResultFile.absolutePath)

                    val verifyFrame = serializer.buildVerifyResultFrame(
                        streamId = streamId,
                        payload = VerifyResultPayload(sessionId, VerifyResultPayload.STATUS_SUCCESS, calculatedSha256)
                    )
                    serializer.serializeTo(verifyFrame, outputStream)

                    currentState = TransferEngineState.COMPLETED
                    callback?.onStateChanged(currentState)
                    callback?.onCompleted(sessionId, calculatedSha256)

                    Result.success(finalResultFile)
                } else {
                    val verifyFrame = serializer.buildVerifyResultFrame(
                        streamId = streamId,
                        payload = VerifyResultPayload(sessionId, VerifyResultPayload.STATUS_CHECKSUM_FAILED, calculatedSha256)
                    )
                    serializer.serializeTo(verifyFrame, outputStream)

                    SafeFileDeleter.wipeAndSanitizeFile(tempTargetFile)
                    currentState = TransferEngineState.FAILED
                    callback?.onStateChanged(currentState)
                    val err = "Sai lệch mã băm SHA-256: kỳ vọng ${manifestItem.sha256}, thực tế $calculatedSha256"
                    callback?.onError(ErrorCode.ERR_CHECKSUM_MISMATCH, err)
                    Result.failure(SecurityException(err))
                }
            } finally {
                try { fileChannel.close() } catch (_: Exception) {}
                try { raf.close() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            currentState = if (isCancelled.get()) TransferEngineState.CANCELLED else TransferEngineState.FAILED
            callback?.onStateChanged(currentState)
            if (tempFile != null && tempFile!!.exists() && isCancelled.get()) {
                SafeFileDeleter.wipeAndSanitizeFile(tempFile!!)
            }
            Result.failure(e)
        } finally {
            receiverE2e.clear()
            try { socket.close() } catch (_: Exception) {}
            activeSocket = null
        }
    }
}
