package com.filetransfer.app.core.network.tls

import com.filetransfer.app.core.network.transport.IByteFrameTransport
import com.filetransfer.app.core.protocol.BinaryFrameParser
import com.filetransfer.app.core.protocol.ChunkFrame
import com.filetransfer.app.core.protocol.FrameCorruptedException
import com.filetransfer.app.core.protocol.FrameSerializer
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.security.SessionSecretDeriver
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLException
import kotlin.concurrent.withLock

/**
 * Kênh truyền tải bảo mật thống nhất chuẩn TLS mTLS (`T1`) chạy đồng nhất trên cả TCP LAN và WebSocket Relay.
 *
 * Đặc tính bảo mật (100% do nền tảng TLS BoringSSL/Conscrypt/JSSE đảm nhiệm — 0% mật mã tự chế):
 * - Bắt tay ECDHE Forward Secrecy + mTLS (`needClientAuth = true`) + QR Certificate Pinning (`fp`).
 * - Trích xuất dấu vân tay thiết bị ngang hàng trực tiếp từ chứng chỉ đã xác thực TLS (`peerFingerprintHex`).
 * - Mọi khung tin [ChunkFrame] (`0x01..0x09`) đều đi qua TLS Record Layer (tự cắt record ~16KB, AEAD, chống replay/reordering).
 * - Đồng bộ luồng gửi qua `writeLock` và luồng nhận qua `readLock` chống tranh chấp đồng thời giữa dữ liệu và lệnh điều khiển.
 * - Fail-closed tuyệt đối: mọi [SSLException] lập tức đóng kênh và ném lỗi bảo mật chuẩn.
 */
