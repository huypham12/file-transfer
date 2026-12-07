package com.filetransfer.app.core.transfer.relay

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.network.relay.AttachStreamRequest
import com.filetransfer.app.core.network.relay.AttachStreamResponse
import com.filetransfer.app.core.network.relay.RelayWebSocketConnection
import com.filetransfer.app.core.protocol.BinaryFrameParser
import com.filetransfer.app.core.protocol.ChunkAckPayload
import com.filetransfer.app.core.protocol.ChunkFrame
import com.filetransfer.app.core.protocol.ConnectAcceptedPayload
import com.filetransfer.app.core.protocol.ConnectRequestPayload
import com.filetransfer.app.core.protocol.ControlSignalPayload
import com.filetransfer.app.core.protocol.DataChunkPayload
import com.filetransfer.app.core.protocol.ErrorAlertPayload
import com.filetransfer.app.core.protocol.FrameSerializer
import com.filetransfer.app.core.protocol.ManifestItemPayload
import com.filetransfer.app.core.protocol.RequestStreamPayload
import com.filetransfer.app.core.protocol.VerifyResultPayload
import com.filetransfer.app.core.security.crypto.E2EEncryptionManager
import com.filetransfer.app.core.security.crypto.E2EKeyExchangePayload
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.security.sanitizer.FilenameSanitizer
import com.filetransfer.app.core.storage.saf.SafeFileDeleter
import com.filetransfer.app.core.security.sanitizer.SafeLogger
import javax.crypto.AEADBadTagException
import com.filetransfer.app.core.transfer.buffer.BufferPoolManager
import com.filetransfer.app.core.transfer.checkpoint.CheckpointTracker
import com.filetransfer.app.core.transfer.TransferEngineState
import com.filetransfer.app.core.transfer.TransferProgressCallback
import com.filetransfer.app.data.local.db.dao.TransferSessionDao
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.model.TransferSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import java.util.UUID
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Động cơ Truyền tải Chuyển tiếp Internet E2EE qua Zero-Knowledge Relay (RelayClientEngine).
 * Tuân thủ:
 * 1. SRS FR-TRF-03: Kênh truyền chuyển tiếp Internet Zero-Knowledge không lưu đĩa.
 * 2. SAD ADR-01 & ADR-05: WebSocket WSS chuyển tiếp khung tin nhị phân.
 * 3. SDD Mục 6.3 & 8.3: Trao đổi khóa Ephemeral ECDH, dẫn xuất HKDF, mã hóa khối AES-256-GCM.
 * 4. Tự động phục hồi đứt mạng với Exponential Backoff (1s, 2s, 4s).
 */
