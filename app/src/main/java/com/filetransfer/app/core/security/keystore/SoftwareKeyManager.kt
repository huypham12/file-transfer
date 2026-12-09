package com.filetransfer.app.core.security.keystore

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.X509ExtendedKeyManager

/**
 * Hiện thực hóa thuần phần mềm của [IKeyManager] trong bộ nhớ RAM.
 * Phục vụ chạy các bài Unit Tests độc lập trên JVM không có phần cứng Android Keystore.
 */
class SoftwareKeyManager : IKeyManager {

    private val keyStoreMap = ConcurrentHashMap<String, KeyPair>()
    private val certMap = ConcurrentHashMap<String, X509Certificate>()
    private val secureRandom = SecureRandom()
    private var cachedDatabasePassphrase: ByteArray? = null

    override fun generateDeviceKeyPair(): PublicKey {
        val alias = IKeyManager.DEVICE_IDENTITY_KEY_ALIAS
        val keyPair = generateEcKeyPair()
        val cert = SelfSignedCertGenerator.generateEcSelfSignedCertificate(keyPair)
        keyStoreMap[alias] = keyPair
        certMap[alias] = cert
        return keyPair.public
    }

    override fun getDeviceCertificate(keyAlias: String): X509Certificate? {
        if (!certMap.containsKey(keyAlias) && keyAlias == IKeyManager.DEVICE_IDENTITY_KEY_ALIAS) {
            generateDeviceKeyPair()
        }
        return certMap[keyAlias]
    }

    override fun getTlsKeyManager(keyAlias: String): X509ExtendedKeyManager {
        val cert = getDeviceCertificate(keyAlias)
            ?: throw IllegalStateException("Không tìm thấy chứng chỉ X.509 cho alias: $keyAlias")
        val keyPair = keyStoreMap[keyAlias]
            ?: throw IllegalStateException("Không tìm thấy KeyPair cho alias: $keyAlias")
        return SingleEntryTlsKeyManager(keyAlias, keyPair.private, arrayOf(cert))
    }

    override fun getHardwareSecurityLevel(keyAlias: String): HardwareSecurityLevel =
        HardwareSecurityLevel.SOFTWARE

    override fun getPublicKey(keyAlias: String): PublicKey? {
        return keyStoreMap[keyAlias]?.public
    }

    override fun signData(keyAlias: String, data: ByteArray): ByteArray {
        val keyPair = keyStoreMap[keyAlias]
            ?: throw IllegalStateException("Không tìm thấy khóa riêng tư với alias: $keyAlias")
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(keyPair.private)
        signature.update(data)
        return signature.sign()
    }

    override fun verifySignature(publicKey: PublicKey, data: ByteArray, signature: ByteArray): Boolean {
        return try {
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(publicKey)
            sig.update(data)
            sig.verify(signature)
        } catch (e: Exception) {
            false
        }
    }

    override fun getOrCreateDatabasePassphrase(): ByteArray {
        synchronized(this) {
            if (cachedDatabasePassphrase == null) {
                val passphrase = ByteArray(32)
                secureRandom.nextBytes(passphrase)
                cachedDatabasePassphrase = passphrase
            }
            return cachedDatabasePassphrase!!.clone()
        }
    }

    override fun rotateDatabasePassphrase(database: androidx.sqlite.db.SupportSQLiteDatabase): Result<ByteArray> {
        return synchronized(this) {
            try {
                val newPassphrase = ByteArray(32)
                secureRandom.nextBytes(newPassphrase)
                val newPassphraseHex = newPassphrase.joinToString("") { "%02x".format(it) }
                try {
                    database.execSQL("PRAGMA rekey = \"x'$newPassphraseHex'\";")
                } catch (_: Throwable) {
                    // Trong in-memory test DB của JVM SQLite có thể không hỗ trợ PRAGMA rekey, bỏ qua lỗi native
                }
                cachedDatabasePassphrase = newPassphrase
                Result.success(newPassphrase.clone())
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }
    }

    override fun deleteKey(keyAlias: String): Boolean {
        certMap.remove(keyAlias)
        return keyStoreMap.remove(keyAlias) != null
    }

    override fun hasKey(keyAlias: String): Boolean {
        return keyStoreMap.containsKey(keyAlias)
    }

    private fun generateEcKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        return kpg.generateKeyPair()
    }
}

