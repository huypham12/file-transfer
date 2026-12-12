package com.filetransfer.app.core.security.crypto

import com.filetransfer.app.core.constant.AppConstants
import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.BinaryKeysetReader
import com.google.crypto.tink.BinaryKeysetWriter
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import com.google.crypto.tink.streamingaead.StreamingAeadKeyTemplates
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Version 1: Tink streaming AES-GCM-HKDF; do not implement record nonces ourselves. */
object VaultCrypto {
    const val KDF_ITERATIONS = 150_000
    const val MIN_KDF_ITERATIONS = 100_000
    const val MAX_KDF_ITERATIONS = 2_000_000
    const val PIN_LENGTH = 6
    const val MIN_PASSWORD_LENGTH = PIN_LENGTH
    const val FORMAT_VERSION = 1

    fun isValidPin(password: CharArray): Boolean =
        password.size == PIN_LENGTH && password.all { it in '0'..'9' }
    const val BUFFER_BYTES = AppConstants.Buffer.IO_BUFFER_BYTES
    const val PREVIEW_TTL_MS = 5 * 60 * 1000L
    private const val SALT_LENGTH_BYTES = 16
    init { StreamingAeadConfig.register() }

    fun random(size: Int): ByteArray = ByteArray(size).also { SecureRandom().nextBytes(it) }

    fun derive(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        require(iterations in MIN_KDF_ITERATIONS..MAX_KDF_ITERATIONS && salt.size == SALT_LENGTH_BYTES) { "Unsupported vault KDF" }
        val spec = PBEKeySpec(password, salt, iterations, AppConstants.Crypto.KEY_SIZE_BITS)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }

    fun seal(key: ByteArray, data: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(AppConstants.Crypto.CIPHER_AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, AppConstants.Crypto.ALGORITHM_AES))
        cipher.updateAAD(aad)
        return cipher.iv + cipher.doFinal(data)
    }

    fun open(key: ByteArray, data: ByteArray, aad: ByteArray): ByteArray {
        val ivLen = AppConstants.Crypto.GCM_IV_LENGTH_BYTES
        val tagLenBytes = AppConstants.Crypto.GCM_TAG_LENGTH_BYTES
        require(data.size >= ivLen + tagLenBytes)
        val cipher = Cipher.getInstance(AppConstants.Crypto.CIPHER_AES_GCM)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, AppConstants.Crypto.ALGORITHM_AES),
            GCMParameterSpec(AppConstants.Crypto.GCM_TAG_LENGTH_BITS, data.copyOfRange(0, ivLen))
        )
        cipher.updateAAD(aad)
        return cipher.doFinal(data, ivLen, data.size - ivLen)
    }

    fun newKeyset(): ByteArray {
        val handle = KeysetHandle.generateNew(StreamingAeadKeyTemplates.AES256_GCM_HKDF_1MB)
        return ByteArrayOutputStream().use { out ->
            CleartextKeysetHandle.write(handle, BinaryKeysetWriter.withOutputStream(out))
            out.toByteArray()
        }
    }

    fun streaming(keyset: ByteArray): StreamingAead =
        CleartextKeysetHandle.read(BinaryKeysetReader.withBytes(keyset)).getPrimitive(StreamingAead::class.java)

    fun aad(id: String): ByteArray = "filetransfer:vault:$FORMAT_VERSION:$id".toByteArray(Charsets.UTF_8)
}
