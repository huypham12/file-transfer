package com.filetransfer.app.core.storage.saf

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

class VaultFileAccessTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun `import excludes overlapping exports and deletion`() {
        val folder = temp.newFolder()
        val file = File(folder, "a").apply { writeText("sensitive") }
        VaultFileAccess.acquire(file)
        try {
            assertTrue(runCatching { VaultFileAccess.acquire(file) }.isFailure)
            assertTrue(runCatching { VaultFileAccess.requireAvailable(folder) }.isFailure)
            assertFalse(SafeFileDeleter.wipeAndSanitizeFile(file))
            assertEquals("sensitive", file.readText())
        } finally { VaultFileAccess.release(file) }
        VaultFileAccess.requireAvailable(folder)
        assertTrue(SafeFileDeleter.wipeAndSanitizeFile(file))
    }
}
