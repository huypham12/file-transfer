package com.filetransfer.app.core.network.transport

import java.io.IOException

/**
 * Hợp đồng vận chuyển gói byte độc lập với tầng mạng vật lý (TCP LAN hoặc WebSocket Relay).
 * [com.filetransfer.app.core.network.tls.TlsSecureChannel] chạy hoàn toàn phía trên interface này
 * để bảo đảm 0 nhánh logic mật mã riêng biệt giữa LAN và Relay.
 */
interface IByteFrameTransport : AutoCloseable {
    @Throws(IOException::class)
    fun sendPacket(bytes: ByteArray)

    @Throws(IOException::class)
    fun receivePacket(): ByteArray

    override fun close()
}
