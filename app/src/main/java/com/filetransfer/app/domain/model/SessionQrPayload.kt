package com.filetransfer.app.domain.model

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.platform.share.ShareCodeHelper
import com.filetransfer.app.domain.security.DerivedSessionSecrets
import com.filetransfer.app.domain.security.SessionSecretDeriver
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Cấu trúc dữ liệu mã QR động Protocol v2 (ADR-01 + ADR-02 + ADR-03 [T1] + ADR-11 [11A]).
 *
 * - Mang bí mật gốc OOB (`k` = 32B CSPRNG) và dấu vân tay chứng chỉ TLS của Sender (`fp` = 32B SHA-256).
 * - Từ `k`, hai thiết bị dẫn xuất một chiều theo RFC 5869 HKDF-SHA256 ra:
 *   `sessionId`, `sessionToken` (chỉ gửi trong kênh TLS mTLS), `relayTicketSender`, `relayTicketReceiver`, `peerTicketHash`.
 * - Loại bỏ hoàn toàn chữ ký ECDSA tự ký (`pk`/`sig`), `streamId` thừa và tên tệp `fn` khỏi QR.
 * - Từ chối tuyệt đối QR v1 cũ với [DomainError.ProtocolVersionMismatch] (`0x107`) để chống tấn công hạ cấp.
 */
