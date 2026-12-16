package com.filetransfer.app.core.network.relay

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.network.transport.IByteFrameTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lớp bao đóng kết nối WebSocket OkHttp hỗ trợ truyền nhận bất đồng bộ theo luồng Coroutines.
 */
class RelayWebSocketConnection(
    private val client: OkHttpClient = defaultClient
) : Closeable {

    private var webSocket: WebSocket? = null
    private val isConnected = AtomicBoolean(false)
    private val isClosed = AtomicBoolean(false)

    private val connectDeferred = CompletableDeferred<Unit>()
    private val closeDeferred = CompletableDeferred<Throwable?>()
    private val textChannel = Channel<String>(Channel.UNLIMITED)
    private val binaryChannel = Channel<ByteArray>(Channel.UNLIMITED)

    @Volatile
    private var activeTransportReadTimeoutMs: Long = AppConstants.Timeout.WS_STREAM_TIMEOUT_MS

    fun setTransportReadTimeout(timeoutMs: Long) {
        activeTransportReadTimeoutMs = timeoutMs.coerceAtLeast(1000L)
    }

    internal fun getTransportReadTimeout(): Long = activeTransportReadTimeoutMs

    /**
     * Mở kết nối WebSocket tới [wsUrl].
     *
     * @param wsUrl Đường dẫn WebSocket (ws:// hoặc wss://)
     * @param timeoutMs Thời gian chờ tối đa để thiết lập kết nối (mặc định 15s)
     */
    suspend fun connect(wsUrl: String, timeoutMs: Long = AppConstants.Timeout.SOCKET_CONNECT_TIMEOUT_MS.toLong()) {
        val request = Request.Builder().url(wsUrl).build()

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isConnected.set(true)
                if (!connectDeferred.isCompleted) {
                    connectDeferred.complete(Unit)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                textChannel.trySend(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                binaryChannel.trySend(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                markClosed(null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!connectDeferred.isCompleted) {
                    connectDeferred.completeExceptionally(IOException("Kết nối WebSocket thất bại: ${t.message}", t))
                }
                textChannel.close(t)
                binaryChannel.close(t)
                markClosed(t)
            }
        }

        this.webSocket = client.newWebSocket(request, listener)

        withTimeout(timeoutMs) {
            connectDeferred.await()
        }
    }

    /**
     * Gửi tin nhắn văn bản (JSON).
     */
    fun sendText(text: String): Boolean {
        checkConnected()
        return webSocket?.send(text) ?: false
    }

    /**
     * Gửi tin nhắn nhị phân (Binary Frame).
     */
    fun sendBinary(data: ByteArray, offset: Int = 0, byteCount: Int = data.size): Boolean {
        checkConnected()
        val byteString = data.toByteString(offset, byteCount)
        return webSocket?.send(byteString) ?: false
    }

    /**
     * Đọc tin nhắn văn bản tiếp theo với thời gian chờ [timeoutMs].
     */
    suspend fun receiveText(timeoutMs: Long = AppConstants.Timeout.WS_STREAM_TIMEOUT_MS): String {
        return withTimeout(timeoutMs) {
            textChannel.receive()
        }
    }

    /**
     * Đọc tin nhắn nhị phân tiếp theo với thời gian chờ [timeoutMs].
     */
    suspend fun receiveBinary(timeoutMs: Long = AppConstants.Timeout.WS_STREAM_TIMEOUT_MS): ByteArray {
        return withTimeout(timeoutMs) {
            binaryChannel.receive()
        }
    }

    /**
     * Tạm dừng cho đến khi kết nối WebSocket đóng (trả về null nếu đóng bình thường, hoặc Throwable nếu lỗi).
     */
    suspend fun awaitClosed(): Throwable? {
        return closeDeferred.await()
    }

    /**
     * Trả về adapter [IByteFrameTransport] nối trực tiếp luồng binary WebSocket vào [com.filetransfer.app.core.network.tls.TlsSecureChannel]
     * sau khi đã hoàn tất bản tin JSON `ATTACH_STREAM` với Go Relay.
     */
    fun asByteFrameTransport(readTimeoutMs: Long = AppConstants.Timeout.WS_STREAM_TIMEOUT_MS): IByteFrameTransport {
        activeTransportReadTimeoutMs = readTimeoutMs.coerceAtLeast(1000L)
        return object : IByteFrameTransport {
            private val maxQueueBytes = 4L * 1024L * 1024L

            override fun sendPacket(bytes: ByteArray) {
                if (bytes.isEmpty()) return
                val ws = webSocket ?: throw IOException("Kết nối WebSocket chưa sẵn sàng")
                val writeWaitLimitMs = activeTransportReadTimeoutMs.coerceAtLeast(AppConstants.Timeout.SOCKET_READ_TIMEOUT_MS.toLong())
                var waitedMs = 0L
                while (ws.queueSize() > maxQueueBytes && isOpen()) {
                    if (waitedMs >= writeWaitLimitMs) {
                        throw SocketTimeoutException("Hàng đợi gửi WebSocket Relay bị nghẽn quá ${writeWaitLimitMs}ms")
                    }
                    Thread.sleep(10L)
                    waitedMs += 10L
                }
                if (!sendBinary(bytes)) {
                    throw IOException("Không thể gửi bản ghi TLS qua WebSocket Relay")
                }
            }

            override fun receivePacket(): ByteArray {
                val effectiveTimeoutMs = activeTransportReadTimeoutMs
                return try {
                    runBlocking { receiveBinary(effectiveTimeoutMs) }
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    throw SocketTimeoutException("Hết thời gian chờ gói TLS từ WebSocket Relay (${effectiveTimeoutMs}ms)")
                } catch (e: kotlinx.coroutines.channels.ClosedReceiveChannelException) {
                    throw EOFException("Kết nối WebSocket Relay đã đóng")
                } catch (e: IOException) {
                    throw e
                } catch (e: Throwable) {
                    throw IOException("Lỗi đọc gói TLS từ WebSocket Relay: ${e.message}", e)
                }
            }

            override fun close() {
                this@RelayWebSocketConnection.close(1000, "TLS channel closed")
            }
        }
    }

    /**
     * Kiểm tra trạng thái kết nối đang mở.
     */
    fun isOpen(): Boolean {
        return isConnected.get() && !isClosed.get()
    }

    private fun checkConnected() {
        if (!isOpen()) {
            throw IOException("Kết nối WebSocket chưa sẵn sàng hoặc đã bị đóng")
        }
    }

    private fun markClosed(cause: Throwable? = null) {
        isConnected.set(false)
        isClosed.set(true)
        if (!closeDeferred.isCompleted) {
            closeDeferred.complete(cause)
        }
        textChannel.close()
        binaryChannel.close()
    }

    fun abort(cause: Throwable? = null) {
        if (isClosed.compareAndSet(false, true)) {
            isConnected.set(false)
            if (!closeDeferred.isCompleted) {
                closeDeferred.complete(cause)
            }
            try {
                webSocket?.cancel()
            } catch (_: Exception) {}
            textChannel.close(cause)
            binaryChannel.close(cause)
        }
    }

    fun close(code: Int, reason: String) {
        if (isClosed.compareAndSet(false, true)) {
            isConnected.set(false)
            if (!closeDeferred.isCompleted) {
                closeDeferred.complete(null)
            }
            try {
                if (code == 1001) {
                    webSocket?.cancel()
                } else {
                    webSocket?.close(code, reason)
                }
            } catch (_: Exception) {}
            textChannel.close()
            binaryChannel.close()
        }
    }

    override fun close() {
        close(1000, "Bình thường")
    }

    companion object {
        val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .pingInterval(AppConstants.Timeout.OKHTTP_PING_INTERVAL_SEC, TimeUnit.SECONDS)
                .readTimeout(AppConstants.Timeout.OKHTTP_TIMEOUT_SEC, TimeUnit.SECONDS)
                .writeTimeout(AppConstants.Timeout.OKHTTP_TIMEOUT_SEC, TimeUnit.SECONDS)
                .connectTimeout(AppConstants.Timeout.SOCKET_CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
                .build()
        }
    }
}
