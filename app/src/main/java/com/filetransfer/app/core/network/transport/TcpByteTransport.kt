package com.filetransfer.app.core.network.transport

import com.filetransfer.app.core.constant.AppConstants
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket

/**
 * Vận chuyển gói byte đóng khung độ dài `[4B BigEndian Length][Payload]` trên TCP Socket LAN.
 */
class TcpByteTransport(
    private val socket: Socket
) : IByteFrameTransport {

    companion object {
        private const val MAX_TLS_PACKET_BYTES = AppConstants.FlowControl.MAX_INFLIGHT_BYTES.toInt() // 4 MB an toàn cho burst TLS records
    }

    private val output = DataOutputStream(
        BufferedOutputStream(socket.getOutputStream(), AppConstants.Buffer.STREAM_INPUT_BUFFER_BYTES)
    )
    private val input = DataInputStream(
        BufferedInputStream(socket.getInputStream(), AppConstants.Buffer.STREAM_INPUT_BUFFER_BYTES)
    )

    override fun sendPacket(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    override fun receivePacket(): ByteArray {
        val len = input.readInt()
        if (len <= 0 || len > MAX_TLS_PACKET_BYTES) {
            throw IOException("Kích thước gói TLS trên TCP không hợp lệ: $len")
        }
        val buf = ByteArray(len)
        input.readFully(buf)
        return buf
    }

    override fun close() {
        runCatching { socket.close() }
    }
}
