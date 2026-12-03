package com.filetransfer.app.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.filetransfer.app.core.security.keystore.AndroidKeystoreKeyManager
import com.filetransfer.app.core.security.keystore.IKeyManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore

/**
 * Kiểm thử thực tế Android Keystore (TEE / StrongBox) trên thiết bị/Emulator Android thật (P1-1).
 */
@RunWith(AndroidJUnit4::class)
class AndroidKeystoreRealTest {

    private lateinit var keyManager: AndroidKeystoreKeyManager
    private val targetContext by lazy { InstrumentationRegistry.getInstrumentation().targetContext }

    @Before
    fun setUp() {
        keyManager = AndroidKeystoreKeyManager(targetContext)
    }

    @After
    fun tearDown() {
        // Giữ nguyên DB passphrase thật nếu app đã dùng, chỉ dọn nếu cần
    }

    @Test
    fun testHardwareKeyGenerationSigningVerificationAndNonExportability() {
        val publicKey = keyManager.generateDeviceKeyPair()
        assertNotNull(publicKey)
        assertEquals("EC", publicKey.algorithm)
        assertTrue(keyManager.hasKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS))

        // Xác minh PrivateKey trong AndroidKeyStore không thể trích xuất ra byte thô
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val privateKey = ks.getKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS, null) as java.security.PrivateKey
        assertNull("PrivateKey trong Android Keystore tuyệt đối không được lộ encoded bytes", privateKey.encoded)

        val payload = "FILETRANSFER_ANDROID_KEYSTORE_TEST".toByteArray(StandardCharsets.UTF_8)
        val signature = keyManager.signData(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS, payload)
        assertTrue(signature.isNotEmpty())
        assertTrue("Chữ ký hợp lệ phải xác minh thành công", keyManager.verifySignature(publicKey, payload, signature))

        val tampered = payload.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
        assertFalse("Payload bị sửa đổi phải bị từ chối", keyManager.verifySignature(publicKey, tampered, signature))
    }

    @Test
    fun testDeleteKeyRemovesAliasFromAndroidKeyStore() {
        keyManager.generateDeviceKeyPair()
        assertTrue(keyManager.hasKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS))

        val deleted = keyManager.deleteKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)
        assertTrue(deleted)
        assertFalse(keyManager.hasKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS))
    }

    @Test
    fun testDatabasePassphraseUsesEncryptedPrefsWithoutPlaintextFallbackFile() {
        val passphrase = keyManager.getOrCreateDatabasePassphrase()
        assertEquals(32, passphrase.size)

        val sharedPrefsDir = File(targetContext.filesDir.parent, "shared_prefs")
        val fallbackFile = File(sharedPrefsDir, "filetransfer_keystore_secure_prefs_fallback.xml")
        assertFalse("Không được tồn tại file fallback SharedPreferences plaintext", fallbackFile.exists())

        val encryptedFile = File(sharedPrefsDir, "filetransfer_keystore_secure_prefs.xml")
        assertTrue("Phải lưu passphrase trong EncryptedSharedPreferences", encryptedFile.exists())
    }
}
