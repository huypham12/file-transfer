package com.filetransfer.app.core.security.crypto

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class VaultCryptoTest {
    private fun encrypt(key: ByteArray, data: ByteArray, id: String): ByteArray {
        val output = ByteArrayOutputStream()
        VaultCrypto.streaming(key).newEncryptingStream(output, VaultCrypto.aad(id)).use { it.write(data) }
        return output.toByteArray()
    }
    private fun decrypt(key: ByteArray, data: ByteArray, id: String): ByteArray =
        VaultCrypto.streaming(key).newDecryptingStream(ByteArrayInputStream(data), VaultCrypto.aad(id)).use { it.readBytes() }

    @Test fun `empty and multi record files round trip`() {
        val key = VaultCrypto.newKeyset()
        try {
            for (size in listOf(0, 1, 1024 * 1024 - 1, 1024 * 1024, 2 * 1024 * 1024 + 71)) {
                val plaintext = ByteArray(size) { (it * 31).toByte() }
                val encrypted = encrypt(key, plaintext, "file-a")
                assertArrayEquals(plaintext, decrypt(key, encrypted, "file-a"))
                assertTrue(encrypted.size > plaintext.size)
            }
        } finally { key.fill(0) }
    }

    @Test fun `reject changed truncated or substituted ciphertext`() {
        val key = VaultCrypto.newKeyset()
        try {
            val encrypted = encrypt(key, ByteArray(2 * 1024 * 1024 + 5) { 7 }, "file-a")
            val changed = encrypted.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
            assertTrue(runCatching { decrypt(key, changed, "file-a") }.isFailure)
            assertTrue(runCatching { decrypt(key, encrypted.copyOf(encrypted.size - 1), "file-a") }.isFailure)
            assertTrue(runCatching { decrypt(key, encrypted, "file-b") }.isFailure)
            assertTrue(runCatching { decrypt(VaultCrypto.newKeyset(), encrypted, "file-a") }.isFailure)
        } finally { key.fill(0) }
    }

    @Test fun `envelope requires right key and identity`() {
        val key = VaultCrypto.random(32)
        val content = VaultCrypto.random(32)
        val aad = VaultCrypto.aad("one")
        val encrypted = VaultCrypto.seal(key, content, aad)
        assertArrayEquals(content, VaultCrypto.open(key, encrypted, aad))
        assertTrue(runCatching { VaultCrypto.open(VaultCrypto.random(32), encrypted, aad) }.isFailure)
        assertTrue(runCatching { VaultCrypto.open(key, encrypted, VaultCrypto.aad("two")) }.isFailure)
        key.fill(0); content.fill(0)
    }

    @Test fun `password derivation preserves exact characters and salt`() {
        val salt = VaultCrypto.random(16)
        val password = " mật khẩu đủ dài ".toCharArray()
        val key = VaultCrypto.derive(password, salt, VaultCrypto.KDF_ITERATIONS)
        assertArrayEquals(key, VaultCrypto.derive(password, salt, VaultCrypto.KDF_ITERATIONS))
        assertFalse(key.contentEquals(VaultCrypto.derive("mật khẩu đủ dài".toCharArray(), salt, VaultCrypto.KDF_ITERATIONS)))
        assertFalse(key.contentEquals(VaultCrypto.derive(password, VaultCrypto.random(16), VaultCrypto.KDF_ITERATIONS)))
        key.fill(0); password.fill('\u0000')
    }

    @Test fun `vault pin requires exact 6 digits`() {
        assertEquals(6, VaultCrypto.PIN_LENGTH)
        assertTrue(VaultCrypto.isValidPin("123456".toCharArray()))
        assertTrue(VaultCrypto.isValidPin("000999".toCharArray()))
        assertFalse(VaultCrypto.isValidPin("12345".toCharArray()))
        assertFalse(VaultCrypto.isValidPin("1234567".toCharArray()))
        assertFalse(VaultCrypto.isValidPin("12345a".toCharArray()))
        assertFalse(VaultCrypto.isValidPin("".toCharArray()))
    }

    @Test fun `derive accepts optimized and legacy iteration counts within safe bounds`() {
        val salt = VaultCrypto.random(16)
        val pin = "123456".toCharArray()
        assertEquals(150_000, VaultCrypto.KDF_ITERATIONS)
        val fastKey = VaultCrypto.derive(pin, salt, VaultCrypto.KDF_ITERATIONS)
        val legacyKey = VaultCrypto.derive(pin, salt, 1_300_000)
        assertEquals(32, fastKey.size)
        assertEquals(32, legacyKey.size)
        assertTrue(runCatching { VaultCrypto.derive(pin, salt, 10_000) }.isFailure)
        fastKey.fill(0); legacyKey.fill(0); pin.fill('\u0000')
    }
}
