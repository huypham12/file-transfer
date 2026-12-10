package com.filetransfer.app.core.security.crypto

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
    const val KDF_ITERATIONS = 1_300_000
    const val MIN_PASSWORD_LENGTH = 12
    const val FORMAT_VERSION = 1
    const val BUFFER_BYTES = 64 * 1024
    const val PREVIEW_TTL_MS = 5 * 60 * 1000L
    init { StreamingAeadConfig.register() }

    fun random(size: Int): ByteArray = ByteArray(size).also { SecureRandom().nextBytes(it) }

    fun derive(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        require(iterations == KDF_ITERATIONS && salt.size == 16) { "Unsupported vault KDF" }
        val spec = PBEKeySpec(password, salt, iterations, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }

    fun seal(key: ByteArray, data: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        cipher.updateAAD(aad)
        return cipher.iv + cipher.doFinal(data)
    }

    fun open(key: ByteArray, data: ByteArray, aad: ByteArray): ByteArray {
        require(data.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, data.copyOfRange(0, 12)))
        cipher.updateAAD(aad)
        return cipher.doFinal(data, 12, data.size - 12)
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