data class SessionQrPayload(
    val sessionId: String,
    val sessionToken: String,
    val senderIp: String,
    val senderPort: Int = AppConstants.Network.DEFAULT_LAN_PORT,
    val channel: TransferChannel = TransferChannel.DIRECT_LAN,
    val transferType: TransferType = TransferType.SINGLE_FILE,
    val totalBytes: Long = 0L,
    val itemCount: Int = 1,
    val senderDeviceModel: String = "",
    val relayUrl: String = "",
    val fileName: String = "",
    val expiresAt: Long = System.currentTimeMillis() + DEFAULT_TTL_MS,
    val protocolVersion: Int = AppConstants.Protocol.VERSION_V2,
    val oobSecret: String = "",
    val senderCertFingerprint: String = "",
    val relayTicketSender: String = "",
    val relayTicketReceiver: String = "",
    val peerTicketHash: String = ""
) {
    /**
     * Dấu vân tay chứng chỉ TLS của Sender dạng 32 byte thô (để ghim trong `TlsContextFactory`).
     */
    fun senderCertFingerprintBytes(): ByteArray? {
        if (senderCertFingerprint.isBlank()) return null
        return runCatching { SessionSecretDeriver.decodeBase64Url(senderCertFingerprint) }
            .getOrNull()
            ?.takeIf { it.size == AppConstants.Crypto.CERT_FINGERPRINT_BYTES }
    }

    /**
     * Mã đối chiếu 6 chữ số tùy chọn dùng khi chia sẻ Share Code từ xa (ADR-11 [11D]).
     */
    fun computeOptionalVerificationCode(): String? {
        val fpBytes = senderCertFingerprintBytes() ?: return null
        if (sessionId.isBlank()) return null
        return SessionSecretDeriver.computeShareVerificationCode(fpBytes, sessionId)
    }

    /**
     * Kiểm tra thời hạn hiệu lực của mã QR (TTL).
     */
    val isExpired: Boolean get() = System.currentTimeMillis() > expiresAt

    /**
     * Tuần tự hóa thành chuỗi JSON v2 gọn nhẹ (KHÔNG chứa `pk`, `sig`, `streamId`, `fn`).
     */
    fun toJson(): String {
        val safeModel = senderDeviceModel.trim().take(AppConstants.Protocol.MAX_DEVICE_MODEL_LENGTH)
        return JSONObject().apply {
            put("v", protocolVersion)
            put("fp", senderCertFingerprint)
            put("k", oobSecret)
            if (senderIp.isNotBlank()) put("ip", senderIp)
            if (senderPort > 0) put("p", senderPort)
            put("ch", channel.name)
            put("type", transferType.name)
            put("sz", totalBytes)
            put("cnt", itemCount)
            if (safeModel.isNotBlank()) put("model", safeModel)
            if (relayUrl.isNotBlank()) put("r", relayUrl)
            put("exp", expiresAt)
        }.toString()
    }

    /**
     * Định dạng chuỗi mã QR v2 chuẩn URI: `filetransfer://drop?v=2&p=<Base64URL>`.
     */
    fun toQrString(): String {
        val jsonBytes = toJson().toByteArray(StandardCharsets.UTF_8)
        val base64 = Base64.getUrlEncoder().withoutPadding().encodeToString(jsonBytes)
        return "${AppConstants.Protocol.QR_URI_V2_PREFIX}$base64"
    }

    /**
     * Định dạng mã chia sẻ ngắn gọn: `v2:<Base64URL>`.
     */
    fun toShareCode(): String {
        val jsonBytes = toJson().toByteArray(StandardCharsets.UTF_8)
        val base64 = Base64.getUrlEncoder().withoutPadding().encodeToString(jsonBytes)
        return "${AppConstants.Protocol.SHARE_CODE_V2_PREFIX}$base64"
    }

    companion object {
        const val DEFAULT_TTL_MS = AppConstants.Timeout.QR_TTL_MS
        const val URI_SCHEME_PREFIX = AppConstants.Protocol.QR_URI_V2_PREFIX

        /**
         * Tạo [SessionQrPayload] v2 đầy đủ từ `K_oob` và chứng chỉ SHA-256 của Sender.
         */
        fun createV2(
            oobSecretBytes: ByteArray,
            senderCertSha256: ByteArray,
            senderIp: String,
            senderPort: Int = AppConstants.Network.DEFAULT_LAN_PORT,
            channel: TransferChannel = TransferChannel.DIRECT_LAN,
            transferType: TransferType = TransferType.SINGLE_FILE,
            totalBytes: Long = 0L,
            itemCount: Int = 1,
            senderDeviceModel: String = "",
            relayUrl: String = "",
            expiresAt: Long = System.currentTimeMillis() + DEFAULT_TTL_MS
        ): Pair<SessionQrPayload, DerivedSessionSecrets> {
            require(oobSecretBytes.size == AppConstants.Crypto.OOB_SECRET_BYTES) {
                "K_oob phải có đúng 32 bytes"
            }
            require(senderCertSha256.size == AppConstants.Crypto.CERT_FINGERPRINT_BYTES) {
                "Sender certificate SHA-256 phải có đúng 32 bytes"
            }
            val derived = SessionSecretDeriver.deriveFromOobSecret(oobSecretBytes)
            val payload = SessionQrPayload(
                sessionId = derived.sessionId,
                sessionToken = derived.sessionToken,
                senderIp = senderIp,
                senderPort = senderPort,
                channel = channel,
                transferType = transferType,
                totalBytes = totalBytes,
                itemCount = itemCount,
                senderDeviceModel = senderDeviceModel.trim().take(AppConstants.Protocol.MAX_DEVICE_MODEL_LENGTH),
                relayUrl = relayUrl,
                fileName = "",
                expiresAt = expiresAt,
                protocolVersion = AppConstants.Protocol.VERSION_V2,
                oobSecret = SessionSecretDeriver.encodeBase64Url(oobSecretBytes),
                senderCertFingerprint = SessionSecretDeriver.encodeBase64Url(senderCertSha256),
                relayTicketSender = derived.relayTicketSender,
                relayTicketReceiver = derived.relayTicketReceiver,
                peerTicketHash = derived.peerTicketHash
            )
            return Pair(payload, derived)
        }

        /**
         * Phân giải chuỗi mã QR / Share Code v2.
         * Từ chối mọi QR v1 cũ bằng [DomainError.ProtocolVersionMismatch] (`0x107`).
         */
        @Throws(IllegalArgumentException::class, DomainError::class)
        fun parse(qrRawText: String): SessionQrPayload {
            val extracted = ShareCodeHelper.extractPayload(qrRawText)
            val trimmed = extracted.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("Mã chia sẻ không có nội dung")
            }

            // Chặn hạ cấp phiên bản từ QR v1 cũ
            if (trimmed.startsWith(AppConstants.Protocol.LEGACY_QR_URI_V1_PREFIX)) {
                throw DomainError.ProtocolVersionMismatch
            }

            val jsonString = when {
                trimmed.startsWith(AppConstants.Protocol.QR_URI_V2_PREFIX) -> {
                    decodeBase64Payload(trimmed.substring(AppConstants.Protocol.QR_URI_V2_PREFIX.length))
                }
                trimmed.startsWith(AppConstants.Protocol.SHARE_CODE_V2_PREFIX) -> {
                    decodeBase64Payload(trimmed.substring(AppConstants.Protocol.SHARE_CODE_V2_PREFIX.length))
                }
                trimmed.startsWith("{") && trimmed.endsWith("}") -> trimmed
                else -> throw IllegalArgumentException("Định dạng mã QR không được hỗ trợ")
            }

            return fromJson(jsonString)
        }

        fun fromJson(jsonStr: String): SessionQrPayload {
            val json = JSONObject(jsonStr)
            val version = json.optInt("v", 0)
            if (version != AppConstants.Protocol.VERSION_V2) {
                throw DomainError.ProtocolVersionMismatch
            }

            val kEncoded = json.optString("k", "").trim()
            val fpEncoded = json.optString("fp", "").trim()
            if (kEncoded.isBlank() || fpEncoded.isBlank()) {
                throw DomainError.InvalidCredential
            }

            val kBytes = try {
                SessionSecretDeriver.decodeBase64Url(kEncoded)
            } catch (_: Exception) {
                throw DomainError.InvalidCredential
            }
            val fpBytes = try {
                SessionSecretDeriver.decodeBase64Url(fpEncoded)
            } catch (_: Exception) {
                throw DomainError.InvalidCredential
            }
            if (kBytes.size != AppConstants.Crypto.OOB_SECRET_BYTES ||
                fpBytes.size != AppConstants.Crypto.CERT_FINGERPRINT_BYTES
            ) {
                kBytes.fill(0)
                throw DomainError.InvalidCredential
            }

            val derived = try {
                SessionSecretDeriver.deriveFromOobSecret(kBytes)
            } finally {
                kBytes.fill(0)
            }

            val ip = json.optString("ip", "")
            val port = if (json.has("p")) json.optInt("p", AppConstants.Network.DEFAULT_LAN_PORT) else 0
            val channel = try {
                TransferChannel.valueOf(json.optString("ch", TransferChannel.DIRECT_LAN.name))
            } catch (_: Exception) {
                TransferChannel.DIRECT_LAN
            }
            val transferType = try {
                TransferType.valueOf(json.optString("type", TransferType.SINGLE_FILE.name))
            } catch (_: Exception) {
                TransferType.SINGLE_FILE
            }
            val totalBytes = json.optLong("sz", -1L)
            val itemCount = json.optInt("cnt", 0)
            if (totalBytes < 0L || itemCount < 1) {
                throw IllegalArgumentException("Thông số kích thước hoặc số lượng tệp trong mã QR không hợp lệ")
            }
            val model = json.optString("model", "").trim().take(AppConstants.Protocol.MAX_DEVICE_MODEL_LENGTH)
            val relayUrl = json.optString("r", "")
            val exp = json.optLong("exp", 0L)
            if (exp <= 0L) {
                throw IllegalArgumentException("Mã QR thiếu thời hạn hiệu lực (exp)")
            }

            return SessionQrPayload(
                sessionId = derived.sessionId,
                sessionToken = derived.sessionToken,
                senderIp = ip,
                senderPort = port,
                channel = channel,
                transferType = transferType,
                totalBytes = totalBytes,
                itemCount = itemCount,
                senderDeviceModel = model,
                relayUrl = relayUrl,
                fileName = "", // ADR-11 [11A]: Không đọc tên tệp từ QR; chỉ nhận sau TLS SESSION_MANIFEST
                expiresAt = exp,
                protocolVersion = AppConstants.Protocol.VERSION_V2,
                oobSecret = kEncoded,
                senderCertFingerprint = fpEncoded,
                relayTicketSender = derived.relayTicketSender,
                relayTicketReceiver = derived.relayTicketReceiver,
                peerTicketHash = derived.peerTicketHash
            )
        }

        private fun decodeBase64Payload(base64Payload: String): String {
            return try {
                val decodedBytes = Base64.getUrlDecoder().decode(base64Payload)
                String(decodedBytes, StandardCharsets.UTF_8)
            } catch (e: Exception) {
                throw IllegalArgumentException("Dữ liệu mã QR mã hóa Base64URL không hợp lệ: ${e.message}")
            }
        }
    }
}
