package com.filetransfer.app.core.security.keystore

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Arrays
import java.util.Date
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

/**
 * Hiện thực hóa [IKeyManager] kết nối trực tiếp với phần cứng Android Keystore (TEE / StrongBox).
 * Tuân thủ đặc tả SDD mục 9.1 và NFR-SEC-01.
 */
class AndroidKeystoreKeyManager(
    private val context: Context
) : IKeyManager {

    companion object {
        private const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val EC_CURVE = "secp256r1"
        private const val PREFS_FILE = "filetransfer_keystore_secure_prefs"
        private const val PREF_DB_PASSPHRASE_HEX = "encrypted_db_passphrase_hex"
    }

    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
    }

    private val secureRandom = SecureRandom()

    @Volatile
    private var cachedPassphrase: ByteArray? = null

    override fun generateDeviceKeyPair(): PublicKey {
        val alias = IKeyManager.DEVICE_IDENTITY_KEY_ALIAS
        return generateHardwareBackedEcKeyPair(alias)
    }

    override fun getPublicKey(keyAlias: String): PublicKey? {
        return keyStore.getCertificate(keyAlias)?.publicKey
    }

    override fun signData(keyAlias: String, data: ByteArray): ByteArray {
        val privateKey = keyStore.getKey(keyAlias, null) as? PrivateKey
            ?: throw IllegalStateException("Không tìm thấy khóa riêng tư với alias: $keyAlias trong AndroidKeystore")

        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(privateKey)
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
        return synchronized(this) {
            cachedPassphrase?.let { return@synchronized it.copyOf() }

            val sharedPreferences = getSafeSharedPreferences()
            var passphraseHex = sharedPreferences.getString(PREF_DB_PASSPHRASE_HEX, null)

            if (passphraseHex.isNullOrBlank()) {
                val newPassphrase = ByteArray(32)
                secureRandom.nextBytes(newPassphrase)
                passphraseHex = newPassphrase.joinToString("") { "%02x".format(it) }
                Arrays.fill(newPassphrase, 0.toByte())
                val saved = sharedPreferences.edit().putString(PREF_DB_PASSPHRASE_HEX, passphraseHex).commit()
                if (!saved) {
                    throw IllegalStateException("Không thể lưu trữ khóa cơ sở dữ liệu vào EncryptedSharedPreferences")
                }
            }

            val key = hexToBytes(passphraseHex)
            require(key.size == 32) {
                "Passphrase cơ sở dữ liệu không hợp lệ (kỳ vọng 32 bytes, thực tế ${key.size} bytes)"
            }
            cachedPassphrase = key
            key.copyOf()
        }
    }

    override fun rotateDatabasePassphrase(database: androidx.sqlite.db.SupportSQLiteDatabase): Result<ByteArray> {
        return synchronized(this) {
            try {
                // 1. Sinh passphrase ngẫu nhiên 32 bytes (256-bit) mới
                val newPassphrase = ByteArray(32)
                secureRandom.nextBytes(newPassphrase)
                val newPassphraseHex = newPassphrase.joinToString("") { "%02x".format(it) }

                // 2. Thực thi lệnh đổi khóa nguyên tử PRAGMA rekey của SQLCipher
                database.execSQL("PRAGMA rekey = \"x'$newPassphraseHex'\";")

                // 3. Cập nhật an toàn passphrase mới vào EncryptedSharedPreferences
                val sharedPreferences = getSafeSharedPreferences()
                val committed = sharedPreferences.edit()
                    .putString(PREF_DB_PASSPHRASE_HEX, newPassphraseHex)
                    .commit()
                if (!committed) {
                    Arrays.fill(newPassphrase, 0.toByte())
                    throw IllegalStateException("Không thể ghi nhận khóa mới vào EncryptedSharedPreferences sau PRAGMA rekey")
                }

                // 4. Cập nhật bộ đệm RAM trước khi xóa trắng bản cũ
                val oldPassphrase = cachedPassphrase
                cachedPassphrase = newPassphrase
                oldPassphrase?.let { Arrays.fill(it, 0.toByte()) }
                Result.success(newPassphrase.copyOf())
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }
    }

    private fun getSafeSharedPreferences(): android.content.SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            EncryptedSharedPreferences.create(
                context,
                PREFS_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Throwable) {
            // Khi cài đè hoặc khôi phục từ backup gây lệch Keystore, xóa prefs hỏng và thử khởi tạo lại 1 lần
            try {
                val prefsFile = java.io.File(context.filesDir.parent, "shared_prefs/$PREFS_FILE.xml")
                if (prefsFile.exists()) {
                    prefsFile.delete()
                }
                val dbFile = context.getDatabasePath(com.filetransfer.app.data.local.db.AppDatabase.DATABASE_NAME)
                listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                    val f = java.io.File(dbFile.absolutePath + suffix)
                    if (f.exists()) {
                        com.filetransfer.app.core.storage.saf.SafeFileDeleter.wipeAndSanitizeFile(f)
                    }
                }
                try {
                    keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                } catch (_: Throwable) {}

                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()

                EncryptedSharedPreferences.create(
                    context,
                    PREFS_FILE,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            } catch (recoveryError: Throwable) {
                // Fail-closed: tuyệt đối không fallback sang SharedPreferences plaintext hay khóa tĩnh
                throw IllegalStateException(
                    "Không thể khởi tạo EncryptedSharedPreferences từ AndroidKeyStore (fail-closed)",
                    recoveryError
                )
            }
        }
    }

    override fun deleteKey(keyAlias: String): Boolean {
        return try {
            if (keyStore.containsAlias(keyAlias)) {
                keyStore.deleteEntry(keyAlias)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            false
        }
    }

    override fun getDeviceCertificate(keyAlias: String): X509Certificate? {
        if (keyAlias == IKeyManager.DEVICE_IDENTITY_KEY_ALIAS) {
            if (!hasKey(keyAlias) || !isDeviceIdentityKeyCompatibleForMtls(keyAlias)) {
                deleteKey(keyAlias)
                generateDeviceKeyPair()
            }
        }
        return keyStore.getCertificate(keyAlias) as? X509Certificate
    }

    /**
     * Xác minh khóa định danh hiện có trong AndroidKeyStore đạt chuẩn TLS 1.3/1.2 mTLS
     * (chứng chỉ EC còn hạn, hỗ trợ SIGN và ít nhất SHA-256 + SHA-384).
     * Tránh kẹt với khóa cũ sinh trước khi nâng cấp mTLS (commit 1f8288c).
     */
    private fun isDeviceIdentityKeyCompatibleForMtls(keyAlias: String): Boolean {
        return try {
            val cert = keyStore.getCertificate(keyAlias) as? X509Certificate ?: return false
            if (cert.publicKey !is java.security.interfaces.ECPublicKey) return false
            try {
                cert.checkValidity()
            } catch (_: Exception) {
                return false
            }

            val privateKey = keyStore.getKey(keyAlias, null) as? PrivateKey ?: return false
            val keyInfo = try {
                val factory = KeyFactory.getInstance(privateKey.algorithm, ANDROID_KEYSTORE_PROVIDER)
                factory.getKeySpec(privateKey, KeyInfo::class.java)
            } catch (_: Throwable) {
                // Nếu OEM không hỗ trợ trích xuất KeyInfo, giữ khóa để tránh xoay khóa ngoài ý muốn
                return true
            }

            if ((keyInfo.purposes and KeyProperties.PURPOSE_SIGN) == 0) return false
            val digests = keyInfo.digests.toSet()
            digests.contains(KeyProperties.DIGEST_NONE) &&
                digests.contains(KeyProperties.DIGEST_SHA256) &&
                digests.contains(KeyProperties.DIGEST_SHA384)
        } catch (_: Throwable) {
            false
        }
    }

    override fun getTlsKeyManager(keyAlias: String): X509ExtendedKeyManager {
        val cert = getDeviceCertificate(keyAlias)
            ?: throw IllegalStateException("Không tìm thấy chứng chỉ X.509 cho alias: $keyAlias")
        val privateKey = keyStore.getKey(keyAlias, null) as? PrivateKey
            ?: throw IllegalStateException("Không tìm thấy PrivateKey cho alias: $keyAlias")
        return SingleEntryTlsKeyManager(keyAlias, privateKey, arrayOf(cert))
    }

    override fun getHardwareSecurityLevel(keyAlias: String): HardwareSecurityLevel {
        return try {
            val privateKey = keyStore.getKey(keyAlias, null) as? PrivateKey ?: return HardwareSecurityLevel.UNKNOWN
            val factory = KeyFactory.getInstance(privateKey.algorithm, ANDROID_KEYSTORE_PROVIDER)
            val keyInfo = factory.getKeySpec(privateKey, KeyInfo::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when (keyInfo.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> HardwareSecurityLevel.STRONGBOX
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> HardwareSecurityLevel.TEE
                    KeyProperties.SECURITY_LEVEL_SOFTWARE -> HardwareSecurityLevel.SOFTWARE
                    else -> HardwareSecurityLevel.UNKNOWN
                }
            } else {
                @Suppress("DEPRECATION")
                if (keyInfo.isInsideSecureHardware) HardwareSecurityLevel.TEE else HardwareSecurityLevel.SOFTWARE
            }
        } catch (_: Throwable) {
            HardwareSecurityLevel.UNKNOWN
        }
    }

    override fun hasKey(keyAlias: String): Boolean {
        return try {
            keyStore.containsAlias(keyAlias)
        } catch (e: Exception) {
            false
        }
    }

    private fun generateHardwareBackedEcKeyPair(keyAlias: String): PublicKey {
        val isStrongBox = isStrongBoxSupported()

        val nowMs = System.currentTimeMillis()
        val certStart = Date(nowMs - 24L * 60L * 60L * 1000L)
        val certEnd = Date(nowMs + 25L * 365L * 24L * 60L * 60L * 1000L)
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE_PROVIDER)
        try {
            val specBuilder = KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            ).apply {
                setAlgorithmParameterSpec(ECGenParameterSpec(EC_CURVE))
                setDigests(
                    KeyProperties.DIGEST_NONE,
                    KeyProperties.DIGEST_SHA256,
                    KeyProperties.DIGEST_SHA384,
                    KeyProperties.DIGEST_SHA512
                )
                setCertificateNotBefore(certStart)
                setCertificateNotAfter(certEnd)
                setUserAuthenticationRequired(false) // Cho phép ký trong background foreground service
                if (isStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    setIsStrongBoxBacked(true)
                }
            }
            kpg.initialize(specBuilder.build())
            val keyPair = kpg.generateKeyPair()
            return keyPair.public
        } catch (e: Exception) {
            // Fallback về TEE tiêu chuẩn nếu StrongBox sinh lỗi
            if (isStrongBox) {
                val fallbackSpec = KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                ).apply {
                    setAlgorithmParameterSpec(ECGenParameterSpec(EC_CURVE))
                    setDigests(
                        KeyProperties.DIGEST_NONE,
                        KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384,
                        KeyProperties.DIGEST_SHA512
                    )
                    setCertificateNotBefore(certStart)
                    setCertificateNotAfter(certEnd)
                    setUserAuthenticationRequired(false)
                }.build()
                kpg.initialize(fallbackSpec)
                return kpg.generateKeyPair().public
            }
            throw e
        }
    }

    private fun isStrongBoxSupported(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        } else {
            false
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val result = ByteArray(hex.length / 2)
        for (i in result.indices) {
            val index = i * 2
            result[i] = hex.substring(index, index + 2).toInt(16).toByte()
        }
        return result
    }
}

