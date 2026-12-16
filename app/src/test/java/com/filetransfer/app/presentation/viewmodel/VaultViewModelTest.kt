package com.filetransfer.app.presentation.viewmodel

import com.filetransfer.app.core.security.crypto.VaultCrypto
import com.filetransfer.app.domain.model.ExternalVaultInput
import com.filetransfer.app.domain.model.VaultExternalImportResult
import com.filetransfer.app.domain.model.VaultFile
import com.filetransfer.app.domain.model.VaultFileState
import com.filetransfer.app.domain.model.VaultFileSummary
import com.filetransfer.app.domain.model.VaultImportResult
import com.filetransfer.app.domain.model.VaultLockReason
import com.filetransfer.app.domain.model.VaultSource
import com.filetransfer.app.domain.model.VaultStatus
import com.filetransfer.app.domain.repository.IVaultRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.OutputStream

class VaultViewModelTest {

    private class FakeVaultRepository : IVaultRepository {
        override val status = MutableStateFlow(VaultStatus(configured = false, unlocked = false, lockReason = VaultLockReason.NONE))
        private var configuredPin: String? = null
        private var pickerExempt = false
        var failSourcesReload = false
        val storedFiles = mutableListOf<VaultFile>()
        val availableSources = mutableListOf<VaultSource>()

        override suspend fun initialize() {
            status.value = status.value.copy(configured = configuredPin != null)
        }

        override suspend fun setup(password: CharArray) {
            require(VaultCrypto.isValidPin(password)) { "Mã PIN kho bảo mật phải gồm đúng 6 chữ số" }
            configuredPin = String(password)
            status.value = VaultStatus(configured = true, unlocked = true, lockReason = VaultLockReason.NONE)
        }

        override suspend fun unlock(password: CharArray) {
            if (String(password) != configuredPin) {
                throw SecurityException("Mã PIN không đúng")
            }
            status.value = VaultStatus(configured = true, unlocked = true, lockReason = VaultLockReason.NONE)
        }

        override fun lock() {
            pickerExempt = false
            status.value = status.value.copy(unlocked = false, lockReason = VaultLockReason.USER_EXPLICIT)
        }

        override fun setSystemPickerInProgress(active: Boolean) {
            pickerExempt = active && status.value.unlocked
        }

        fun lockForBackground() {
            if (pickerExempt && status.value.unlocked) {
                pickerExempt = false
                return
            }
            pickerExempt = false
            if (status.value.unlocked) {
                status.value = status.value.copy(unlocked = false, lockReason = VaultLockReason.BACKGROUND_OR_SCREEN_OFF)
            }
        }

        override suspend fun changePassword(current: CharArray, replacement: CharArray) {
            require(VaultCrypto.isValidPin(replacement)) { "Mã PIN mới phải gồm đúng 6 chữ số" }
            if (String(current) != configuredPin) {
                throw SecurityException("Mã PIN hiện tại không đúng")
            }
            configuredPin = String(replacement)
        }

        override suspend fun sources(): List<VaultSource> {
            if (failSourcesReload) error("Không đọc được nguồn tệp hoàn tất")
            return if (status.value.unlocked) availableSources.toList() else emptyList()
        }

        override suspend fun files(): List<VaultFile> =
            if (status.value.unlocked) storedFiles.toList() else emptyList()

        override suspend fun fileSummaries(): List<VaultFileSummary> =
            storedFiles.map {
                VaultFileSummary(
                    id = it.id,
                    sessionId = it.sessionId,
                    relativePath = it.relativePath,
                    sourcePath = "/data/${it.relativePath}",
                    size = it.size,
                    state = it.state,
                    isExternal = it.isExternal
                )
            }

        override suspend fun sessionCounts(): Map<String, Int> =
            storedFiles.filter { !it.isExternal && it.state == VaultFileState.READY }.groupingBy { it.sessionId }.eachCount()

