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
}

