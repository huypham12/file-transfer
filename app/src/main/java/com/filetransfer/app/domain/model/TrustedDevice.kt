package com.filetransfer.app.domain.model

import java.util.Locale

/**
 * Thiết bị nhận đã được người gửi xác thực và tin cậy theo mô hình TOFU
 * (Trust On First Use), dựa trên dấu vân tay chứng chỉ TLS mTLS.
 */
data class TrustedDevice(
    val fingerprint: String,
    val deviceModel: String,
    val manufacturer: String,
    val alias: String = "",
    val trustedAt: Long = System.currentTimeMillis(),
    val lastConnectedAt: Long = System.currentTimeMillis()
) {
    /** Tên thiết bị phần cứng đã chuẩn hóa, tránh lặp tên hãng sản xuất. */
    val hardwareName: String
        get() = formatHardwareName(manufacturer = manufacturer, deviceModel = deviceModel)

    /** Tên hiển thị thân thiện cho người dùng cuối (ưu tiên tên gợi nhớ nếu có). */
    val displayName: String
        get() = alias.trim().ifBlank { hardwareName }

    companion object {
        fun normalizeFingerprint(fingerprint: String): String =
            fingerprint.trim().lowercase(Locale.ROOT)

        fun formatHardwareName(manufacturer: String, deviceModel: String): String {
            val cleanModel = deviceModel.trim()
            val cleanMfg = manufacturer.trim()
            return when {
                cleanModel.isBlank() && cleanMfg.isBlank() -> "Thiết bị nhận"
                cleanModel.isBlank() -> cleanMfg
                cleanMfg.isBlank() -> cleanModel
                cleanModel.startsWith(cleanMfg, ignoreCase = true) -> cleanModel
                else -> "$cleanMfg $cleanModel"
            }
        }
    }
}
