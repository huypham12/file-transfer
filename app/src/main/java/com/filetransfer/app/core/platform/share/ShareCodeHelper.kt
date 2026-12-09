package com.filetransfer.app.core.platform.share

import com.filetransfer.app.domain.model.SessionQrPayload
import java.util.regex.Pattern

/**
 * Lớp tiện ích định dạng, chia sẻ và trích xuất mã nhận tệp Protocol v2 (OOB Share Code).
 * Hỗ trợ trích xuất chính xác payload từ tin nhắn hỗn hợp (Zalo, Telegram, Messenger)
 * và giữ nhận diện URI v1 cũ để tầng parse báo lỗi nâng cấp phiên bản `0x107` rõ ràng.
 */
object ShareCodeHelper {
    // Regex nhận diện chuỗi URI v2: filetransfer://drop?v=2&p=<base64url>
    private val URI_V2_PATTERN = Pattern.compile("filetransfer://drop\\?v=2&p=[A-Za-z0-9_\\-]+={0,2}")

    // Regex nhận diện Share Code ngắn gọn: v2:<base64url>
    private val SHARE_CODE_V2_PATTERN = Pattern.compile("(?<![A-Za-z0-9_\\-])v2:[A-Za-z0-9_\\-]+={0,2}")

    // Regex nhận diện URI v1 cũ (để từ chối tường minh bằng lỗi 0x107 thay vì lỗi cú pháp mơ hồ)
    private val LEGACY_URI_V1_PATTERN = Pattern.compile("filetransfer://drop\\?payload=[A-Za-z0-9_\\-]+={0,2}")

    // Regex nhận diện chuỗi JSON payload v2 (hoặc v1 cũ)
    private val JSON_PATTERN = Pattern.compile("\\{[^\\{\\}]*(?:\"v\"|\"sid\"|\"sessionId\"|\"k\")[^\\{\\}]*\\}")

    fun extractPayload(rawText: String): String {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return ""

        val v2UriMatcher = URI_V2_PATTERN.matcher(trimmed)
        if (v2UriMatcher.find()) {
            return v2UriMatcher.group(0) ?: trimmed
        }

        val v2CodeMatcher = SHARE_CODE_V2_PATTERN.matcher(trimmed)
        if (v2CodeMatcher.find()) {
            return v2CodeMatcher.group(0) ?: trimmed
        }

        val legacyUriMatcher = LEGACY_URI_V1_PATTERN.matcher(trimmed)
        if (legacyUriMatcher.find()) {
            return legacyUriMatcher.group(0) ?: trimmed
        }

        val jsonMatcher = JSON_PATTERN.matcher(trimmed)
        if (jsonMatcher.find()) {
            return jsonMatcher.group(0) ?: trimmed
        }

        return trimmed
    }

    /**
     * Định dạng tin nhắn chia sẻ từ xa (ADR-11 [11A]: không tiết lộ tên tệp trong tin nhắn chat).
     */
    fun formatShareMessage(payload: SessionQrPayload): String {
        val countText = if (payload.itemCount > 1) "${payload.itemCount} tệp" else "1 tệp"
        val sender = payload.senderDeviceModel.ifBlank { "Thiết bị gửi" }
        val expireFormatted = java.text.SimpleDateFormat("HH:mm, dd/MM", java.util.Locale.getDefault())
            .format(java.util.Date(payload.expiresAt))
        return """
            FileTransfer – Mã nhận tệp
            Thiết bị gửi: $sender ($countText)
            Mã nhận tệp:
            ${payload.toQrString()}
            Mã hết hạn lúc $expireFormatted. Mở FileTransfer → Nhập mã và dán tin nhắn này.
        """.trimIndent()
    }
}
