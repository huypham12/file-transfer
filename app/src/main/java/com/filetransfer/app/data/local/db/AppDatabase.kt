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
import com.filetransfer.app.data.local.db.dao.TrustedDeviceDao
import com.filetransfer.app.data.local.db.entity.SecurityAuditLogEntity
import com.filetransfer.app.data.local.db.entity.SessionReceiverEntity
import com.filetransfer.app.data.local.db.entity.TransferSessionEntity
import com.filetransfer.app.data.local.db.entity.TrustedDeviceEntity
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
        SessionReceiverEntity::class,
        TrustedDeviceEntity::class,
        com.filetransfer.app.data.local.db.entity.VaultConfigEntity::class,
        com.filetransfer.app.data.local.db.entity.VaultFileEntity::class
    ],
    version = 10,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {

    abstract fun vaultDao(): com.filetransfer.app.data.local.db.dao.VaultDao

    abstract fun transferSessionDao(): TransferSessionDao
    abstract fun auditLogDao(): AuditLogDao
    abstract fun sessionReceiverDao(): SessionReceiverDao
    abstract fun trustedDeviceDao(): TrustedDeviceDao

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

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS vault_config (id INTEGER NOT NULL PRIMARY KEY, version INTEGER NOT NULL, salt BLOB NOT NULL, iterations INTEGER NOT NULL, wrappedMaster BLOB NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS vault_files (id TEXT NOT NULL PRIMARY KEY, sessionId TEXT NOT NULL, sourcePath TEXT NOT NULL, relativePath TEXT NOT NULL, size INTEGER NOT NULL, sourceModifiedAt INTEGER NOT NULL, sha256 TEXT NOT NULL, wrappedKeyset BLOB NOT NULL, state TEXT NOT NULL, createdAt INTEGER NOT NULL, formatVersion INTEGER NOT NULL)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_vault_files_sourcePath ON vault_files(sourcePath)")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS index_vault_files_sourcePath")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_vault_files_sourcePath ON vault_files(sourcePath)")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS trusted_devices (
                        fingerprint TEXT NOT NULL PRIMARY KEY,
                        device_model TEXT NOT NULL,
                        manufacturer TEXT NOT NULL,
                        alias TEXT NOT NULL,
                        trusted_at INTEGER NOT NULL,
                        last_connected_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transfer_sessions ADD COLUMN relay_client_id TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transfer_sessions ADD COLUMN exported_to_downloads INTEGER NOT NULL DEFAULT 0")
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
                .addMigrations(MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
                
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
                .addMigrations(MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
                
                .build()
        }
    }
}
