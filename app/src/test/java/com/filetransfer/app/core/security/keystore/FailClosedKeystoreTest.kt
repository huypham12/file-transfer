package com.filetransfer.app.core.security.keystore

import com.filetransfer.app.data.local.db.AppDatabase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.PublicKey

/**
 * Kiểm chứng cơ chế Fail-Closed của Keystore và cấu hình FileProvider (P0-1 & P0-4).
 */
class FailClosedKeystoreTest {

    private class FailingKeyManager(
        private val returnShortKey: Boolean = false
    ) : IKeyManager {
        override fun generateDeviceKeyPair(): PublicKey = throw UnsupportedOperationException()
        override fun getPublicKey(keyAlias: String): PublicKey? = null
        override fun signData(keyAlias: String, data: ByteArray): ByteArray = throw UnsupportedOperationException()
        override fun verifySignature(publicKey: PublicKey, data: ByteArray, signature: ByteArray): Boolean = false
        override fun getOrCreateDatabasePassphrase(): ByteArray {
            if (returnShortKey) return ByteArray(8)
            throw IllegalStateException("Keystore unavailable")
        }
        override fun rotateDatabasePassphrase(database: androidx.sqlite.db.SupportSQLiteDatabase): Result<ByteArray> =
            Result.failure(UnsupportedOperationException())
        override fun deleteKey(keyAlias: String): Boolean = false
        override fun hasKey(keyAlias: String): Boolean = false
    }

    private fun createStubContext(): android.content.Context =
        object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
        }

    @Test
    fun testBuildDatabaseFailsClosedWhenKeyManagerThrows() {
        val failingManager = FailingKeyManager()
        val stubContext = createStubContext()

        assertThrows(IllegalStateException::class.java) {
            AppDatabase.getInstance(stubContext, failingManager)
        }
    }

    @Test
    fun testBuildDatabaseRejectsInvalidPassphraseLength() {
        val shortKeyManager = FailingKeyManager(returnShortKey = true)
        val stubContext = createStubContext()

        assertThrows(IllegalArgumentException::class.java) {
            AppDatabase.getInstance(stubContext, shortKeyManager)
        }
    }

    @Test
    fun testFilePathsXmlRestrictsScopeToCompletedOnly() {
        val candidates = listOf(
            File("src/main/res/xml/file_paths.xml"),
            File("app/src/main/res/xml/file_paths.xml")
        )
        val filePathsXml = candidates.firstOrNull { it.exists() }
        assertTrue("file_paths.xml phải tồn tại", filePathsXml != null)

        val content = filePathsXml!!.readText()
        assertTrue("Phải khai báo đường dẫn transfers/completed/", content.contains("transfers/completed/"))
        assertFalse("Không được mở rộng path=\".\"", content.contains("path=\".\""))
        assertFalse("Không được mở cache-path", content.contains("<cache-path"))
        assertFalse("Không được mở external-files-path", content.contains("<external-files-path"))
    }
}