        override suspend fun importFile(source: VaultSource): VaultImportResult {
            availableSources.removeIf { it.path == source.path }
            storedFiles.add(VaultFile("id-${storedFiles.size + 1}", source.sessionId, source.relativePath, source.size, VaultFileState.READY))
            return VaultImportResult(source, true, "Đã chuyển vào kho bảo mật")
        }

        override suspend fun importExternalFile(input: ExternalVaultInput): VaultExternalImportResult {
            storedFiles.add(
                VaultFile(
                    id = "ext-${storedFiles.size + 1}",
                    sessionId = "__device__",
                    relativePath = input.displayName,
                    size = input.size,
                    state = VaultFileState.READY,
                    isExternal = true
                )
            )
            return VaultExternalImportResult(input.displayName, true, "Đã mã hóa vào Kho bảo mật")
        }

        override suspend fun retryCleanup(id: String) {}
        override suspend fun preparePreview(id: String): String = ""
        override suspend fun export(id: String, output: OutputStream) {}
        override suspend fun delete(id: String) {
            storedFiles.removeIf { it.id == id }
        }

        override suspend fun reset() {
            if (!status.value.unlocked) {
                throw SecurityException("Cần mở khóa Kho bảo mật trước khi đặt lại")
            }
            configuredPin = null
            storedFiles.clear()
            status.value = VaultStatus(configured = false, unlocked = false, lockReason = VaultLockReason.NONE)
        }
    }

    @Test
    fun setupWith6DigitPinAndImportUpdatesSessionCounts() = runBlocking {
        val repo = FakeVaultRepository()
        val source = VaultSource("sess_1", "/data/completed/doc.pdf", "doc.pdf", 2048L)
        repo.availableSources.add(source)

        val vm = VaultViewModel(repo, customScope = CoroutineScope(Dispatchers.Unconfined))

        vm.setup("12345".toCharArray())
        assertFalse(vm.status.value.configured)
        assertTrue(vm.ui.value.isErrorFeedback)

        vm.setup("246810".toCharArray())
        assertTrue(vm.status.value.configured)
        assertTrue(vm.status.value.unlocked)
        assertEquals(1, vm.ui.value.sources.size)

        vm.importFiles(listOf(source))
        assertEquals(0, vm.ui.value.sources.size)
        assertEquals(1, vm.ui.value.files.size)
        assertEquals(1, vm.ui.value.sessionCounts["sess_1"])
        assertEquals(1, vm.ui.value.sessionFiles["sess_1"]?.size)
        assertFalse(vm.ui.value.isErrorFeedback)

        vm.changePassword("246810".toCharArray(), "11223".toCharArray())
        assertTrue(vm.ui.value.isErrorFeedback)

        vm.changePassword("246810".toCharArray(), "654321".toCharArray())
        assertFalse(vm.ui.value.isErrorFeedback)

        vm.lock()
        assertFalse(vm.status.value.unlocked)
        assertNull(vm.ui.value.autoLockNotice)
        assertEquals(1, vm.ui.value.sessionCounts["sess_1"])
    }

