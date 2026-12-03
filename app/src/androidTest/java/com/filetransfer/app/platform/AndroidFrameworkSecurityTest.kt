package com.filetransfer.app.platform

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.filetransfer.app.BuildConfig
import com.filetransfer.app.core.platform.preference.AppPreferencesManager
import com.filetransfer.app.core.platform.window.WindowSecurityManager
import com.filetransfer.app.core.security.biometric.BiometricAuthManager
import com.filetransfer.app.core.security.biometric.BiometricStatus
import com.filetransfer.app.core.storage.saf.FileProviderGateway
import com.filetransfer.app.core.storage.saf.StorageDirectoryManager
import com.filetransfer.app.presentation.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Kiểm thử thực tế Android Framework: FLAG_SECURE, FileProvider scope & permissions, BiometricAuthManager (P1-4 & P0-4).
 */
@RunWith(AndroidJUnit4::class)
class AndroidFrameworkSecurityTest {

    private val targetContext by lazy { InstrumentationRegistry.getInstrumentation().targetContext }

    @After
    fun tearDown() {
        AppPreferencesManager.getInstance(targetContext).setAllowScreenshots(false)
    }

    @Test
    fun testMainActivityAppliesAndTogglesFlagSecureOnRealWindow() {
        val prefs = AppPreferencesManager.getInstance(targetContext)
        prefs.setAllowScreenshots(false)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertTrue(
                    "MainActivity mặc định phải kích hoạt FLAG_SECURE chống chụp màn hình",
                    WindowSecurityManager.isFlagSecureApplied(activity)
                )

                WindowSecurityManager.clearFlagSecure(activity)
                assertFalse(WindowSecurityManager.isFlagSecureApplied(activity))

                WindowSecurityManager.applyFlagSecure(activity)
                assertTrue(WindowSecurityManager.isFlagSecureApplied(activity))
            }
        }
    }

    @Test
    fun testFileProviderGatewayAllowsCompletedDirAndBlocksSensitivePaths() {
        val dirManager = StorageDirectoryManager(targetContext)
        dirManager.ensureDirectoriesExist()

        val completedFile = File(dirManager.completedRootDir, "framework_test_doc.txt").apply {
            writeText("verified content")
        }
        val tempFile = File(dirManager.tempRootDir, "in_progress.tmp").apply {
            writeText("unverified temp")
        }
        val outgoingDir = File(targetContext.cacheDir, "outgoing_shares").apply { mkdirs() }
        val cacheFile = File(outgoingDir, "staged_leak.txt").apply {
            writeText("cache file")
        }
        val dbProbeFile = targetContext.getDatabasePath("probe_test.db").apply {
            parentFile?.mkdirs()
            writeText("db bytes")
        }

        try {
            val gateway = FileProviderGateway(targetContext)

            // 1. File hợp lệ trong transfers/completed/ phải tạo được content:// URI và gắn FLAG_GRANT_READ_URI_PERMISSION
            val intent = gateway.createViewIntent(completedFile, "text/plain")
            assertNotNull(intent.data)
            assertEquals("content", intent.data?.scheme)
            assertEquals(BuildConfig.FILE_PROVIDER_AUTHORITY, intent.data?.authority)
            assertTrue(
                "Intent mở tệp bắt buộc phải gắn FLAG_GRANT_READ_URI_PERMISSION",
                (intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0
            )

            // 2. Mọi đường dẫn ngoài transfers/completed/ bắt buộc phải bị FileProvider từ chối
            assertThrows(IllegalArgumentException::class.java) {
                gateway.getShareableUri(tempFile)
            }
            assertThrows(IllegalArgumentException::class.java) {
                gateway.getShareableUri(cacheFile)
            }
            assertThrows(IllegalArgumentException::class.java) {
                gateway.getShareableUri(dbProbeFile)
            }
        } finally {
            completedFile.delete()
            tempFile.delete()
            cacheFile.delete()
            dbProbeFile.delete()
        }
    }

    @Test
    fun testBiometricAuthManagerStatusMatchesCanAuthenticate() {
        val biometricManager = BiometricAuthManager(targetContext)
        val status = biometricManager.getBiometricStatus()
        val canAuth = biometricManager.canAuthenticate()

        val expectedCanAuth = status == BiometricStatus.AVAILABLE || status == BiometricStatus.CREDENTIAL_AVAILABLE
        assertEquals("canAuthenticate() phải nhất quán với getBiometricStatus()", expectedCanAuth, canAuth)
    }
}
