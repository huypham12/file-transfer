package com.filetransfer.app.core.security.keystore

import com.filetransfer.app.domain.usecase.security.InitializeKeystoreUseCase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.security.interfaces.ECPublicKey

class KeystoreHardeningTest {

    private lateinit var keyManager: SoftwareKeyManager

    @Before
    fun setUp() {
        keyManager = SoftwareKeyManager()
    }

    @Test
    fun testDeviceIdentityKeyGenerationAndParameters() {
        val publicKey = keyManager.generateDeviceKeyPair()

        assertNotNull(publicKey)
        assertEquals("EC", publicKey.algorithm)
        assertTrue(keyManager.hasKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS))
        assertEquals(publicKey, keyManager.getPublicKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS))

        if (publicKey is ECPublicKey) {
            val bitLength = publicKey.params.order.bitLength()
            assertEquals("Độ dài khóa NIST P-256 (secp256r1) phải là 256 bits", 256, bitLength)
        }
    }

    @Test
    fun testSignAndVerifySessionToken() {
        val publicKey = keyManager.generateDeviceKeyPair()
        val sessionToken = "session_token_sec_999_xyz"

        // 1. Ký số token
        val signatureBase64 = keyManager.signSessionToken(sessionToken)
        assertNotNull(signatureBase64)
        assertTrue(signatureBase64.isNotBlank())

        // 2. Thẩm định chữ ký hợp lệ
        val isVerified = keyManager.verifySessionToken(sessionToken, signatureBase64, publicKey)
        assertTrue("Chữ ký token phiên hợp lệ phải được xác thực thành công", isVerified)

        // 3. Chống giả mạo: Token bị sửa đổi
        val isTamperedVerified = keyManager.verifySessionToken("attacker_forged_token", signatureBase64, publicKey)
        assertFalse("Token bị sửa đổi phải bị từ chối xác thực", isTamperedVerified)
    }

    @Test
    fun testInitializeKeystoreUseCaseLifecycle() = runBlocking {
        val useCase = InitializeKeystoreUseCase(keyManager)

        assertFalse(keyManager.hasKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS))

        // 1. Khởi tạo lần đầu khi chưa có khóa
        val res1 = useCase.execute()
        assertTrue(res1.isSuccess)
        val initialKey = res1.getOrThrow()
        assertTrue(keyManager.hasKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS))

        // 2. Khởi tạo lần sau: phải tái sử dụng khóa cũ đã có
        val res2 = useCase.execute()
        assertTrue(res2.isSuccess)
        val reusedKey = res2.getOrThrow()
        assertEquals(initialKey, reusedKey)
    }

    @Test
    fun testDatabasePassphraseRotation() {
        val initialPassphrase = keyManager.getOrCreateDatabasePassphrase()
        assertNotNull(initialPassphrase)
        assertEquals(32, initialPassphrase.size)

        val executedStatements = mutableListOf<String>()
        val proxyDb = java.lang.reflect.Proxy.newProxyInstance(
            androidx.sqlite.db.SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(androidx.sqlite.db.SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executedStatements.add(args[0] as String)
            }
            null
        } as androidx.sqlite.db.SupportSQLiteDatabase

        val rotationResult = keyManager.rotateDatabasePassphrase(proxyDb)
        assertTrue("Luân chuyển khóa CSDL phải thành công", rotationResult.isSuccess)
        val newPassphrase = rotationResult.getOrThrow()

        assertEquals(32, newPassphrase.size)
        assertFalse("Passphrase mới bắt buộc phải khác passphrase cũ", initialPassphrase.contentEquals(newPassphrase))
        assertArrayEquals("Passphrase lưu trữ phải khớp với passphrase mới sau khi rotate", newPassphrase, keyManager.getOrCreateDatabasePassphrase())
        assertTrue("Phải gọi lệnh PRAGMA rekey để đổi khóa CSDL SQLCipher", executedStatements.any { it.startsWith("PRAGMA rekey") })
    }

    @Test
    fun testBackupAndDataExtractionRulesExcludeSensitiveFiles() {
        val rulesFile = java.io.File("src/main/res/xml/data_extraction_rules.xml")
        val altRulesFile = java.io.File("app/src/main/res/xml/data_extraction_rules.xml")
        val effectiveRulesFile = if (rulesFile.exists()) rulesFile else altRulesFile
        if (effectiveRulesFile.exists()) {
            val content = effectiveRulesFile.readText()
            assertTrue("data_extraction_rules.xml phải loại trừ filetransfer_encrypted.db", content.contains("filetransfer_encrypted.db"))
            assertTrue("data_extraction_rules.xml phải loại trừ filetransfer_keystore_secure_prefs.xml", content.contains("filetransfer_keystore_secure_prefs.xml"))
        }

        val backupFile = java.io.File("src/main/res/xml/backup_rules.xml")
        val altBackupFile = java.io.File("app/src/main/res/xml/backup_rules.xml")
        val effectiveBackupFile = if (backupFile.exists()) backupFile else altBackupFile
        if (effectiveBackupFile.exists()) {
            val content = effectiveBackupFile.readText()
            assertTrue("backup_rules.xml phải loại trừ filetransfer_encrypted.db", content.contains("filetransfer_encrypted.db"))
            assertTrue("backup_rules.xml phải loại trừ filetransfer_keystore_secure_prefs.xml", content.contains("filetransfer_keystore_secure_prefs.xml"))
        }
    }
}

