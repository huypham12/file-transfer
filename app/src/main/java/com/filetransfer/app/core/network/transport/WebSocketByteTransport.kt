package com.filetransfer.app.core.network.transport

import com.filetransfer.app.core.constant.AppConstants
import okhttp3.WebSocket
import okio.ByteString.Companion.toByteString
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Vận chuyển gói byte nhị phân (TLS records) qua kết nối OkHttp WebSocket Relay.
 * Tích hợp kiểm soát backpressure `queueSize()` để chống tràn bộ nhớ RAM trên các tệp lớn.
 */
class WebSocketByteTransport(
    private val webSocket: WebSocket,
    private val readTimeoutMs: Long = AppConstants.Timeout.WS_STREAM_TIMEOUT_MS
) : IByteFrameTransport {

    companion object {
        private const val MAX_WS_OUTBOUND_QUEUE_BYTES = AppConstants.FlowControl.MAX_INFLIGHT_BYTES
        private const val BACKPRESSURE_SLEEP_MS = AppConstants.Timeout.BACKPRESSURE_POLL_INTERVAL_MS
        private val EOF_SENTINEL = ByteArray(0)
    }

    private val incomingQueue = LinkedBlockingQueue<ByteArray>()
    private val closed = AtomicBoolean(false)
    @Volatile
    private var failureCause: Throwable? = null

    /** Được gọi từ WebSocketListener.onMessage(webSocket, bytes) khi nhận khung nhị phân từ Relay. */
    fun onBinaryMessage(bytes: ByteArray) {
        if (!closed.get() && bytes.isNotEmpty()) {
            incomingQueue.offer(bytes)
        }
    }

    /** Được gọi khi WebSocket đóng hoặc gặp lỗi mạng. */
    fun onClosedOrFailed(cause: Throwable? = null) {
        if (cause != null && failureCause == null) {
            failureCause = cause
        }
        if (closed.compareAndSet(false, true)) {
            incomingQueue.offer(EOF_SENTINEL)
        }
    }

    override fun sendPacket(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        if (closed.get()) {
            throw IOException("WebSocket Relay đã đóng", failureCause)
        }
        // Backpressure tránh OkHttp tích lũy quá nhiều byte trong RAM
        var waitedMs = 0L
        while (webSocket.queueSize() > MAX_WS_OUTBOUND_QUEUE_BYTES && !closed.get()) {
            if (waitedMs >= readTimeoutMs) {
                throw SocketTimeoutException("Hàng đợi gửi WebSocket Relay bị nghẽn quá ${readTimeoutMs}ms")
            }
            Thread.sleep(BACKPRESSURE_SLEEP_MS)
            waitedMs += BACKPRESSURE_SLEEP_MS
        }
        if (closed.get() || !webSocket.send(bytes.toByteString())) {
            throw IOException("Không thể gửi gói nhị phân qua WebSocket Relay", failureCause)
        }
    }

    override fun receivePacket(): ByteArray {
        val packet = incomingQueue.poll(readTimeoutMs, TimeUnit.MILLISECONDS)
            ?: throw SocketTimeoutException("Hết thời gian chờ gói dữ liệu từ WebSocket Relay (${readTimeoutMs}ms)")
        if (packet === EOF_SENTINEL || packet.isEmpty()) {
            val cause = failureCause
            if (cause != null) {
                throw IOException("Kết nối WebSocket Relay bị ngắt: ${cause.message}", cause)
            }
            throw EOFException("Kết nối WebSocket Relay đã đóng")
        }
        return packet
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            incomingQueue.offer(EOF_SENTINEL)
        }
        runCatching { webSocket.close(1000, "TLS channel closed") }
    }
}