    @Test
    fun importExternalFiles_addsFilesWithoutChangingTransferSessionCounts() = runBlocking {
        val repo = FakeVaultRepository()
        val vm = VaultViewModel(repo, customScope = CoroutineScope(Dispatchers.Unconfined))
        vm.setup("123456".toCharArray())

        vm.importExternalFiles(
            listOf(
                ExternalVaultInput("secret_photo.jpg", 4096L) { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            )
        )

        assertEquals(1, vm.ui.value.files.size)
        assertTrue(vm.ui.value.files.first().isExternal)
        assertTrue(vm.ui.value.sessionCounts.isEmpty())
        assertFalse(vm.ui.value.isErrorFeedback)
        assertTrue(vm.ui.value.feedback!!.contains("Bản gốc trên thiết bị vẫn còn"))
    }

    @Test
    fun backgroundLock_setsFriendlyNoticeAndClearsOnUnlock() = runBlocking {
        val repo = FakeVaultRepository()
        val vm = VaultViewModel(repo, customScope = CoroutineScope(Dispatchers.Unconfined))
        vm.setup("123456".toCharArray())

        repo.lockForBackground()
        assertFalse(vm.status.value.unlocked)
        assertNotNull(vm.ui.value.autoLockNotice)

        vm.unlock("123456".toCharArray())
        assertTrue(vm.status.value.unlocked)
        assertNull(vm.ui.value.autoLockNotice)
    }

    @Test
    fun systemPickerExemption_keepsVaultUnlockedOnceThenLocksNormally() = runBlocking {
        val repo = FakeVaultRepository()
        val vm = VaultViewModel(repo, customScope = CoroutineScope(Dispatchers.Unconfined))
        vm.setup("123456".toCharArray())

        vm.onSystemPickerLaunched()
        repo.lockForBackground()
        assertTrue(vm.status.value.unlocked)
        assertNull(vm.ui.value.autoLockNotice)

        vm.onSystemPickerFinished()
        repo.lockForBackground()
        assertFalse(vm.status.value.unlocked)
        assertNotNull(vm.ui.value.autoLockNotice)
    }

    @Test
    fun unlock_marksSourcesLoadedAndSurfacesReloadFailureExplicitly() = runBlocking {
        val repo = FakeVaultRepository()
        val vm = VaultViewModel(repo, customScope = CoroutineScope(Dispatchers.Unconfined))
        vm.setup("123456".toCharArray())
        assertTrue(vm.ui.value.sourcesLoaded)

        vm.lock()
        assertFalse(vm.ui.value.sourcesLoaded)

        repo.failSourcesReload = true
        vm.unlock("123456".toCharArray())
        assertTrue(vm.status.value.unlocked)
        assertTrue(vm.ui.value.sourcesLoaded)
        assertTrue(vm.ui.value.isErrorFeedback)
        assertEquals("Không đọc được nguồn tệp hoàn tất", vm.ui.value.feedback)
        assertFalse(vm.ui.value.busy)
    }

    @Test
    fun reset_whenVaultLocked_isRejectedAndPreservesVaultData() = runBlocking {
        val repo = FakeVaultRepository()
        val source = VaultSource("sess_locked_reset", "/data/completed/private.pdf", "private.pdf", 1024L)
        repo.availableSources.add(source)
        val vm = VaultViewModel(repo, customScope = CoroutineScope(Dispatchers.Unconfined))

        vm.setup("123456".toCharArray())
        vm.importFiles(listOf(source))
        vm.lock()
        assertFalse(vm.status.value.unlocked)
        assertEquals(1, repo.storedFiles.size)

        vm.reset()

        assertTrue("Đặt lại khi đang khóa phải bị từ chối", vm.ui.value.isErrorFeedback)
        assertTrue(vm.status.value.configured)
        assertFalse(vm.status.value.unlocked)
        assertEquals("Dữ liệu trong kho phải còn nguyên vẹn khi chưa mở khóa", 1, repo.storedFiles.size)
    }

    @Test
    fun reset_whenVaultUnlocked_clearsVaultSuccessfully() = runBlocking {
        val repo = FakeVaultRepository()
        val source = VaultSource("sess_unlocked_reset", "/data/completed/private.pdf", "private.pdf", 1024L)
        repo.availableSources.add(source)
        val vm = VaultViewModel(repo, customScope = CoroutineScope(Dispatchers.Unconfined))

        vm.setup("123456".toCharArray())
        vm.importFiles(listOf(source))
        vm.lock()
        vm.unlock("123456".toCharArray())
        assertTrue(vm.status.value.unlocked)

        vm.reset()

        assertFalse(vm.ui.value.isErrorFeedback)
        assertFalse(vm.status.value.configured)
        assertFalse(vm.status.value.unlocked)
        assertTrue(repo.storedFiles.isEmpty())
    }
}
