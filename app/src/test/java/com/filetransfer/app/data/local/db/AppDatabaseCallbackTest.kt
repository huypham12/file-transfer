package com.filetransfer.app.data.local.db

import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Kiểm thử đảm bảo callback onOpen của AppDatabase v4 luôn kích hoạt PRAGMA foreign_keys = ON;
 * theo tiêu chuẩn an toàn CSDL Room (SDD Chương 5).
 */
class AppDatabaseCallbackTest {

    @Test
    fun testForeignKeysCallbackExecutesPragmaOnOpen() {
        val executedStatements = mutableListOf<String>()

        val proxyDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executedStatements.add(args[0] as String)
            }
            null
        } as SupportSQLiteDatabase

        AppDatabase.foreignKeysCallback.onOpen(proxyDb)

        assertTrue(
            "Phải thực thi PRAGMA foreign_keys = ON; khi mở CSDL",
            executedStatements.contains("PRAGMA foreign_keys = ON;")
        )
    }

    @Test
    fun testMigration4To5ExecutesExpectedSqlStatements() {
        val executedStatements = mutableListOf<String>()

        val proxyDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executedStatements.add(args[0] as String)
            }
            null
        } as SupportSQLiteDatabase

        AppDatabase.MIGRATION_4_5.migrate(proxyDb)

        assertTrue(
            "Phải thêm cột max_receivers vào transfer_sessions",
            executedStatements.any { it.contains("ALTER TABLE transfer_sessions ADD COLUMN max_receivers") }
        )
        assertTrue(
            "Phải thêm cột expires_at vào transfer_sessions",
            executedStatements.any { it.contains("ALTER TABLE transfer_sessions ADD COLUMN expires_at") }
        )
        assertTrue(
            "Phải thêm cột close_reason vào transfer_sessions",
            executedStatements.any { it.contains("ALTER TABLE transfer_sessions ADD COLUMN close_reason") }
        )
        assertTrue(
            "Phải tạo bảng session_receivers",
            executedStatements.any { it.contains("CREATE TABLE IF NOT EXISTS session_receivers") }
        )
    }

    @Test
    fun testMigration5To6And6To7ExecuteExpectedVaultStatements() {
        val executed5To6 = mutableListOf<String>()
        val proxyDb5To6 = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executed5To6.add(args[0] as String)
            }
            null
        } as SupportSQLiteDatabase

        AppDatabase.MIGRATION_5_6.migrate(proxyDb5To6)

        assertTrue(executed5To6.any { it.contains("CREATE TABLE IF NOT EXISTS vault_config") })
        assertTrue(executed5To6.any { it.contains("CREATE TABLE IF NOT EXISTS vault_files") })

        val executed6To7 = mutableListOf<String>()
        val proxyDb6To7 = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executed6To7.add(args[0] as String)
            }
            null
        } as SupportSQLiteDatabase

        AppDatabase.MIGRATION_6_7.migrate(proxyDb6To7)

        assertTrue(executed6To7.any { it.contains("DROP INDEX IF EXISTS index_vault_files_sourcePath") })
        assertTrue(
            executed6To7.any {
                it.contains("CREATE INDEX IF NOT EXISTS index_vault_files_sourcePath ON vault_files(sourcePath)") &&
                    !it.contains("UNIQUE")
            }
        )

        val executed7To8 = mutableListOf<String>()
        val proxyDb7To8 = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executed7To8.add(args[0] as String)
            }
            null
        } as SupportSQLiteDatabase

        AppDatabase.MIGRATION_7_8.migrate(proxyDb7To8)

        assertTrue(
            "Phải tạo bảng trusted_devices khi nâng cấp DB v7 -> v8",
            executed7To8.any { it.contains("CREATE TABLE IF NOT EXISTS trusted_devices") }
        )
    }
}

