package com.filetransfer.app.domain.security

import com.filetransfer.app.core.constant.AppConstants
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Tập định danh và vé xác thực dẫn xuất một chiều từ bí mật gốc OOB (`K_oob`) theo chuẩn RFC 5869 HKDF-SHA256.
 *
 * Bất biến bảo mật (ADR-02):
 * - Biết `sessionId`, `relayTicketSender`, `relayTicketReceiver`, hoặc `peerTicketHash`
 *   không thể suy ngược ra `K_oob` hay `sessionToken`.
 * - `sessionToken` chỉ được truyền bên trong kênh TLS mTLS đã ghim chứng chỉ Sender.
 */
data class DerivedSessionSecrets(
    val sessionId: String,
    val sessionToken: String,
    val relayTicketSender: String,
    val relayTicketReceiver: String,
    val peerTicketHash: String
)

/**
 * Bộ dẫn xuất bí mật phiên theo chuẩn RFC 5869 (HKDF-SHA256).
 * Thuần Kotlin/JCA tiêu chuẩn, không phụ thuộc Android SDK.
 */
object SessionSecretDeriver {

    private val secureRandom = SecureRandom()

    fun generateOobSecret(): ByteArray {
        val bytes = ByteArray(AppConstants.Crypto.OOB_SECRET_BYTES)
        secureRandom.nextBytes(bytes)
        return bytes
    }

    fun encodeBase64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun decodeBase64Url(encoded: String): ByteArray =
        Base64.getUrlDecoder().decode(encoded)

    fun deriveFromOobSecretBase64(oobSecretBase64: String): DerivedSessionSecrets {
        val kOob = decodeBase64Url(oobSecretBase64)
        return try {
            deriveFromOobSecret(kOob)
        } finally {
            kOob.fill(0)
        }
    }

    fun deriveFromOobSecret(kOob: ByteArray): DerivedSessionSecrets {
        require(kOob.size == AppConstants.Crypto.OOB_SECRET_BYTES) {
            "K_oob phải có đúng ${AppConstants.Crypto.OOB_SECRET_BYTES} bytes (thực tế: ${kOob.size})"
        }
        val salt = AppConstants.Crypto.HKDF_SALT_V2.toByteArray(StandardCharsets.UTF_8)
        val prk = hkdfExtract(salt, kOob)
        return try {
            val sidBytes = hkdfExpand(
                prk,
                AppConstants.Crypto.HKDF_INFO_SID.toByteArray(StandardCharsets.UTF_8),
                AppConstants.Crypto.DERIVED_SID_BYTES
            )
            val tokenBytes = hkdfExpand(
                prk,
                AppConstants.Crypto.HKDF_INFO_SESSION_TOKEN.toByteArray(StandardCharsets.UTF_8),
                AppConstants.Crypto.DERIVED_SESSION_TOKEN_BYTES
            )
            val relaySBytes = hkdfExpand(
                prk,
                AppConstants.Crypto.HKDF_INFO_RELAY_SENDER.toByteArray(StandardCharsets.UTF_8),
                AppConstants.Crypto.DERIVED_RELAY_TICKET_BYTES
            )
            val relayRBytes = hkdfExpand(
                prk,
                AppConstants.Crypto.HKDF_INFO_RELAY_RECEIVER.toByteArray(StandardCharsets.UTF_8),
                AppConstants.Crypto.DERIVED_RELAY_TICKET_BYTES
            )

            val relayTicketR = encodeBase64Url(relayRBytes)
            val peerTicketHash = sha256LowerHex(relayTicketR.toByteArray(StandardCharsets.UTF_8))

            DerivedSessionSecrets(
                sessionId = encodeBase64Url(sidBytes),
                sessionToken = encodeBase64Url(tokenBytes),
                relayTicketSender = encodeBase64Url(relaySBytes),
                relayTicketReceiver = relayTicketR,
                peerTicketHash = peerTicketHash
            )
        } finally {
            prk.fill(0)
        }
    }

    /**
     * Dẫn xuất mã đối chiếu 6 chữ số tùy chọn cho luồng chia sẻ Share Code từ xa (ADR-11 [11D]).
     * Ràng buộc trực tiếp `senderCertFpHex` (chứng chỉ TLS đã ghim) và `sessionId`.
     */
    fun computeShareVerificationCode(senderCertFpBytes: ByteArray, sessionId: String): String {
        require(senderCertFpBytes.size == AppConstants.Crypto.CERT_FINGERPRINT_BYTES) {
            "Certificate SHA-256 fingerprint phải có đúng 32 bytes"
        }
        val md = MessageDigest.getInstance(AppConstants.Crypto.HASH_SHA256)
        md.update(AppConstants.Crypto.VERIFY_CODE_DOMAIN_PREFIX.toByteArray(StandardCharsets.UTF_8))
        md.update(toLowerHex(senderCertFpBytes).toByteArray(StandardCharsets.UTF_8))
        md.update('|'.code.toByte())
        md.update(sessionId.toByteArray(StandardCharsets.UTF_8))
        val digest = md.digest()
        val positiveInt = ByteBuffer.wrap(digest, 0, 4).order(ByteOrder.BIG_ENDIAN).int and 0x7FFFFFFF
        val sixDigit = "%06d".format(positiveInt % 1_000_000)
        return "${sixDigit.substring(0, 3)} ${sixDigit.substring(3, 6)}"
    }

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance(AppConstants.Crypto.HASH_SHA256).digest(data)

    fun sha256LowerHex(data: ByteArray): String = toLowerHex(sha256(data))

    fun toLowerHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    /** RFC 5869 Section 2.2: HKDF-Extract(salt, IKM) = HMAC-Hash(salt, IKM) */
    private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray = hmacSha256(salt, ikm)

    /** RFC 5869 Section 2.3: HKDF-Expand(PRK, info, L) */
    private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * 32)) { "Độ dài HKDF-Expand không hợp lệ: $length" }
        val blocks = (length + 31) / 32
        val okm = ByteArray(length)
        var prev = ByteArray(0)
        var offset = 0
        for (counter in 1..blocks) {
            val mac = Mac.getInstance(AppConstants.Crypto.HMAC_SHA256)
            mac.init(SecretKeySpec(prk, AppConstants.Crypto.HMAC_SHA256))
            mac.update(prev)
            mac.update(info)
            mac.update(counter.toByte())
            prev = mac.doFinal()
            val toCopy = minOf(prev.size, length - offset)
            prev.copyInto(okm, offset, 0, toCopy)
            offset += toCopy
        }
        return okm
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(AppConstants.Crypto.HMAC_SHA256)
        mac.init(SecretKeySpec(key, AppConstants.Crypto.HMAC_SHA256))
        return mac.doFinal(data)
    }
}
