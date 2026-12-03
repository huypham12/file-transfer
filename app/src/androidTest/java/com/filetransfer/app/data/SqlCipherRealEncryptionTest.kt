package com.filetransfer.app.data

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.filetransfer.app.core.security.keystore.AndroidKeystoreKeyManager
import com.filetransfer.app.data.local.db.AppDatabase
import com.filetransfer.app.data.local.db.entity.SecurityAuditLogEntity
import com.filetransfer.app.data.local.db.entity.TransferSessionEntity
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferType
import kotlinx.coroutines.runBlocking
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Kiểm thử thực tế mã hóa đĩa SQLCipher + Room trên thiết bị/Emulator Android (P1-2).
 */
@RunWith(AndroidJUnit4::class)
class SqlCipherRealEncryptionTest {

    private val targetContext by lazy { InstrumentationRegistry.getInstrumentation().targetContext }
    private val testDbName = "test_sqlcipher_real_verify.db"
    private lateinit var dbFile: File

    @Before
    fun setUp() {
        System.loadLibrary("sqlcipher")
        dbFile = targetContext.getDatabasePath(testDbName)
        deleteDbFiles()
    }

    @After
    fun tearDown() {
        deleteDbFiles()
    }

    private fun deleteDbFiles() {
        listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
            val f = File(dbFile.absolutePath + suffix)
            if (f.exists()) f.delete()
        }
    }

    private fun openEncryptedDb(passphrase: ByteArray): AppDatabase {
        return Room.databaseBuilder(targetContext, AppDatabase::class.java, testDbName)
            .openHelperFactory(SupportOpenHelperFactory(passphrase))
            .addCallback(AppDatabase.foreignKeysCallback)
            .build()
    }

    @Test
    fun testSqlCipherEncryptsDatabaseFileAndRejectsPlainSqliteOrWrongPassphrase(): Unit = runBlocking {
        val keyManager = AndroidKeystoreKeyManager(targetContext)
        val validPassphrase = keyManager.getOrCreateDatabasePassphrase()
        assertEquals(32, validPassphrase.size)

        // 1. Ghi dữ liệu nhạy cảm qua Room + SQLCipher
        val db = openEncryptedDb(validPassphrase)
        val sessionId = "sqlcipher_verify_session_01"
        db.transferSessionDao().insertSession(
            TransferSessionEntity(
                sessionId = sessionId,
                sessionToken = "top_secret_token_should_not_be_plaintext",
                direction = TransferDirection.SENDER.name,
                channel = TransferChannel.DIRECT_LAN.name,
                peerDeviceModel = "Pixel Test",
                peerFingerprint = "fp_test",
                approvalMode = ApprovalMode.MANUAL_APPROVAL.name,
                transferType = TransferType.SINGLE_FILE.name,
                manifestJson = "[]",
                totalBytes = 1024L,
                confirmedOffset = 0L,
                tempFilePath = "",
                expectedSha256 = "",
                status = SessionStatus.PENDING.name,
                errorCode = null,
                startedAt = System.currentTimeMillis(),
                completedAt = null
            )
        )
        db.auditLogDao().insertLog(
            SecurityAuditLogEntity(
                sessionId = sessionId,
                timestamp = System.currentTimeMillis(),
                eventType = AuditEventType.SESSION_CREATED.name,
                actorDevice = "Pixel Test",
                channel = TransferChannel.DIRECT_LAN.name,
                severity = AuditSeverity.INFO.name,
                details = "SQLCipher real encryption test"
            )
        )
        db.close()

        assertTrue("Tệp DB phải tồn tại trên đĩa", dbFile.exists())

        // 2. Kiểm tra header 16 byte đầu tiên không phải SQLite plaintext
        val rawBytes = dbFile.readBytes()
        assertTrue(rawBytes.size >= 16)
        val headerString = String(rawBytes.copyOfRange(0, 15), StandardCharsets.US_ASCII)
        assertFalse("Header DB mã hóa không được là 'SQLite format 3'", headerString == "SQLite format 3")

        val rawText = String(rawBytes, StandardCharsets.ISO_8859_1)
        assertFalse("Token bí mật không được xuất hiện dạng rõ trong file DB", rawText.contains("top_secret_token_should_not_be_plaintext"))

        // 3. Mở bằng SQLite thuần của Android OS phải thất bại
        try {
            val plainSqlite = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            plainSqlite.rawQuery("SELECT count(*) FROM transfer_sessions", null).use { cursor ->
                cursor.moveToFirst()
            }
            plainSqlite.close()
            fail("SQLite thuần không được phép đọc dữ liệu từ DB mã hóa SQLCipher")
        } catch (_: Exception) {
            assertTrue(true)
        }

        // 4. Mở bằng passphrase sai phải thất bại
        val wrongPassphrase = ByteArray(32) { 0x11.toByte() }
        val wrongDb = openEncryptedDb(wrongPassphrase)
        try {
            wrongDb.transferSessionDao().getSessionById(sessionId)
            fail("Passphrase sai không được phép mở và đọc bảng transfer_sessions")
        } catch (_: Exception) {
            assertTrue(true)
        } finally {
            try { wrongDb.close() } catch (_: Exception) {}
        }

        // 5. Mở lại bằng passphrase đúng phải đọc lại toàn vẹn dữ liệu
        val reopenedDb = openEncryptedDb(validPassphrase)
        try {
            val loaded = reopenedDb.transferSessionDao().getSessionById(sessionId)
            assertNotNull("Mở lại bằng passphrase đúng phải đọc được phiên đã lưu", loaded)
            assertEquals("top_secret_token_should_not_be_plaintext", loaded?.sessionToken)
        } finally {
            reopenedDb.close()
        }
    }
}
