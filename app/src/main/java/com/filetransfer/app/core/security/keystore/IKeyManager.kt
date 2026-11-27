package com.filetransfer.app.core.security.keystore

import java.security.PublicKey

/**
 * Hợp đồng giao diện quản lý cặp khóa an toàn và mật mã danh tính (Key Management Contract).
 * Áp dụng nguyên lý Dependency Inversion (DIP) của Clean Architecture:
 * - Tầng ứng dụng phụ thuộc vào [IKeyManager].
 * - [AndroidKeystoreKeyManager] hiện thực hóa phần cứng an toàn TEE/StrongBox trên thiết bị Android.
 * - [SoftwareKeyManager] hiện thực hóa thuần bộ nhớ phục vụ kiểm thử tự động trên JVM độc lập.
 */
interface IKeyManager {

    companion object {
        const val DEVICE_IDENTITY_KEY_ALIAS = "filetransfer_device_identity_key"
        const val DATABASE_PASSPHRASE_ALIAS = "filetransfer_db_passphrase_key"
    }

    /**
     * Sinh cặp khóa Định danh Thiết bị ECDSA secp256r1 trong TEE / StrongBox (SDD Mục 9.1).
     */
    fun generateDeviceKeyPair(): PublicKey

    /**
     * Lấy khóa công khai theo alias.
     */
    fun getPublicKey(keyAlias: String): PublicKey?

    /**
     * Ký số dữ liệu bằng khóa riêng tư (Private Key) được bảo vệ bởi Keystore.
     * Thuật toán: SHA256withECDSA.
     */
    fun signData(keyAlias: String, data: ByteArray): ByteArray

    /**
     * Xác minh chữ ký số bằng khóa công khai (Public Key).
     * Thuật toán: SHA256withECDSA.
     */
    fun verifySignature(publicKey: PublicKey, data: ByteArray, signature: ByteArray): Boolean

    /**
     * Ký số mã token phiên chia sẻ (Session Token) phục vụ xác thực tính toàn vẹn (Non-Repudiation).
     */
    fun signSessionToken(token: String): String {
        val data = token.toByteArray(Charsets.UTF_8)
        val sigBytes = signData(DEVICE_IDENTITY_KEY_ALIAS, data)
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(sigBytes)
    }

    /**
     * Xác thực chữ ký số của mã token phiên chia sẻ.
     */
    fun verifySessionToken(token: String, signatureBase64: String, publicKey: PublicKey): Boolean {
        return try {
            val data = token.toByteArray(Charsets.UTF_8)
            val sigBytes = java.util.Base64.getUrlDecoder().decode(signatureBase64)
            verifySignature(publicKey, data, sigBytes)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Lấy hoặc sinh mới chuỗi mật khẩu 32 bytes (256-bit) cho CSDL SQLCipher.
     */
    fun getOrCreateDatabasePassphrase(): ByteArray

    /**
     * Luân chuyển chuỗi mật khẩu CSDL SQLCipher (Database Passphrase Rotation theo nguyên lý Chương 3).
     * Thực thi lệnh nguyên tử `PRAGMA rekey` để tái mã hóa toàn bộ cơ sở dữ liệu bằng passphrase mới
     * và cập nhật an toàn vào EncryptedSharedPreferences mà không làm mất dữ liệu.
     *
     * @param database Thể hiện SupportSQLiteDatabase đang mở
     * @return Result chứa ByteArray của passphrase mới nếu thành công
     */
    fun rotateDatabasePassphrase(database: androidx.sqlite.db.SupportSQLiteDatabase): Result<ByteArray>

    /**
     * Luân chuyển chuỗi mật khẩu CSDL SQLCipher thông qua đối tượng RoomDatabase.
     */
    fun rotateDatabasePassphrase(database: androidx.room.RoomDatabase): Result<ByteArray> {
        return rotateDatabasePassphrase(database.openHelper.writableDatabase)
    }

    /**
     * Xóa bỏ cặp khóa khỏi kho khóa theo alias.
     */
    fun deleteKey(keyAlias: String): Boolean

    /**
     * Kiểm tra sự tồn tại của khóa theo alias.
     */
    fun hasKey(keyAlias: String): Boolean
}