class RelayClientEngine(
    private val bufferPool: BufferPoolManager = BufferPoolManager(),
    private val sessionDao: TransferSessionDao? = null,
    private val checkpointThresholdBytes: Long = AppConstants.FlowControl.CHECKPOINT_THRESHOLD_RELAY,
    private val e2eManager: E2EEncryptionManager = E2EEncryptionManager(),
    private val okHttpClient: OkHttpClient = RelayWebSocketConnection.defaultClient
) {
    companion object {
        fun isSasOrTamperError(error: Throwable): Boolean {
            val msg = error.message ?: return false
            return msg.contains(ErrorCode.ERR_CRYPTO_TAMPERED) ||
                msg.contains("0x305") ||
                msg.contains("SAS", ignoreCase = true)
        }

        fun isNonRetryableSecurityRejection(error: Throwable): Boolean {
            val msg = error.message ?: return false
            return msg.contains(ErrorCode.ERR_DEVICE_REJECTED) ||
                msg.contains("0x102") ||
                msg.contains("từ chối", ignoreCase = true) ||
                isSasOrTamperError(error)
        }
    }

    private data class PeerSasAbort(val errorCode: String, val errorMessage: String)

    private val serializer = FrameSerializer()
    private val parser = BinaryFrameParser()

    private val isCancelled = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private var activeConnection: RelayWebSocketConnection? = null
    private var activePartFile: File? = null

    @Volatile
    private var currentState: TransferEngineState = TransferEngineState.IDLE

    private suspend fun awaitSasVerificationWithPeerMonitor(
        connection: RelayWebSocketConnection,
        sas: String,
        sasVerifier: suspend (String) -> Boolean,
        localAlertMessage: String,
        localThrowMessage: String,
        callback: TransferProgressCallback?,
        streamIdInt: Int
    ): ByteArray? = coroutineScope {
        var preReadFrame: ByteArray? = null
        val userDecision = async { sasVerifier.invoke(sas) }
        val peerAbort = async {
            while (isActive) {
                val frameBytes = try {
                    connection.receiveBinary(AppConstants.Timeout.QR_TTL_MS)
                } catch (_: Exception) {
                    return@async PeerSasAbort(
                        errorCode = ErrorCode.ERR_CRYPTO_TAMPERED,
                        errorMessage = "Đối tác đã ngắt kết nối hoặc quá thời gian chờ xác nhận SAS."
                    )
                }
                val frame = parseFrame(frameBytes)
                if (frame.msgType == ChunkFrame.TYPE_ERROR_ALERT) {
                    val errPayload = ErrorAlertPayload.fromBytes(frame.payload)
                    return@async PeerSasAbort(errPayload.errorCode, errPayload.errorMessage)
                }
                preReadFrame = frameBytes
                connection.awaitClosed()
                return@async PeerSasAbort(
                    errorCode = ErrorCode.ERR_CRYPTO_TAMPERED,
                    errorMessage = "Đối tác đã đóng kết nối trong khi chờ xác nhận SAS."
                )
            }
            PeerSasAbort(ErrorCode.ERR_CRYPTO_TAMPERED, "Phiên chờ SAS đã bị hủy.")
        }

        val matched = select<Boolean> {
            userDecision.onAwait { decision ->
                peerAbort.cancel()
                decision
            }
            peerAbort.onAwait { abort ->
                userDecision.cancel()
                callback?.onError(abort.errorCode, abort.errorMessage)
                throw SecurityException("${abort.errorCode}: ${abort.errorMessage}")
            }
        }

        if (!matched) {
            try {
                val alertPayload = ErrorAlertPayload(
                    errorCode = ErrorCode.ERR_CRYPTO_TAMPERED,
                    errorMessage = localAlertMessage
                )
                connection.sendBinary(serializeFrame(serializer.buildErrorAlertFrame(streamIdInt, alertPayload)))
            } catch (_: Exception) {}
            callback?.onError(ErrorCode.ERR_CRYPTO_TAMPERED, localThrowMessage)
            throw SecurityException("${ErrorCode.ERR_CRYPTO_TAMPERED}: $localThrowMessage")
        }
        preReadFrame
    }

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
            activeConnection?.let { conn ->
                val cancelPayload = ControlSignalPayload(
                    command = ControlSignalPayload.CMD_CANCEL,
                    reasonCode = 0
                )
                val cancelFrame = serializer.buildControlSignalFrame(1, cancelPayload)
                conn.sendBinary(serializeFrame(cancelFrame))
            }
        } catch (_: Exception) {}
        activeConnection?.close(1000, "Người dùng đã hủy phiên")
        activePartFile?.let {
            try {
                SafeFileDeleter.wipeAndSanitizeFile(it)
            } catch (_: Exception) {}
        }
    }

    private fun serializeFrame(frame: ChunkFrame): ByteArray {
        val baos = ByteArrayOutputStream()
        serializer.serializeTo(frame, baos)
        return baos.toByteArray()
    }

    private fun parseFrame(bytes: ByteArray): ChunkFrame {
        val bais = ByteArrayInputStream(bytes)
        return parser.parseNextFrame(bais) ?: throw IOException("Khung tin nhị phân không hợp lệ hoặc bị cắt cụt")
    }

    /**
     * Kiểm chứng khả năng hoạt động thực tế của một Relay Server:
     * Mở kết nối WebSocket, gửi bản tin ATTACH_STREAM thử nghiệm và xác nhận phản hồi ATTACHED,
     * sau đó đóng kết nối ngay để máy chủ giải phóng kênh khỏi RAM.
     */
    suspend fun verifyRelayCapability(
        relayWsUrl: String,
        timeoutMs: Long = AppConstants.Timeout.RELAY_PREFLIGHT_TIMEOUT_MS
    ): Boolean = withContext(Dispatchers.IO) {
        if (relayWsUrl.isBlank()) return@withContext false
        val probeConn = RelayWebSocketConnection(okHttpClient)
        try {
            withTimeout(timeoutMs) {
                probeConn.connect(relayWsUrl, timeoutMs)
                val probeStreamId = "probe-${UUID.randomUUID()}"
                val probeReq = AttachStreamRequest(
                    streamId = probeStreamId,
                    role = "SENDER",
                    authTicket = "probe-ticket-${UUID.randomUUID()}",
                    ttlSeconds = 10
                )
                probeConn.sendText(probeReq.toJson())
                val respStr = probeConn.receiveText(timeoutMs)
                val resp = AttachStreamResponse.fromJson(respStr)
                resp.isSuccess
            }
        } catch (_: Exception) {
            false
        } finally {
            try {
                probeConn.close(1000, "Probe complete")
            } catch (_: Exception) {}
        }
    }

    /**
     * Duyệt tuần tự danh sách Relay ứng viên theo thứ tự ưu tiên (Default -> Backup)
     * và trả về URL đầu tiên xác nhận có thể tạo phiên WebSocket thành công.
     */
    suspend fun selectAvailableRelay(
        candidates: List<String>,
        timeoutMs: Long = AppConstants.Timeout.RELAY_PREFLIGHT_TIMEOUT_MS
    ): String? {
        for (url in candidates) {
            if (verifyRelayCapability(url, timeoutMs)) {
                return url
            }
        }
        return null
    }

    /**
     * Gửi tệp tin qua Relay Server (Sender Flow) với cơ chế tự động thử lại khi mất kết nối.
     */
    suspend fun sendFileViaRelayWithRetry(
        relayWsUrl: String,
        session: TransferSession,
        fileChannel: FileChannel,
        expectedSha256: String,
        callback: TransferProgressCallback? = null,
        peerValidator: (suspend (ConnectRequestPayload) -> Boolean)? = null,
        onPeerConnected: ((DeviceProfile) -> Unit)? = null,
        sasVerifier: (suspend (String) -> Boolean)? = null,
        ttlSeconds: Int = 0,
        maxRetries: Int = AppConstants.Retry.MAX_RELAY_RETRIES
    ): Boolean {
        var attempt = 0
        val backoffDelays = AppConstants.Retry.BACKOFF_DELAYS_MS

        while (attempt <= maxRetries && !isCancelled.get()) {
            try {
                return sendFileViaRelay(
                    relayWsUrl = relayWsUrl,
                    session = session,
                    fileChannel = fileChannel,
                    expectedSha256 = expectedSha256,
                    callback = callback,
                    peerValidator = peerValidator,
                    onPeerConnected = onPeerConnected,
                    sasVerifier = sasVerifier,
                    ttlSeconds = ttlSeconds
                )
            } catch (e: Exception) {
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

    /**
     * Gửi tệp tin qua Relay Server (Sender Flow - Single Attempt).
     */
    suspend fun sendFileViaRelay(
        relayWsUrl: String,
        session: TransferSession,
        fileChannel: FileChannel,
        expectedSha256: String,
        callback: TransferProgressCallback? = null,
        peerValidator: (suspend (ConnectRequestPayload) -> Boolean)? = null,
        onPeerConnected: ((DeviceProfile) -> Unit)? = null,
        sasVerifier: (suspend (String) -> Boolean)? = null,
        ttlSeconds: Int = 0
    ): Boolean = withContext(Dispatchers.IO) {
        isCancelled.set(false)
        isPaused.set(false)
        currentState = TransferEngineState.CONNECTING
        callback?.onStateChanged(currentState)

        val connection = RelayWebSocketConnection(okHttpClient)
        activeConnection = connection

        val initialOffset = sessionDao?.getSessionById(session.sessionId)?.confirmedOffset ?: session.confirmedOffset
        val confirmedOffset = AtomicLong(initialOffset)
        val verifyResultDeferred = CompletableDeferred<VerifyResultPayload>()
        var readerJob: Job? = null
        val streamIdInt = 1

        try {
            connection.connect(relayWsUrl)

            // 1. Gửi bản tin ATTACH_STREAM
            val attachReq = AttachStreamRequest(
                streamId = session.sessionId,
                role = "SENDER",
                authTicket = session.sessionToken,
                ttlSeconds = ttlSeconds
            )
            connection.sendText(attachReq.toJson())

            val attachRespStr = connection.receiveText()
            val attachResp = AttachStreamResponse.fromJson(attachRespStr)
            if (attachResp.isBusy) {
                val busyMsg = attachResp.message ?: "Kênh chuyển tiếp Relay đang bận phục vụ thiết bị khác (chế độ 1-1)."
                throw IOException("${ErrorCode.ERR_RELAY_CHANNEL_BUSY}: $busyMsg")
            }
            if (!attachResp.isSuccess) {
                throw IOException("Relay từ chối gắn kết nối: ${attachResp.message}")
            }

            currentState = TransferEngineState.HANDSHAKING
            callback?.onStateChanged(currentState)

            // 2. Trao đổi khóa phiên E2EE (Ephemeral ECDH)
            val localE2ePayload = e2eManager.initSession(session.sessionId)
            connection.sendText(localE2ePayload.toJson())

            val peerE2eJson = connection.receiveText()
            val peerE2ePayload = E2EKeyExchangePayload.fromJson(peerE2eJson)
            val sas = e2eManager.completeKeyExchange(peerE2ePayload)
            callback?.onSasGenerated(sas)

            // Chặn luồng chờ người dùng xác nhận khớp mã SAS 6 chữ số (chống MitM chủ động trên kênh Relay)
            var preReadPeerAuthBytes: ByteArray? = null
            if (sasVerifier != null) {
                currentState = TransferEngineState.WAITING_SAS_VERIFICATION
                callback?.onStateChanged(currentState)
                preReadPeerAuthBytes = awaitSasVerificationWithPeerMonitor(
                    connection = connection,
                    sas = sas,
                    sasVerifier = sasVerifier,
                    localAlertMessage = "Người gửi hủy phiên: Mã xác thực SAS không trùng khớp.",
                    localThrowMessage = "Mã xác thực SAS không trùng khớp. Đã hủy truyền qua Relay để phòng chống MitM.",
                    callback = callback,
                    streamIdInt = streamIdInt
                )
                currentState = TransferEngineState.HANDSHAKING
                callback?.onStateChanged(currentState)
            }

            // 3. Trao đổi xác thực hai chiều qua Binary Frames
            val myManufacturer = try {
                android.os.Build.MANUFACTURER?.takeIf { it.isNotBlank() } ?: "Android"
            } catch (_: Throwable) {
                "Android"
            }
            val myModel = try {
                android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "Generic Device"
            } catch (_: Throwable) {
                "Generic Device"
            }

            val connectPayload = ConnectRequestPayload(
                sessionToken = session.sessionToken,
                deviceModel = myModel,
                deviceManufacturer = myManufacturer,
                deviceFingerprint = session.peerFingerprint.ifBlank { "sender_fp" },
                clientNonce = System.currentTimeMillis().toString()
            )
            val authFrame = serializer.buildConnectRequestFrame(streamIdInt, connectPayload)
            connection.sendBinary(serializeFrame(authFrame))

            val peerAuthBytes = preReadPeerAuthBytes ?: connection.receiveBinary()
            val peerAuthFrame = parseFrame(peerAuthBytes)
            if (peerAuthFrame.msgType == ChunkFrame.TYPE_ERROR_ALERT) {
                val errPayload = ErrorAlertPayload.fromBytes(peerAuthFrame.payload)
                callback?.onError(errPayload.errorCode, errPayload.errorMessage)
                throw SecurityException("${errPayload.errorCode}: ${errPayload.errorMessage}")
            }
            val peerAuthPayload = ConnectRequestPayload.fromBytes(peerAuthFrame.payload)

            // Thẩm định sessionToken của bên nhận
            if (session.sessionToken.isNotBlank() && peerAuthPayload.sessionToken != session.sessionToken) {
                callback?.onError(ErrorCode.ERR_INVALID_CREDENTIAL, "Session token của bên nhận không khớp")
                throw SecurityException("Bên nhận mang session token không hợp lệ")
            }
            if (peerValidator != null) {
                val isApproved = try {
                    peerValidator.invoke(peerAuthPayload)
                } catch (e: DomainError.SessionFull) {
                    try {
                        val alertPayload = ErrorAlertPayload(
                            errorCode = ErrorCode.ERR_SESSION_FULL,
                            errorMessage = "Phiên chia sẻ đã đủ số lượng máy nhận tối đa (${e.maxCapacity} máy)."
                        )
                        val alertFrame = serializer.buildErrorAlertFrame(streamIdInt, alertPayload)
                        connection.sendBinary(serializeFrame(alertFrame))
                    } catch (_: Exception) {}
                    throw IOException("${ErrorCode.ERR_SESSION_FULL}: Phiên chia sẻ đã đầy (${e.maxCapacity} máy)")
                } catch (e: DomainError) {
                    try {
                        val alertPayload = ErrorAlertPayload(
                            errorCode = e.code,
                            errorMessage = "Yêu cầu kết nối của bạn đã bị người gửi từ chối."
                        )
                        val alertFrame = serializer.buildErrorAlertFrame(streamIdInt, alertPayload)
                        connection.sendBinary(serializeFrame(alertFrame))
                    } catch (_: Exception) {}
                    throw SecurityException("${e.code}: Người gửi đã từ chối yêu cầu kết nối từ thiết bị ${peerAuthPayload.deviceModel}")
                }
                if (!isApproved) {
                    try {
                        val alertPayload = ErrorAlertPayload(
                            errorCode = ErrorCode.ERR_DEVICE_REJECTED,
                            errorMessage = "Yêu cầu kết nối của bạn đã bị người gửi từ chối."
                        )
                        val alertFrame = serializer.buildErrorAlertFrame(streamIdInt, alertPayload)
                        connection.sendBinary(serializeFrame(alertFrame))
                    } catch (_: Exception) {}
                    throw SecurityException("${ErrorCode.ERR_DEVICE_REJECTED}: Người gửi đã từ chối yêu cầu kết nối từ thiết bị ${peerAuthPayload.deviceModel}")
                }
            }

            val peerProfile = DeviceProfile(
                manufacturer = peerAuthPayload.deviceManufacturer.ifBlank { "Android" },
                model = peerAuthPayload.deviceModel.ifBlank { "Receiver" },
                fingerprint = peerAuthPayload.deviceFingerprint
            )
            onPeerConnected?.invoke(peerProfile)

            // 4. Gửi CONNECT_ACCEPTED (0x02) sang Receiver (SDD Mục 6.2)
            val effectiveFileName = if (session.manifestJson.isNotBlank() && session.manifestJson != "[]") {
                session.manifestJson
            } else {
                "file_${session.sessionId.take(8)}"
            }
            val manifestItem = ManifestItemPayload(
                relativePath = effectiveFileName,
                fileSize = session.totalBytes,
                mimeType = "application/octet-stream",
                sha256 = expectedSha256
            )
            val acceptedPayload = ConnectAcceptedPayload(
                status = ConnectAcceptedPayload.STATUS_APPROVED,
                transferType = session.transferType.name,
                manifest = listOf(manifestItem)
            )
            val manifestFrame = serializer.buildConnectAcceptedFrame(streamIdInt, acceptedPayload)
            connection.sendBinary(serializeFrame(manifestFrame))

            // Đợi phản hồi REQUEST_STREAM (0x03) từ Receiver
            val responseBytes = connection.receiveBinary()
            val responseFrame = parseFrame(responseBytes)
            if (responseFrame.msgType != ChunkFrame.TYPE_REQUEST_STREAM) {
                throw IOException("Khung tin mong đợi REQUEST_STREAM (0x03), nhận được: ${responseFrame.msgType}")
            }
            val requestStreamPayload = RequestStreamPayload.fromBytes(responseFrame.payload)

            val startOffset = requestStreamPayload.startOffset
            confirmedOffset.set(startOffset)
            sessionDao?.updateCheckpoint(session.sessionId, startOffset)
            fileChannel.position(startOffset)

            // 5. Khởi chạy Coroutine lắng nghe các gói tin điều khiển từ Receiver (ACK, VERIFY_RESULT)
            val coroutineScope = CoroutineScope(Dispatchers.IO)
            readerJob = coroutineScope.launch {
                try {
                    while (isActive && connection.isOpen()) {
                        val frameBytes = try {
                            connection.receiveBinary()
                        } catch (e: Exception) {
                            break
                        }
                        val frame = parseFrame(frameBytes)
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
                                if (sig.command == "CANCEL") {
                                    verifyResultDeferred.completeExceptionally(IOException("Phía nhận đã hủy"))
                                    break
                                }
                            }
                            else -> {}
                        }
                    }
                } finally {
                    if (!verifyResultDeferred.isCompleted) {
                        verifyResultDeferred.completeExceptionally(
                            EOFException("Kết nối Relay bị đóng trước khi nhận kết quả thẩm định")
                        )
                    }
                }
            }

            currentState = TransferEngineState.TRANSFERRING
            callback?.onStateChanged(currentState)

            var currentOffset = startOffset
            val totalBytes = session.totalBytes
            var chunkSeq = (startOffset / bufferPool.bufferSize).toInt()
            val startTime = System.currentTimeMillis()
            val maxInflightBytes = AppConstants.FlowControl.MAX_INFLIGHT_BYTES // 4MB Cửa sổ trượt (Sliding Window Flow Control)

            // 6. Vòng lặp truyền khối dữ liệu
            while (currentOffset < totalBytes && !isCancelled.get()) {
                while (isPaused.get() && !isCancelled.get()) {
                    delay(AppConstants.Timeout.PAUSE_POLL_INTERVAL_MS)
                }
                if (isCancelled.get()) break

                // Backpressure: Nếu lượng dữ liệu bay trước vượt quá 4MB so với mốc ACK đã xác nhận, tạm dừng nhường luồng chờ ACK
                while (currentOffset - confirmedOffset.get() >= maxInflightBytes && !isCancelled.get()) {
                    delay(AppConstants.Timeout.BACKPRESSURE_POLL_INTERVAL_MS)
                }
                if (isCancelled.get()) break

                val buffer = bufferPool.acquire()
                val bytesRead = try {
                    fileChannel.read(ByteBuffer.wrap(buffer))
                } catch (e: Exception) {
                    bufferPool.release(buffer)
                    throw e
                }

                if (bytesRead == -1) {
                    bufferPool.release(buffer)
                    break
                }

                try {
                    // Mã hóa E2EE cho payload
                    val encryptedChunk = e2eManager.encryptChunk(
                        chunkIndex = chunkSeq.toLong(),
                        plaintext = buffer,
                        offset = 0,
                        length = bytesRead
                    )

                    // Đóng gói Binary Frame DATA_CHUNK
                    val dataChunkPayload = DataChunkPayload(
                        chunkSeq = chunkSeq,
                        chunkOffset = currentOffset,
                        chunkData = encryptedChunk
                    )
                    val frame = serializer.buildDataChunkFrame(streamIdInt, dataChunkPayload)
                    val frameBytes = serializeFrame(frame)

                    val sent = connection.sendBinary(frameBytes)
                    if (!sent) {
                        throw IOException("Gửi binary frame qua WebSocket thất bại")
                    }

                    currentOffset += bytesRead
                    chunkSeq++

                    val elapsed = maxOf(1L, System.currentTimeMillis() - startTime)
                    val speed = (currentOffset - startOffset) * 1000L / elapsed
                    callback?.onProgress(currentOffset, totalBytes, speed)
                } finally {
                    bufferPool.release(buffer)
                }
            }

            if (isCancelled.get()) {
                currentState = TransferEngineState.CANCELLED
                callback?.onStateChanged(currentState)
                return@withContext false
            }

            // 7. Đợi VERIFY_RESULT từ Receiver
            currentState = TransferEngineState.VERIFYING
            callback?.onStateChanged(currentState)
            val verifyResult = verifyResultDeferred.await()

            if (verifyResult.status == "SUCCESS") {
                currentState = TransferEngineState.COMPLETED
                callback?.onStateChanged(currentState)
                callback?.onCompleted(effectiveFileName, verifyResult.actualSha256)
                true
            } else {
                currentState = TransferEngineState.FAILED
                callback?.onStateChanged(currentState)
                callback?.onError(
                    ErrorCode.ERR_CHECKSUM_MISMATCH,
                    "Phía nhận báo sai lệch mã băm SHA-256 (Thực tế nhận: ${verifyResult.actualSha256})"
                )
                false
            }
        } finally {
            readerJob?.cancel()
            connection.close()
            activeConnection = null
            e2eManager.clear()
        }
    }

    /**
     * Tiếp nhận tệp tin qua Relay Server (Receiver Flow) với cơ chế tự động thử lại khi mất kết nối.
     */
    suspend fun receiveFileViaRelayWithRetry(
        relayWsUrl: String,
        session: TransferSession,
        targetFile: File,
        expectedSha256: String,
        callback: TransferProgressCallback? = null,
        peerValidator: ((ConnectRequestPayload) -> Boolean)? = null,
        sasVerifier: (suspend (String) -> Boolean)? = null,
        maxRetries: Int = AppConstants.Retry.MAX_RELAY_RETRIES,
        tempDirectory: File? = null
    ): File? {
        var attempt = 0
        val backoffDelays = AppConstants.Retry.BACKOFF_DELAYS_MS

        while (attempt <= maxRetries && !isCancelled.get()) {
            try {
                return receiveFileViaRelay(
                    relayWsUrl = relayWsUrl,
                    session = session,
                    targetFile = targetFile,
                    expectedSha256 = expectedSha256,
                    callback = callback,
                    peerValidator = peerValidator,
                    sasVerifier = sasVerifier,
                    tempDirectory = tempDirectory
                )
            } catch (e: Exception) {
                if (isCancelled.get()) return null
                val isBusy = e.message?.contains(ErrorCode.ERR_RELAY_CHANNEL_BUSY) == true ||
                        e.message?.contains("0x303") == true ||
                        e.message?.contains("đang bận", ignoreCase = true) == true
                if (isBusy) {
                    currentState = TransferEngineState.FAILED
                    callback?.onStateChanged(currentState)
                    callback?.onError(ErrorCode.ERR_RELAY_CHANNEL_BUSY, e.message ?: "Kênh chuyển tiếp Relay hiện đang bận.")
                    throw e
                }
                if (isNonRetryableSecurityRejection(e)) {
                    currentState = TransferEngineState.FAILED
                    callback?.onStateChanged(currentState)
                    throw e
                }
                attempt++
                if (attempt > maxRetries) {
                    currentState = TransferEngineState.FAILED
                    callback?.onError(ErrorCode.ERR_RELAY_UNAVAILABLE, "ERR_RELAY_UNAVAILABLE: Không thể nhận từ Relay sau $maxRetries lần thử lại")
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
        return null
    }

    /**
     * Tiếp nhận tệp tin qua Relay Server (Receiver Flow - Single Attempt).
     */
    suspend fun receiveFileViaRelay(
        relayWsUrl: String,
        session: TransferSession,
        targetFile: File,
        expectedSha256: String,
        callback: TransferProgressCallback? = null,
        peerValidator: ((ConnectRequestPayload) -> Boolean)? = null,
        sasVerifier: (suspend (String) -> Boolean)? = null,
        tempDirectory: File? = null
    ): File? = withContext(Dispatchers.IO) {
        isCancelled.set(false)
        isPaused.set(false)
        currentState = TransferEngineState.CONNECTING
        callback?.onStateChanged(currentState)

        val connection = RelayWebSocketConnection(okHttpClient)
        activeConnection = connection

        val effectiveTempDir = (tempDirectory ?: targetFile.parentFile)?.apply { mkdirs() }
        val partFileName = if (tempDirectory != null) {
            "${session.sessionId.take(8)}_${targetFile.name}.part"
        } else {
            "${targetFile.name}.part"
        }
        val partFile = File(effectiveTempDir, partFileName).also {
            activePartFile = it
        }

        var raf: RandomAccessFile? = null
        var fileChannel: FileChannel? = null
        val streamIdInt = 1

        try {
            connection.connect(relayWsUrl)

            // 1. Gửi bản tin ATTACH_STREAM với vai trò RECEIVER
            val attachReq = AttachStreamRequest(
                streamId = session.sessionId,
                role = "RECEIVER",
                authTicket = session.sessionToken
            )
            connection.sendText(attachReq.toJson())

            val attachRespStr = connection.receiveText()
            val attachResp = AttachStreamResponse.fromJson(attachRespStr)
            if (attachResp.isBusy) {
                val busyMsg = attachResp.message ?: "Kênh chuyển tiếp Relay đang bận phục vụ thiết bị khác (chế độ 1-1)."
                throw IOException("${ErrorCode.ERR_RELAY_CHANNEL_BUSY}: $busyMsg")
            }
            if (!attachResp.isSuccess) {
                throw IOException("Relay từ chối gắn kết nối: ${attachResp.message}")
            }

            currentState = TransferEngineState.HANDSHAKING
            callback?.onStateChanged(currentState)

            // 2. Trao đổi khóa phiên E2EE (Ephemeral ECDH)
            val localE2ePayload = e2eManager.initSession(session.sessionId)
            connection.sendText(localE2ePayload.toJson())

            val peerE2eJson = connection.receiveText()
            val peerE2ePayload = E2EKeyExchangePayload.fromJson(peerE2eJson)
            val sas = e2eManager.completeKeyExchange(peerE2ePayload)
            callback?.onSasGenerated(sas)

            // Chặn luồng chờ người nhận xác nhận khớp mã SAS 6 chữ số với màn hình người gửi
            var preReadPeerAuthBytes: ByteArray? = null
            if (sasVerifier != null) {
                currentState = TransferEngineState.WAITING_SAS_VERIFICATION
                callback?.onStateChanged(currentState)
                preReadPeerAuthBytes = awaitSasVerificationWithPeerMonitor(
                    connection = connection,
                    sas = sas,
                    sasVerifier = sasVerifier,
                    localAlertMessage = "Người nhận hủy phiên: Mã xác thực SAS không trùng khớp.",
                    localThrowMessage = "Mã xác thực SAS không trùng khớp. Phiên nhận đã bị hủy để phòng chống MitM.",
                    callback = callback,
                    streamIdInt = streamIdInt
                )
                currentState = TransferEngineState.HANDSHAKING
                callback?.onStateChanged(currentState)
            }

            // 3. Trao đổi xác thực hai chiều Handshake Auth
            val myManufacturer = try {
                android.os.Build.MANUFACTURER?.takeIf { it.isNotBlank() } ?: "Android"
            } catch (_: Throwable) {
                "Android"
            }
            val myModel = try {
                android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "Generic Device"
            } catch (_: Throwable) {
                "Generic Device"
            }

            val connectPayload = ConnectRequestPayload(
                sessionToken = session.sessionToken,
                deviceModel = myModel,
                deviceManufacturer = myManufacturer,
                deviceFingerprint = session.peerFingerprint.ifBlank { "receiver_fp" },
                clientNonce = System.currentTimeMillis().toString()
            )
            val authFrame = serializer.buildConnectRequestFrame(streamIdInt, connectPayload)
            connection.sendBinary(serializeFrame(authFrame))

            val peerAuthBytes = preReadPeerAuthBytes ?: connection.receiveBinary()
            val peerAuthFrame = parseFrame(peerAuthBytes)
            if (peerAuthFrame.msgType == ChunkFrame.TYPE_ERROR_ALERT) {
                val errPayload = ErrorAlertPayload.fromBytes(peerAuthFrame.payload)
                callback?.onError(errPayload.errorCode, errPayload.errorMessage)
                throw SecurityException("${errPayload.errorCode}: ${errPayload.errorMessage}")
            }
            val peerAuthPayload = ConnectRequestPayload.fromBytes(peerAuthFrame.payload)

            if (peerAuthPayload.sessionToken != session.sessionToken && peerValidator?.invoke(peerAuthPayload) != true) {
                if (session.sessionToken.isNotBlank() && peerAuthPayload.sessionToken != session.sessionToken) {
                    callback?.onError(ErrorCode.ERR_INVALID_CREDENTIAL, "Session token của bên gửi không khớp")
                    throw SecurityException("Bên gửi mang session token không hợp lệ")
                }
            }

            // 4. Nhận CONNECT_ACCEPTED (0x02) từ Sender (SDD Mục 6.2)
            val manifestBytes = connection.receiveBinary()
            val manifestFrame = parseFrame(manifestBytes)
            if (manifestFrame.msgType == ChunkFrame.TYPE_ERROR_ALERT) {
                val errPayload = ErrorAlertPayload.fromBytes(manifestFrame.payload)
                callback?.onError(errPayload.errorCode, errPayload.errorMessage)
                throw SecurityException("${errPayload.errorCode}: ${errPayload.errorMessage}")
            }
            if (manifestFrame.msgType != ChunkFrame.TYPE_CONNECT_ACCEPTED) {
                throw IOException("Khung tin mong đợi CONNECT_ACCEPTED (0x02), nhận được: ${manifestFrame.msgType}")
            }
            val accepted = ConnectAcceptedPayload.fromBytes(manifestFrame.payload)
            if (!accepted.isApproved) {
                throw SecurityException("Bên gửi đã từ chối kết nối")
            }
            val totalFileSize = accepted.manifest.firstOrNull()?.fileSize?.takeIf { it > 0 } ?: session.totalBytes

            // Kiểm tra mốc Resume từ tệp tạm .part hiện có và checkpoint DB
            val dbOffset = sessionDao?.getSessionById(session.sessionId)?.confirmedOffset ?: 0L
            val startOffset = if (partFile.exists() && partFile.length() < totalFileSize) {
                if (dbOffset > 0 && dbOffset <= partFile.length()) dbOffset else partFile.length()
            } else {
                if (partFile.exists() && partFile.length() >= totalFileSize) {
                    partFile.delete()
                }
                0L
            }

            // Phản hồi REQUEST_STREAM (0x03) về cho Sender mang startOffset
            val streamReq = RequestStreamPayload(
                sessionId = session.sessionId,
                startOffset = startOffset
            )
            val responseFrame = serializer.buildRequestStreamFrame(streamIdInt, streamReq)
            connection.sendBinary(serializeFrame(responseFrame))

            // 5. Chuẩn bị file `.part` và vị trí ghi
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
            var totalBytesReceived = startOffset
            var expectedChunkSeq = (startOffset / bufferPool.bufferSize).toInt()
            val totalBytes = totalFileSize
            val startTime = System.currentTimeMillis()
            var connectionFailed = false
            var connectionError: Exception? = null

            // 6. Nhận các khối dữ liệu DATA_CHUNK
            while (totalBytesReceived < totalBytes && !isCancelled.get()) {
                val frameBytes = try {
                    connection.receiveBinary()
                } catch (e: Exception) {
                    connectionFailed = true
                    connectionError = e
                    break
                }

                val frame = parseFrame(frameBytes)
                when (frame.msgType) {
                    ChunkFrame.TYPE_ERROR_ALERT -> {
                        val errPayload = ErrorAlertPayload.fromBytes(frame.payload)
                        callback?.onError(errPayload.errorCode, errPayload.errorMessage)
                        throw SecurityException("${errPayload.errorCode}: ${errPayload.errorMessage}")
                    }
                    ChunkFrame.TYPE_CONTROL_SIGNAL -> {
                        val sig = ControlSignalPayload.fromBytes(frame.payload)
                        if (sig.command == ControlSignalPayload.CMD_CANCEL) {
                            isCancelled.set(true)
                            break
                        }
                        continue
                    }
                    ChunkFrame.TYPE_DATA_CHUNK -> {}
                    else -> continue
                }

                val dataChunk = DataChunkPayload.fromBytes(frame.payload)
                if (dataChunk.chunkSeq != expectedChunkSeq) {
                    SafeLogger.e("RelayClientEngine", "CẢNH BÁO AN NINH: Sai thứ tự chunk Relay (nhận #${dataChunk.chunkSeq}, kỳ vọng #$expectedChunkSeq)")
                    checkpointTracker.flushFinal(openChannel)
                    SafeFileDeleter.closeAndWipe(partFile, openChannel, openRaf)
                    fileChannel = null
                    raf = null
                    currentState = TransferEngineState.FAILED
                    callback?.onStateChanged(currentState)
                    callback?.onError(
                        ErrorCode.ERR_CRYPTO_TAMPERED,
                        "Phát hiện chèn hoặc hoán đổi gói tin trên kênh Relay"
                    )
                    throw SecurityException("${ErrorCode.ERR_CRYPTO_TAMPERED}: Chunk sequence mismatch on Relay")
                }
                expectedChunkSeq++

                // Giải mã E2EE cho payload với 3-tier error handling (Phát hiện giả mạo/can thiệp dữ liệu)
                val decryptedChunk = try {
                    e2eManager.decryptChunk(
                        chunkIndex = dataChunk.chunkSeq.toLong(),
                        encryptedPacket = dataChunk.chunkData
                    )
                } catch (e: AEADBadTagException) {
                    SafeLogger.e("RelayClientEngine", "CẢNH BÁO AN NINH: Phát hiện can thiệp dữ liệu trái phép (Sai AEAD Tag) tại chunk #${dataChunk.chunkSeq}")
                    checkpointTracker.flushFinal(openChannel)
                    SafeFileDeleter.closeAndWipe(partFile, openChannel, openRaf)
                    fileChannel = null
                    raf = null
                    currentState = TransferEngineState.FAILED
                    callback?.onStateChanged(currentState)
                    callback?.onError(
                        ErrorCode.ERR_CRYPTO_TAMPERED,
                        "Phát hiện can thiệp dữ liệu trái phép trên đường truyền (Sai xác thực AEAD Tag tại chunk #${dataChunk.chunkSeq})"
                    )
                    throw SecurityException("Phát hiện tấn công can thiệp dữ liệu mã hóa (AEAD Tag verification failed)")
                } catch (e: IllegalArgumentException) {
                    SafeLogger.e("RelayClientEngine", "Lỗi gói tin mã hóa sai định dạng tại chunk #${dataChunk.chunkSeq}: ${e.message}")
                    checkpointTracker.flushFinal(openChannel)
                    SafeFileDeleter.closeAndWipe(partFile, openChannel, openRaf)
                    fileChannel = null
                    raf = null
                    currentState = TransferEngineState.FAILED
                    callback?.onStateChanged(currentState)
                    callback?.onError(
                        ErrorCode.ERR_CRYPTO_MALFORMED,
                        "Gói tin mã hóa bị sai cấu trúc hoặc cắt cụt tại chunk #${dataChunk.chunkSeq}"
                    )
                    throw e
                }

                openChannel.write(ByteBuffer.wrap(decryptedChunk))
                totalBytesReceived += decryptedChunk.size

                val ackOffset = checkpointTracker.recordBytesWritten(openChannel, decryptedChunk.size)
                if (ackOffset != null) {
                    val ackFrame = serializer.buildChunkAckFrame(
                        streamIdInt,
                        ChunkAckPayload(confirmedOffset = ackOffset)
                    )
                    connection.sendBinary(serializeFrame(ackFrame))
                }

                val elapsed = maxOf(1L, System.currentTimeMillis() - startTime)
                val speed = (totalBytesReceived - startOffset) * 1000L / elapsed
                callback?.onProgress(totalBytesReceived, totalBytes, speed)
            }

            if (isCancelled.get()) {
                SafeFileDeleter.closeAndWipe(partFile, openChannel, openRaf)
                fileChannel = null
                raf = null
                currentState = TransferEngineState.CANCELLED
                callback?.onStateChanged(currentState)
                return@withContext null
            }

            // Xử lý khi bị mất kết nối tới Relay Server giữa chừng (Bảo toàn tệp .part để Resume)
            if (connectionFailed || totalBytesReceived < totalBytes) {
                checkpointTracker.flushFinal(openChannel)
                currentState = TransferEngineState.FAILED
                callback?.onStateChanged(currentState)
                callback?.onError(
                    ErrorCode.ERR_RELAY_UNAVAILABLE,
                    "Mất kết nối tới Relay Server khi đang truyền dữ liệu ($totalBytesReceived / $totalBytes bytes)"
                )
                throw (connectionError ?: IOException("Mất kết nối với máy chủ chuyển tiếp Relay"))
            }

            // 7. Flush dữ liệu cuối cùng và thẩm định SHA-256 (chỉ khi đã nhận đủ 100% dữ liệu)
            checkpointTracker.flushFinal(openChannel)
            openChannel.close()
            fileChannel = null
            openRaf.close()
            raf = null

            currentState = TransferEngineState.VERIFYING
            callback?.onStateChanged(currentState)
            val actualSha256 = Sha256StreamCalculator.calculateFileSha256(partFile)

            val manifestExpectedSha = accepted.manifest.firstOrNull()?.sha256 ?: ""
            val targetExpectedSha = if (expectedSha256.isNotBlank()) {
                expectedSha256
            } else {
                manifestExpectedSha
            }

            val isMatch = targetExpectedSha.isNotBlank() && actualSha256.equals(targetExpectedSha, ignoreCase = true)
            val verifyPayload = VerifyResultPayload(
                sessionId = session.sessionId,
                status = if (isMatch) VerifyResultPayload.STATUS_SUCCESS else VerifyResultPayload.STATUS_CHECKSUM_FAILED,
                actualSha256 = actualSha256
            )
            val verifyFrame = serializer.buildVerifyResultFrame(streamIdInt, verifyPayload)
            connection.sendBinary(serializeFrame(verifyFrame))
            delay(AppConstants.Timeout.VERIFY_FLUSH_DELAY_MS) // Đảm bảo frame VERIFY_RESULT được truyền đi qua mạng trước khi đóng kết nối

            if (isMatch) {
                val manifestFileName = accepted.manifest.firstOrNull()?.relativePath ?: ""
                val finalTargetFile = if (targetFile.name.startsWith(AppConstants.StorageDirectory.FILE_PREFIX) && manifestFileName.isNotBlank() && manifestFileName != targetFile.name) {
                    File(targetFile.parentFile, FilenameSanitizer.sanitize(manifestFileName))
                } else {
                    targetFile
                }
                if (finalTargetFile.exists()) {
                    finalTargetFile.delete()
                }
                val renamed = partFile.renameTo(finalTargetFile)
                if (!renamed) {
                    partFile.inputStream().use { input ->
                        finalTargetFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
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
            activePartFile = null
            try { fileChannel?.close() } catch (_: Exception) {}
            try { raf?.close() } catch (_: Exception) {}
            connection.close()
            activeConnection = null
            e2eManager.clear()
        }
    }
}