class TlsSecureChannel private constructor(
    private val transport: IByteFrameTransport,
    private val engine: SSLEngine,
    private val isServer: Boolean
) : AutoCloseable {

    private val writeLock = ReentrantLock()
    private val readLock = ReentrantLock()
    private val serializer = FrameSerializer()

    @Volatile
    private var closed = false
    val isClosed: Boolean get() = closed

    // Bộ đệm giải mã luồng mạng vào và luồng ứng dụng đã giải mã (chỉ truy cập dưới readLock / handshake)
    private var netInBuf: ByteBuffer = ByteBuffer.allocate(engine.session.packetBufferSize.coerceAtLeast(32 * 1024))
    private var appInBuf: ByteBuffer = ByteBuffer.allocate(engine.session.applicationBufferSize.coerceAtLeast(32 * 1024))
    private var netOutBuf: ByteBuffer = ByteBuffer.allocate(engine.session.packetBufferSize.coerceAtLeast(32 * 1024))
    private val pendingPlaintext = ByteArrayOutputStream()
    private var pendingOffset = 0
    private var pendingBytes = ByteArray(0)

    /** Dấu vân tay SHA-256 (64 ký tự hex thường) của chứng chỉ X.509 đối phương đã xác thực bởi TLS mTLS. */
    var peerFingerprintHex: String = ""
        private set

    var peerCertificate: X509Certificate? = null
        private set

    val negotiatedProtocol: String get() = engine.session.protocol ?: ""
    val negotiatedCipherSuite: String get() = engine.session.cipherSuite ?: ""

    init {
        netInBuf.flip() // Trạng thái rỗng sẵn sàng đọc
    }

    /**
     * Thực hiện bắt tay TLS mTLS đầy đủ. Fail-closed với [DomainError.InvalidCredential] (`0x101`)
     * nếu chứng chỉ không khớp fingerprint đã ghim hoặc xác thực mTLS thất bại.
     */
    @Throws(IOException::class)
    fun performHandshake() {
        try {
            engine.beginHandshake()
            var status = engine.handshakeStatus
            val emptyApp = ByteBuffer.allocate(0)

            while (status != SSLEngineResult.HandshakeStatus.FINISHED &&
                status != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
            ) {
                when (status) {
                    SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                        runDelegatedTasks()
                        status = engine.handshakeStatus
                    }
                    SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                        netOutBuf.clear()
                        val res = engine.wrap(emptyApp, netOutBuf)
                        when (res.status) {
                            SSLEngineResult.Status.OK -> {
                                flushNetOutBuf()
                                status = res.handshakeStatus
                            }
                            SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                                netOutBuf = ByteBuffer.allocate(engine.session.packetBufferSize.coerceAtLeast(netOutBuf.capacity() * 2))
                            }
                            SSLEngineResult.Status.CLOSED -> {
                                flushNetOutBuf()
                                throw SSLException("TLS engine đóng trước khi hoàn tất bắt tay")
                            }
                            else -> throw SSLException("Trạng thái wrap không mong đợi: ${res.status}")
                        }
                    }
                    SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                        status = unwrapStepDuringHandshake()
                    }
                    else -> break
                }
            }

            // Trích xuất chứng chỉ ngang hàng đã được TLS mTLS xác thực mật mã
            val peerCerts = engine.session.peerCertificates
            val leaf = peerCerts.firstOrNull() as? X509Certificate
                ?: throw SSLException("Không tìm thấy chứng chỉ X.509 ngang hàng sau bắt tay mTLS")
            peerCertificate = leaf
            peerFingerprintHex = SessionSecretDeriver.sha256LowerHex(leaf.encoded)
        } catch (e: SSLException) {
            close()
            throw IOException("${DomainError.InvalidCredential.code}: Xác thực TLS mTLS thất bại: ${e.message}", DomainError.InvalidCredential)
        } catch (e: IOException) {
            close()
            throw e
        } catch (e: Throwable) {
            close()
            throw IOException("${DomainError.InvalidCredential.code}: Lỗi bắt tay TLS mTLS: ${e.message}", e)
        }
    }

    /**
     * Gửi một [ChunkFrame] qua TLS Record Layer (an toàn đa luồng bằng `writeLock`).
     */
    @Throws(IOException::class)
    fun sendFrame(frame: ChunkFrame) {
        val rawFrameBytes = serializer.serialize(frame)
        sendRawApplicationBytes(rawFrameBytes)
    }

    /**
     * Gửi mảng byte ứng dụng thô qua TLS Record Layer (tự chia mảnh theo `applicationBufferSize`).
     */
    @Throws(IOException::class)
    fun sendRawApplicationBytes(data: ByteArray) {
        if (data.isEmpty()) return
        writeLock.withLock {
            sendRawApplicationBytesLocked(data)
        }
    }

    private fun sendRawApplicationBytesLocked(data: ByteArray) {
        if (closed) throw IOException("Kênh TLS đã đóng")
        try {
            val src = ByteBuffer.wrap(data)
            while (src.hasRemaining()) {
                netOutBuf.clear()
                val res = engine.wrap(src, netOutBuf)
                when (res.status) {
                    SSLEngineResult.Status.OK -> {
                        flushNetOutBuf()
                    }
                    SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                        netOutBuf = ByteBuffer.allocate(engine.session.packetBufferSize.coerceAtLeast(netOutBuf.capacity() * 2))
                    }
                    SSLEngineResult.Status.CLOSED -> {
                        flushNetOutBuf()
                        throw EOFException("Kênh TLS đã đóng khi đang gửi dữ liệu")
                    }
                    else -> throw SSLException("Lỗi wrap TLS: ${res.status}")
                }
                if (res.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                    runDelegatedTasks()
                }
            }
        } catch (e: SSLException) {
            close()
            throw IOException("${DomainError.CryptoTampered.code}: Lỗi mã hóa TLS Record: ${e.message}", DomainError.CryptoTampered)
        }
    }

    /**
     * Gửi khung tin điều khiển (vd: CMD_REVOKE / CMD_CANCEL) có giới hạn thời gian chờ khóa ghi
     * rồi lập tức đóng kênh TLS. Nếu luồng truyền dữ liệu đang kẹt giữ `writeLock`, vẫn cưỡng chế đóng
     * transport ngay sau [lockTimeoutMs] để chống deadlock/treo luồng.
     */
    fun sendControlFrameBestEffortAndClose(frame: ChunkFrame, lockTimeoutMs: Long = 250L) {
        if (closed) {
            runCatching { transport.close() }
            return
        }
        val acquired = runCatching {
            writeLock.tryLock(lockTimeoutMs, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (acquired) {
            try {
                if (!closed) {
                    val raw = serializer.serialize(frame)
                    runCatching { sendRawApplicationBytesLocked(raw) }
                }
                closed = true
                runCatching {
                    engine.closeOutbound()
                    netOutBuf.clear()
                    val res = engine.wrap(ByteBuffer.allocate(0), netOutBuf)
                    if (res.bytesProduced() > 0) {
                        flushNetOutBuf()
                    }
                }
            } finally {
                writeLock.unlock()
            }
        } else {
            closed = true
            runCatching { engine.closeOutbound() }
        }
        runCatching { transport.close() }
    }

    /**
     * Nhận và giải mã một [ChunkFrame] hoàn chỉnh từ TLS Record Layer (an toàn luồng qua `readLock`).
     */
    @Throws(IOException::class, FrameCorruptedException::class)
    fun receiveFrame(): ChunkFrame {
        readLock.withLock {
            if (closed) throw EOFException("Kênh TLS đã đóng")
            val header = readExactPlaintextBytes(ChunkFrame.HEADER_SIZE)
            if (header[0] != ChunkFrame.MAGIC_BYTE_0 || header[1] != ChunkFrame.MAGIC_BYTE_1) {
                close()
                throw FrameCorruptedException("Sai Magic Bytes bên trong luồng TLS")
            }
            val msgType = header[2]
            if (!ChunkFrame.isValidType(msgType)) {
                close()
                throw FrameCorruptedException("Loại khung tin không hợp lệ bên trong luồng TLS: 0x%02X".format(msgType))
            }
            val bb = ByteBuffer.wrap(header, 3, 8).order(java.nio.ByteOrder.BIG_ENDIAN)
            val streamId = bb.int
            val payloadLen = bb.int
            if (payloadLen < 0 || payloadLen > ChunkFrame.MAX_PAYLOAD_SIZE) {
                close()
                throw FrameCorruptedException("Độ dài payload không hợp lệ bên trong luồng TLS: $payloadLen")
            }
            val body = if (payloadLen > 0) readExactPlaintextBytes(payloadLen) else ByteArray(0)
            return ChunkFrame(msgType = msgType, streamId = streamId, payload = body)
        }
    }

    private fun readExactPlaintextBytes(count: Int): ByteArray {
        val out = ByteArray(count)
        var filled = 0
        while (filled < count) {
            val avail = pendingBytes.size - pendingOffset
            if (avail > 0) {
                val toCopy = minOf(avail, count - filled)
                pendingBytes.copyInto(out, filled, pendingOffset, pendingOffset + toCopy)
                pendingOffset += toCopy
                filled += toCopy
                if (pendingOffset == pendingBytes.size) {
                    pendingBytes = ByteArray(0)
                    pendingOffset = 0
                }
            } else {
                pumpNextApplicationRecord()
            }
        }
        return out
    }

    private fun pumpNextApplicationRecord() {
        try {
            pendingPlaintext.reset()
            while (pendingPlaintext.size() == 0) {
                if (!netInBuf.hasRemaining()) {
                    readMoreNetBytes()
                }
                appInBuf.clear()
                val res = engine.unwrap(netInBuf, appInBuf)
                when (res.status) {
                    SSLEngineResult.Status.OK -> {
                        appInBuf.flip()
                        if (appInBuf.hasRemaining()) {
                            val chunk = ByteArray(appInBuf.remaining())
                            appInBuf.get(chunk)
                            pendingPlaintext.write(chunk)
                        }
                        // Xử lý bản tin TLS 1.3 post-handshake (vd: NewSessionTicket / KeyUpdate)
                        handlePostHandshakeIfNeeded(res.handshakeStatus)
                    }
                    SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                        readMoreNetBytes()
                    }
                    SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                        appInBuf = ByteBuffer.allocate(engine.session.applicationBufferSize.coerceAtLeast(appInBuf.capacity() * 2))
                    }
                    SSLEngineResult.Status.CLOSED -> {
                        throw EOFException("Đối phương đã đóng phiên TLS (close_notify)")
                    }
                }
            }
            pendingBytes = pendingPlaintext.toByteArray()
            pendingOffset = 0
        } catch (e: SSLException) {
            close()
            throw IOException("${DomainError.CryptoTampered.code}: Xác thực toàn vẹn bản ghi TLS thất bại: ${e.message}", DomainError.CryptoTampered)
        }
    }

    private fun handlePostHandshakeIfNeeded(initialStatus: SSLEngineResult.HandshakeStatus) {
        var status = initialStatus
        while (status == SSLEngineResult.HandshakeStatus.NEED_TASK ||
            status == SSLEngineResult.HandshakeStatus.NEED_WRAP
        ) {
            when (status) {
                SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                    runDelegatedTasks()
                    status = engine.handshakeStatus
                }
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    writeLock.withLock {
                        netOutBuf.clear()
                        val res = engine.wrap(ByteBuffer.allocate(0), netOutBuf)
                        if (res.status == SSLEngineResult.Status.OK) {
                            flushNetOutBuf()
                        }
                        status = res.handshakeStatus
                    }
                }
                else -> break
            }
        }
    }

    private fun unwrapStepDuringHandshake(): SSLEngineResult.HandshakeStatus {
        while (true) {
            if (!netInBuf.hasRemaining()) {
                readMoreNetBytes()
            }
            appInBuf.clear()
            val res = engine.unwrap(netInBuf, appInBuf)
            when (res.status) {
                SSLEngineResult.Status.OK -> {
                    appInBuf.flip()
                    if (appInBuf.hasRemaining()) {
                        val extra = ByteArray(appInBuf.remaining())
                        appInBuf.get(extra)
                        appendPendingPlaintext(extra)
                    }
                    return res.handshakeStatus
                }
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                    readMoreNetBytes()
                }
                SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                    appInBuf = ByteBuffer.allocate(engine.session.applicationBufferSize.coerceAtLeast(appInBuf.capacity() * 2))
                }
                SSLEngineResult.Status.CLOSED -> {
                    throw SSLException("Đối phương đóng kết nối TLS trong lúc bắt tay")
                }
            }
        }
    }

    private fun appendPendingPlaintext(extra: ByteArray) {
        if (extra.isEmpty()) return
        val remaining = pendingBytes.size - pendingOffset
        val combined = ByteArray(remaining + extra.size)
        if (remaining > 0) {
            pendingBytes.copyInto(combined, 0, pendingOffset, pendingBytes.size)
        }
        extra.copyInto(combined, remaining)
        pendingBytes = combined
        pendingOffset = 0
    }

    private fun readMoreNetBytes() {
        val packet = transport.receivePacket()
        netInBuf.compact()
        if (netInBuf.remaining() < packet.size) {
            val currentPos = netInBuf.position()
            val expanded = ByteBuffer.allocate((currentPos + packet.size).coerceAtLeast(netInBuf.capacity() * 2))
            netInBuf.flip()
            expanded.put(netInBuf)
            netInBuf = expanded
        }
        netInBuf.put(packet)
        netInBuf.flip()
    }

    private fun flushNetOutBuf() {
        netOutBuf.flip()
        if (netOutBuf.hasRemaining()) {
            val outBytes = ByteArray(netOutBuf.remaining())
            netOutBuf.get(outBytes)
            transport.sendPacket(outBytes)
        }
        netOutBuf.clear()
    }

    private fun runDelegatedTasks() {
        var task = engine.delegatedTask
        while (task != null) {
            task.run()
            task = engine.delegatedTask
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching {
            engine.closeOutbound()
            if (writeLock.tryLock()) {
                try {
                    netOutBuf.clear()
                    val res = engine.wrap(ByteBuffer.allocate(0), netOutBuf)
                    if (res.bytesProduced() > 0) {
                        flushNetOutBuf()
                    }
                } finally {
                    writeLock.unlock()
                }
            }
        }
        runCatching { transport.close() }
    }

    companion object {
        fun openAsServer(
            transport: IByteFrameTransport,
            serverSslContext: SSLContext
        ): TlsSecureChannel {
            val engine = serverSslContext.createSSLEngine()
            TlsContextFactory.configureMtlsEngine(engine, isServer = true)
            return TlsSecureChannel(transport, engine, isServer = true).apply {
                performHandshake()
            }
        }

        fun openAsClient(
            transport: IByteFrameTransport,
            clientSslContext: SSLContext
        ): TlsSecureChannel {
            val engine = clientSslContext.createSSLEngine()
            TlsContextFactory.configureMtlsEngine(engine, isServer = false)
            return TlsSecureChannel(transport, engine, isServer = false).apply {
                performHandshake()
            }
        }
    }
}
