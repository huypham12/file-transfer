package com.filetransfer.app.data.local.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.filetransfer.app.core.security.keystore.IKeyManager
import com.filetransfer.app.data.local.db.converter.Converters
import com.filetransfer.app.data.local.db.dao.AuditLogDao
import com.filetransfer.app.data.local.db.dao.SessionReceiverDao
import com.filetransfer.app.data.local.db.dao.TransferSessionDao
import com.filetransfer.app.data.local.db.entity.SecurityAuditLogEntity
import com.filetransfer.app.data.local.db.entity.SessionReceiverEntity
import com.filetransfer.app.data.local.db.entity.TransferSessionEntity
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/**
 * Cơ sở dữ liệu Room Database chính của ứng dụng filetransfer theo SDD Chương 5.
 * Tinh gọn quản lý các thực thể cốt lõi: TransferSessionEntity, SecurityAuditLogEntity, SessionReceiverEntity.
 * Tích hợp mã hóa toàn bộ trang 256-bit AES qua SQLCipher (Zetetic).
 */
@Database(
    entities = [
        TransferSessionEntity::class,
        SecurityAuditLogEntity::class,
        SessionReceiverEntity::class
    ],
    version = 5,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {

    abstract fun transferSessionDao(): TransferSessionDao
    abstract fun auditLogDao(): AuditLogDao
    abstract fun sessionReceiverDao(): SessionReceiverDao

    companion object {
        const val DATABASE_NAME = "filetransfer_encrypted.db"

        /**
         * Callback kích hoạt ràng buộc khóa ngoại (Foreign Key Constraints) trên SQLite.
         */
        internal val foreignKeysCallback = object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                super.onOpen(db)
                db.execSQL("PRAGMA foreign_keys = ON;")
            }
        }

        @Volatile
        private var INSTANCE: AppDatabase? = null

        /**
         * Lấy phiên bản cơ sở dữ liệu sản phẩm với mã hóa SQLCipher 256-bit.
         * Khóa passphrase lấy an toàn từ KeyManager (bảo vệ bởi Keystore TEE).
         */
        fun getInstance(context: Context, keyManager: IKeyManager): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildEncryptedDatabase(context.applicationContext, keyManager).also {
                    INSTANCE = it
                }
            }
        }

        /**
         * Khởi tạo CSDL với passphrase cụ thể.
         */
        fun getInstance(context: Context, passphrase: ByteArray): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildEncryptedDatabaseWithPassphrase(context.applicationContext, passphrase).also {
                    INSTANCE = it
                }
            }
        }

        private fun buildEncryptedDatabase(context: Context, keyManager: IKeyManager): AppDatabase {
            val passphraseBytes = keyManager.getOrCreateDatabasePassphrase()
            require(passphraseBytes.size == 32) {
                "Passphrase cơ sở dữ liệu không đạt chuẩn 256-bit (32 bytes)"
            }
            return buildEncryptedDatabaseWithPassphrase(context, passphraseBytes)
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transfer_sessions ADD COLUMN max_receivers INTEGER NOT NULL DEFAULT 5")
                db.execSQL("ALTER TABLE transfer_sessions ADD COLUMN expires_at INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE transfer_sessions ADD COLUMN close_reason TEXT DEFAULT NULL")

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS session_receivers (
                        session_id TEXT NOT NULL,
                        receiver_fingerprint TEXT NOT NULL,
                        device_model TEXT NOT NULL,
                        device_manufacturer TEXT NOT NULL,
                        status TEXT NOT NULL,
                        channel TEXT NOT NULL DEFAULT 'DIRECT_LAN',
                        bytes_transferred INTEGER NOT NULL DEFAULT 0,
                        total_bytes INTEGER NOT NULL DEFAULT 0,
                        speed_bytes_per_sec INTEGER NOT NULL DEFAULT 0,
                        connected_at INTEGER NOT NULL,
                        completed_at INTEGER DEFAULT NULL,
                        error_message TEXT DEFAULT NULL,
                        PRIMARY KEY(session_id, receiver_fingerprint),
                        FOREIGN KEY(session_id) REFERENCES transfer_sessions(session_id) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_session_receivers_session_id ON session_receivers(session_id)")
            }
        }

        init {
            try {
                System.loadLibrary("sqlcipher")
            } catch (_: Throwable) {}
        }

        private fun buildEncryptedDatabaseWithPassphrase(context: Context, passphraseBytes: ByteArray): AppDatabase {
            try {
                System.loadLibrary("sqlcipher")
            } catch (_: Throwable) {}

            val factory = SupportOpenHelperFactory(passphraseBytes)
            return Room.databaseBuilder(context, AppDatabase::class.java, DATABASE_NAME)
                .openHelperFactory(factory)
                .addCallback(foreignKeysCallback)
                .addMigrations(MIGRATION_4_5)
                .fallbackToDestructiveMigration()
                .build()
        }

        /**
         * Tạo CSDL thuần trong bộ nhớ phục vụ chạy Unit Test trên máy tính JVM
         * mà không phụ thuộc vào native library (.so) của SQLCipher.
         */
        fun createInMemory(context: Context): AppDatabase {
            return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
                .allowMainThreadQueries()
                .addCallback(foreignKeysCallback)
                .addMigrations(MIGRATION_4_5)
                .fallbackToDestructiveMigration()
                .build()
        }
    }
}
