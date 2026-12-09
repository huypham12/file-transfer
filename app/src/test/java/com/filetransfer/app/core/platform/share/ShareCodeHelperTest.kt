package com.filetransfer.app.core.platform.share

import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.security.SessionSecretDeriver
import org.junit.Assert.*
import org.junit.Test

class ShareCodeHelperTest {

    private val samplePayload = SessionQrPayload.createV2(
        oobSecretBytes = ByteArray(32) { (it + 7).toByte() },
        senderCertSha256 = ByteArray(32) { (0xB0 + it).toByte() },
        senderIp = "192.168.1.88",
        senderPort = 8889,
        channel = TransferChannel.DIRECT_LAN,
        transferType = TransferType.BATCH_FILES,
        totalBytes = 15_000_000L,
        itemCount = 3,
        senderDeviceModel = "Xiaomi Redmi Turbo 4 Pro",
        expiresAt = System.currentTimeMillis() + 300_000L
    ).first

    @Test
    fun testExtractPayload_pureUri() {
        val uri = samplePayload.toQrString()
        val extracted = ShareCodeHelper.extractPayload(uri)
        assertEquals(uri, extracted)
    }

    @Test
    fun testExtractPayload_chatMessageSurroundedWithText() {
        val uri = samplePayload.toQrString()
        val chatMessage = """
            Chào bạn, mình gửi bạn tệp dự án qua filetransfer nhé!
            Mã nhận tệp: $uri
            Bạn dán vào app để tải ngay nhé, mã có hiệu lực 5 phút!
        """.trimIndent()

        val extracted = ShareCodeHelper.extractPayload(chatMessage)
        assertEquals(uri, extracted)

        // Phân giải thành công từ chuỗi đã trích xuất
        val parsed = SessionQrPayload.parse(chatMessage)
        assertEquals(samplePayload.sessionId, parsed.sessionId)
        assertEquals(samplePayload.sessionToken, parsed.sessionToken)
        assertEquals("192.168.1.88", parsed.senderIp)
    }

    @Test
    fun testExtractPayload_pureJson() {
        val json = samplePayload.toJson()
        val extracted = ShareCodeHelper.extractPayload(json)
        assertEquals(json, extracted)

        val parsed = SessionQrPayload.parse(extracted)
        assertEquals(samplePayload.sessionId, parsed.sessionId)
    }

    @Test
    fun testExtractPayload_emptyOrWhitespace() {
        assertEquals("", ShareCodeHelper.extractPayload(""))
        assertEquals("", ShareCodeHelper.extractPayload("   \n\t  "))
    }

    @Test
    fun testFormatShareMessage() {
        val message = ShareCodeHelper.formatShareMessage(samplePayload)
        assertTrue(message.contains("FileTransfer"))
        assertTrue(message.contains("Xiaomi Redmi Turbo 4 Pro"))
        assertTrue(message.contains("3 tệp"))
        assertTrue(message.contains(samplePayload.toQrString()))
        assertTrue(message.contains("Mã hết hạn lúc"))
    }
}

