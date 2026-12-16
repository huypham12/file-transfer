package com.filetransfer.app.data.repository

import android.content.Context
import android.os.SystemClock
import android.system.Os
import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.security.crypto.VaultCrypto
import com.filetransfer.app.core.security.keystore.VaultDeviceKey
import com.filetransfer.app.core.security.sanitizer.SafeLogger
import com.filetransfer.app.core.storage.saf.SafeFileDeleter
import com.filetransfer.app.core.storage.saf.VaultFileAccess
import com.filetransfer.app.data.local.db.dao.VaultDao
import com.filetransfer.app.data.local.db.entity.*
import com.filetransfer.app.domain.model.*
import com.filetransfer.app.domain.repository.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.*
import java.security.MessageDigest
import java.util.UUID

/** Journaled, local-only imports. Filesystem and SQLite commits are deliberately separate. */
class VaultRepositoryImpl(
    context: Context,
    private val dao: VaultDao,
    private val transfers: ITransferRepository,
    private val deviceKey: VaultDeviceKey
) : IVaultRepository {
    companion object {
        const val EXTERNAL_SESSION_ID = "__device__"
        private const val EXTERNAL_SOURCE_PREFIX = "external://"
        @Volatile private var instance: VaultRepositoryImpl? = null
        fun getInstance(context: Context, dao: VaultDao, transfers: ITransferRepository): VaultRepositoryImpl =
            instance ?: synchronized(this) {
                instance ?: VaultRepositoryImpl(context.applicationContext, dao, transfers, VaultDeviceKey()).also { instance = it }
            }
    }
    private val app = context.applicationContext
    private val root = File(app.filesDir, AppConstants.StorageDirectory.VAULT)
    private val completed = File(
        app.filesDir,
        "${AppConstants.StorageDirectory.TRANSFERS}/${AppConstants.StorageDirectory.COMPLETED}"
    )
    private val completedCanonical: File by lazy { completed.canonicalFile }
    private val previewDir = File(app.filesDir, AppConstants.StorageDirectory.VAULT_PREVIEW)
    private val gate = Mutex()
    private val keyLock = Any()
    private var master: ByteArray? = null
    private var epoch = 0L
    private var failedAttempts = 0
    private var nextAttempt = 0L
    private var previewLeaseUntil = 0L
    private var previewGeneration = 0L
    private var pickerExemptionExpiresAt = 0L
    private val _status = MutableStateFlow(VaultStatus())
    override val status = _status.asStateFlow()
    private val _vaultRevision = MutableStateFlow(0L)
    override val vaultRevision = _vaultRevision.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var initialized = false

    private fun bumpRevision() {
        _vaultRevision.value = _vaultRevision.value + 1L
    }

    private fun cipherFile(id: String) = File(root, "$id.enc")
    private fun pendingFile(id: String) = File(root, "$id.pending")
    private fun cleanupFile(id: String) = File(root, "$id.cleanup")
    private fun masterAad() = "filetransfer:vault:master:1".toByteArray()
    private fun snapshot(): Pair<ByteArray, Long> = synchronized(keyLock) {
        (master?.copyOf() ?: error("Kho bảo mật đã khóa")) to epoch
    }
    private fun requireEpoch(value: Long) {
        synchronized(keyLock) { check(master != null && epoch == value) { "Kho bảo mật đã khóa" } }
    }
    private suspend fun checkpoint(value: Long) {
        currentCoroutineContext().ensureActive()
        requireEpoch(value)
    }

    override suspend fun initialize() = withContext(Dispatchers.IO) {
        gate.withLock {
            root.mkdirs()
            if (!initialized) { clearPreviews(); initialized = true }
            _status.value = VaultStatus(dao.config() != null, status.value.unlocked)
            // IMPORTING is never allowed to delete a source, even if rename completed before a crash.
            for (row in dao.files().filter { it.state == VaultFileState.IMPORTING.name }) {
                check(!cleanupFile(row.id).exists()) { "Journal kho bảo mật không nhất quán" }
                deleteChecked(pendingFile(row.id)); deleteChecked(cipherFile(row.id))
                dao.delete(row.id)
                bumpRevision()
            }
            for (row in dao.files().filter { it.state == VaultFileState.DELETING.name }) {
                deleteChecked(cipherFile(row.id)); deleteChecked(pendingFile(row.id)); dao.delete(row.id)
                bumpRevision()
            }
        }
    }

    private fun wrapMaster(password: CharArray, key: ByteArray): VaultConfigEntity {
        val salt = VaultCrypto.random(16)
        val derived = VaultCrypto.derive(password, salt, VaultCrypto.KDF_ITERATIONS)
        return try {
            val sealed = VaultCrypto.seal(derived, key, masterAad())
            try { VaultConfigEntity(salt = salt, iterations = VaultCrypto.KDF_ITERATIONS, wrappedMaster = deviceKey.wrap(sealed)) }
            finally { sealed.fill(0) }
        } finally { derived.fill(0) }
    }

    override suspend fun setup(password: CharArray) = withContext(Dispatchers.IO) {
        try {
            gate.withLock {
                require(VaultCrypto.isValidPin(password)) { "Mã PIN kho bảo mật phải gồm đúng ${VaultCrypto.PIN_LENGTH} chữ số" }
                check(dao.config() == null && dao.files().isEmpty()) { "Kho bảo mật đã tồn tại" }
                val key = VaultCrypto.random(32)
                try {
                    val generation = synchronized(keyLock) { epoch }
                    dao.saveConfig(wrapMaster(password, key))
                    synchronized(keyLock) {
                        if (epoch == generation) { master = key.copyOf(); _status.value = VaultStatus(true, true, VaultLockReason.NONE) }
                        else _status.value = VaultStatus(true, false, VaultLockReason.USER_EXPLICIT)
                    }
                } finally { key.fill(0) }
            }
        } finally { password.fill('\u0000') }
    }

    private fun decryptMaster(config: VaultConfigEntity, password: CharArray): ByteArray {
        check(config.version == 1) { "Phiên bản kho bảo mật chưa được hỗ trợ" }
        val sealed = deviceKey.unwrap(config.wrappedMaster)
        val derived = VaultCrypto.derive(password, config.salt, config.iterations)
        return try { VaultCrypto.open(derived, sealed, masterAad()) }
        finally { derived.fill(0); sealed.fill(0) }
    }

    override suspend fun unlock(password: CharArray) = withContext(Dispatchers.IO) {
        try {
            gate.withLock {
                check(SystemClock.elapsedRealtime() >= nextAttempt) { "Thử lại sau ít giây" }
                val generation = synchronized(keyLock) { epoch }
                val config = dao.config() ?: error("Chưa thiết lập kho bảo mật")
                check(config.version != 0) { "Lần đặt lại kho chưa hoàn tất. Hãy chọn Đặt lại kho để tiếp tục." }
                val key = try { decryptMaster(config, password) } catch (e: Exception) {
                    failedAttempts++
                    nextAttempt = SystemClock.elapsedRealtime() + minOf(
                        AppConstants.Timeout.UNLOCK_BACKOFF_MAX_MS,
                        AppConstants.Timeout.UNLOCK_BACKOFF_BASE_MS shl minOf(failedAttempts, 5)
                    )
                    throw SecurityException("Mã PIN không đúng hoặc khóa thiết bị đã thay đổi.")
                }
                try {
                    synchronized(keyLock) {
                        check(epoch == generation) { "Ứng dụng đã khóa kho. Vui lòng mở lại." }
                        master?.fill(0); master = key.copyOf()
                        _status.value = VaultStatus(true, true, VaultLockReason.NONE)
                    }
                    if (config.iterations != VaultCrypto.KDF_ITERATIONS) {
                        runCatching { dao.saveConfig(wrapMaster(password, key)) }
                    }
                    failedAttempts = 0; nextAttempt = 0
                } finally { key.fill(0) }
                recover()
            }
        } finally { password.fill('\u0000') }
    }

    override fun lock() = lockInternal(false)

    override fun setSystemPickerInProgress(active: Boolean) {
        synchronized(keyLock) {
            pickerExemptionExpiresAt = if (active && master != null) {
                SystemClock.elapsedRealtime() + VaultCrypto.PREVIEW_TTL_MS
            } else {
                0L
            }
        }
    }

    // External viewers need the already verified preview URI, never a live master key.
    // Its lease still expires in five minutes; explicit lock/screen-off revokes immediately.
    fun lockForBackground() {
        val exempt = synchronized(keyLock) {
            val allowed = master != null && SystemClock.elapsedRealtime() <= pickerExemptionExpiresAt
            pickerExemptionExpiresAt = 0L
            allowed
        }
        if (!exempt) {
            lockInternal(true)
        }
    }

    private fun lockInternal(allowPreviewLease: Boolean) {
        synchronized(keyLock) {
            epoch++
            pickerExemptionExpiresAt = 0L
            val wasUnlocked = master != null
            master?.fill(0); master = null
            val reason = when {
                wasUnlocked && allowPreviewLease -> VaultLockReason.BACKGROUND_OR_SCREEN_OFF
                wasUnlocked -> VaultLockReason.USER_EXPLICIT
                else -> status.value.lockReason
            }
            _status.value = status.value.copy(unlocked = false, lockReason = reason)
        }
        if (!allowPreviewLease || SystemClock.elapsedRealtime() >= previewLeaseUntil) {
            scope.launch { gate.withLock { clearPreviews() } }
        }
    }

    override suspend fun changePassword(current: CharArray, replacement: CharArray) = withContext(Dispatchers.IO) {
        try {
            gate.withLock {
                val (_, generation) = snapshot().also { it.first.fill(0) }
                require(VaultCrypto.isValidPin(replacement)) { "Mã PIN mới phải gồm đúng ${VaultCrypto.PIN_LENGTH} chữ số" }
                check(SystemClock.elapsedRealtime() >= nextAttempt) { "Thử lại sau ít giây" }
                val key = try { decryptMaster(dao.config() ?: error("Chưa thiết lập"), current) }
                catch (e: Exception) {
                    nextAttempt = SystemClock.elapsedRealtime() + 30_000L
                    throw SecurityException("Mã PIN hiện tại không đúng")
                }
                try {
                    checkpoint(generation)
                    dao.saveConfig(wrapMaster(replacement, key))
                    Unit
                }
                finally { key.fill(0) }
            }
        } finally { current.fill('\u0000'); replacement.fill('\u0000') }
    }

    private fun isSymlink(file: File): Boolean =
        (Os.lstat(file.path).st_mode and 0xF000) == 0xA000

    private fun safeSource(path: String): File {
        val base = completedCanonical
        val canonical = File(path).canonicalFile
        require(canonical.path.startsWith(base.path + File.separator)) {
            "Đường dẫn nguồn không hợp lệ"
        }
        val relSegments = canonical.relativeTo(base).invariantSeparatorsPath
            .split('/')
            .filter { it.isNotBlank() }
        var current = base
        for (segment in relSegments) {
            current = File(current, segment)
            require(!isSymlink(current)) { "Không cho phép symbolic link trong thư mục tệp nhận" }
        }
        require((Os.lstat(canonical.path).st_mode and 0xF000) == 0x8000) { "Nguồn phải là tệp thường" }
        return canonical
    }

    override suspend fun sources(): List<VaultSource> = withContext(Dispatchers.IO) {
        val owned = dao.files()
            .filter { it.state != VaultFileState.READY.name }
            .flatMap { row ->
                listOfNotNull(row.sourcePath, runCatching { File(row.sourcePath).canonicalPath }.getOrNull())
            }
            .toSet()
        val result = linkedMapOf<String, VaultSource>()
        // Read the existing public repository contract; do not expose DAOs to presentation.
        val sessions = transfers.getAllSessions().first()
        for (session in sessions.filter {
                it.direction == TransferDirection.RECEIVER &&
                    (it.status == SessionStatus.COMPLETED || it.status == SessionStatus.PARTIALLY_COMPLETED)
            }
        ) {
            val source = resolveCompletedSource(session) ?: continue
            val candidates = if (source.isDirectory) {
                source.walkTopDown().onEnter { dir ->
                    dir.canonicalFile.path.startsWith(completedCanonical.path + File.separator) &&
                        runCatching { !isSymlink(dir) }.getOrDefault(false)
                }.filter { it.isFile }.toList()
            } else {
                listOf(source)
            }
            for (file in candidates) {
                if (file.absolutePath in owned || file.canonicalPath in owned) continue
                val safe = try {
                    safeSource(file.path)
                } catch (e: Exception) {
                    SafeLogger.w("VaultRepository", "Bỏ qua nguồn Vault không hợp lệ (${session.sessionId}): ${e.message}")
                    null
                } ?: continue
                val relative = if (source.isDirectory) {
                    source.name + "/" + safe.relativeTo(source).invariantSeparatorsPath
                } else {
                    safe.name
                }
                result.putIfAbsent(safe.path, VaultSource(session.sessionId, safe.path, relative, safe.length()))
            }
        }
        result.values.toList()
    }

    private fun resolveCompletedSource(session: TransferSession): File? {
        val base = completedCanonical
        if (session.tempFilePath.isNotBlank()) {
            val f = File(session.tempFilePath)
            if (f.exists()) {
                val fc = runCatching { f.canonicalFile }.getOrNull()
                if (fc != null && (fc == base || fc.path.startsWith(base.path + File.separator))) {
                    return fc
                }
                SafeLogger.w(
                    "VaultRepository",
                    "tempFilePath nằm ngoài completed/ cho phiên ${session.sessionId}: ${f.name}"
                )
            }
        }
        val manifestName = runCatching {
            val array = org.json.JSONArray(session.manifestJson)
            if (array.length() > 0) {
                val obj = array.getJSONObject(0)
                val relPath = obj.optString("relativePath")
                if (relPath.isNotBlank()) relPath else obj.optString("fileName")
            } else null
        }.getOrNull()
        if (!manifestName.isNullOrBlank()) {
            val f = File(base, manifestName)
            if (f.exists()) {
                val fc = runCatching { f.canonicalFile }.getOrNull()
                if (fc != null && (fc == base || fc.path.startsWith(base.path + File.separator))) {
                    return fc
                }
            }
        }
        return null
    }

    override suspend fun files(): List<VaultFile> = withContext(Dispatchers.IO) {
        if (!status.value.unlocked) emptyList() else dao.files().map {
            VaultFile(
                id = it.id,
                sessionId = it.sessionId,
                relativePath = it.relativePath,
                size = it.size,
                state = VaultFileState.valueOf(it.state),
                isExternal = it.sessionId == EXTERNAL_SESSION_ID,
                createdAt = it.createdAt
            )
        }
    }

    override suspend fun fileSummaries(): List<VaultFileSummary> = withContext(Dispatchers.IO) {
        dao.files()
            .filter { it.state != VaultFileState.IMPORTING.name && it.state != VaultFileState.DELETING.name }
            .map {
                VaultFileSummary(
                    id = it.id,
                    sessionId = it.sessionId,
                    relativePath = it.relativePath,
                    sourcePath = it.sourcePath,
                    size = it.size,
                    state = VaultFileState.valueOf(it.state),
                    isExternal = it.sessionId == EXTERNAL_SESSION_ID
                )
            }
    }

    override suspend fun sessionCounts(): Map<String, Int> = withContext(Dispatchers.IO) {
        dao.files()
            .filter {
                it.sessionId != EXTERNAL_SESSION_ID &&
                    it.state != VaultFileState.IMPORTING.name &&
                    it.state != VaultFileState.DELETING.name
            }
            .groupingBy { it.sessionId }
            .eachCount()
    }

    private suspend fun digest(input: InputStream, generation: Long, sink: OutputStream? = null): Pair<String, Long> {
        val md = MessageDigest.getInstance(AppConstants.Crypto.HASH_SHA256)
        val buffer = ByteArray(VaultCrypto.BUFFER_BYTES)
        var size = 0L
        try {
            while (true) {
                checkpoint(generation)
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                md.update(buffer, 0, count); sink?.write(buffer, 0, count); size += count
            }
            return md.digest().joinToString("") { "%02x".format(it) } to size
        } finally { buffer.fill(0) }
    }

    private suspend fun verify(row: VaultFileEntity, key: ByteArray, generation: Long) {
        check(row.formatVersion == VaultCrypto.FORMAT_VERSION)
        val raw = VaultCrypto.open(key, row.wrappedKeyset, VaultCrypto.aad(row.id))
        try {
            val actual = cipherFile(row.id).inputStream().use { input ->
                VaultCrypto.streaming(raw).newDecryptingStream(input, VaultCrypto.aad(row.id)).use { digest(it, generation) }
            }
            check(actual.first == row.sha256 && actual.second == row.size) { "Bản mã bị hỏng hoặc không đầy đủ" }
        } finally { raw.fill(0) }
    }

    override suspend fun importFile(source: VaultSource): VaultImportResult = withContext(Dispatchers.IO) {
        gate.withLock {
            val (key, generation) = snapshot()
            var acquiredFile: File? = null
            var acquired = false
            try {
                check(sources().any { it == source }) { "Tệp không còn hợp lệ hoặc đã được chuyển" }
                val file = safeSource(source.path)
                acquiredFile = file
                VaultFileAccess.acquire(file); acquired = true
                root.mkdirs()
                // Tink record overhead plus header; checked per file, not per selected batch.
                val overhead = ((file.length() / (1024 * 1024)) + 2) * 64
                check(root.usableSpace >= file.length() + overhead + com.filetransfer.app.core.constant.AppConstants.FlowControl.DISK_SAFETY_MARGIN_BYTES) { "Không đủ dung lượng để tạo bản mã an toàn" }
                val id = UUID.randomUUID().toString()
                val raw = VaultCrypto.newKeyset()
                var row = VaultFileEntity(id, source.sessionId, file.path, source.relativePath, file.length(), file.lastModified(), "",
                    VaultCrypto.seal(key, raw, VaultCrypto.aad(id)), VaultFileState.IMPORTING.name, System.currentTimeMillis())
                dao.insert(row)
                try {
                    val actual = FileOutputStream(pendingFile(id)).use { output ->
                        // Keep fd open for fsync after Tink closes/finalizes its wrapper.
                        val nonClosing = object : FilterOutputStream(output) {
                            override fun close() { flush() }
                            override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len) }
                        }
                        val value = VaultCrypto.streaming(raw).newEncryptingStream(nonClosing, VaultCrypto.aad(id)).use { encrypted ->
                            file.inputStream().use { digest(it, generation, encrypted) }
                        }
                        output.fd.sync(); value
                    }
                    check(actual.second == row.size && file.lastModified() == row.sourceModifiedAt) { "Nguồn đã thay đổi khi mã hóa" }
                    check(pendingFile(id).renameTo(cipherFile(id))) { "Không thể hoàn tất bản mã" }
                    row = row.copy(sha256 = actual.first)
                    verify(row, key, generation)
                    val sourceHash = file.inputStream().use { digest(it, generation) }
                    check(sourceHash.first == row.sha256 && sourceHash.second == row.size && file.lastModified() == row.sourceModifiedAt) { "Nguồn đã thay đổi" }
                    checkpoint(generation)
                    row = row.copy(state = VaultFileState.VERIFIED.name)
                    dao.update(row)
                    cleanup(row, key, generation)
                    val ready = dao.file(id)?.state == VaultFileState.READY.name
                    VaultImportResult(source, ready, if (ready) "Đã chuyển vào kho bảo mật" else "Đã mã hóa nhưng chưa xóa được bản thường")
                } finally { raw.fill(0) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                VaultImportResult(source, false, e.message ?: "Chưa chuyển được tệp")
            } finally {
                key.fill(0)
                if (acquired) VaultFileAccess.release(acquiredFile!!)
            }
        }
    }

    override suspend fun importExternalFile(input: ExternalVaultInput): VaultExternalImportResult = withContext(Dispatchers.IO) {
        val sanitizedName = com.filetransfer.app.core.security.sanitizer.FilenameSanitizer.sanitize(input.displayName)
        gate.withLock {
            val (key, generation) = snapshot()
            var createdId: String? = null
            try {
                root.mkdirs()
                val expectedBytes = input.size.coerceAtLeast(0L)
                val overhead = ((expectedBytes / (1024 * 1024)) + 2) * 64
                check(root.usableSpace >= expectedBytes + overhead + com.filetransfer.app.core.constant.AppConstants.FlowControl.DISK_SAFETY_MARGIN_BYTES) {
                    "Không đủ dung lượng để mã hóa tệp an toàn"
                }
                val id = UUID.randomUUID().toString()
                createdId = id
                val raw = VaultCrypto.newKeyset()
                var row = VaultFileEntity(
                    id = id,
                    sessionId = EXTERNAL_SESSION_ID,
                    sourcePath = "$EXTERNAL_SOURCE_PREFIX$id",
                    relativePath = sanitizedName,
                    size = expectedBytes,
                    sourceModifiedAt = 0L,
                    sha256 = "",
                    wrappedKeyset = VaultCrypto.seal(key, raw, VaultCrypto.aad(id)),
                    state = VaultFileState.IMPORTING.name,
                    createdAt = System.currentTimeMillis()
                )
                dao.insert(row)
                try {
                    val stream = input.openInput() ?: error("Không thể đọc tệp đã chọn từ thiết bị")
                    val actual = stream.use { sourceStream ->
                        FileOutputStream(pendingFile(id)).use { output ->
                            val nonClosing = object : FilterOutputStream(output) {
                                override fun close() { flush() }
                                override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len) }
                            }
                            val value = VaultCrypto.streaming(raw).newEncryptingStream(nonClosing, VaultCrypto.aad(id)).use { encrypted ->
                                digest(sourceStream, generation, encrypted)
                            }
                            output.fd.sync()
                            value
                        }
                    }
                    check(pendingFile(id).renameTo(cipherFile(id))) { "Không thể hoàn tất bản mã" }
                    row = row.copy(sha256 = actual.first, size = actual.second)
                    verify(row, key, generation)
                    checkpoint(generation)
                    dao.update(row.copy(state = VaultFileState.READY.name))
                    bumpRevision()
                    VaultExternalImportResult(sanitizedName, true, "Đã mã hóa vào Kho bảo mật")
                } finally {
                    raw.fill(0)
                }
            } catch (e: CancellationException) {
                createdId?.let { id ->
                    runCatching { deleteChecked(pendingFile(id)); deleteChecked(cipherFile(id)); dao.delete(id) }
                }
                throw e
            } catch (e: Exception) {
                createdId?.let { id ->
                    runCatching { deleteChecked(pendingFile(id)); deleteChecked(cipherFile(id)); dao.delete(id) }
                }
                VaultExternalImportResult(sanitizedName, false, e.message ?: "Chưa đưa được tệp vào kho")
            } finally {
                key.fill(0)
            }
        }
    }

    private suspend fun cleanup(row: VaultFileEntity, key: ByteArray, generation: Long) {
        verify(row, key, generation)
        val source = File(row.sourcePath)
        val captured = cleanupFile(row.id)
        if (!captured.exists() && row.state == VaultFileState.VERIFIED.name) {
            if (source.exists()) {
                safeSource(source.path)
                val hash = source.inputStream().use { digest(it, generation) }
                check(hash.first == row.sha256 && hash.second == row.size && source.lastModified() == row.sourceModifiedAt) {
                    "Bản thường đã thay đổi; giữ lại để tránh mất dữ liệu"
                }
                // Capture into a private path before destructive wiping. Recovery never wipes a
                // replacement file that subsequently appears at the old completed/ path.
                checkpoint(generation)
                revokeSource(source)
                check(source.renameTo(captured)) { "Chưa di chuyển được bản thường để dọn" }
            }
        }
        // Once captured, cleanup must finish its journal even if the caller is cancelled.
        withContext(NonCancellable + Dispatchers.IO) {
            dao.update(row.copy(state = VaultFileState.CLEANUP_PENDING.name))
            if (captured.exists()) {
                check(SafeFileDeleter.wipeAndSanitizeFile(captured) && !captured.exists()) {
                    "Đã mã hóa nhưng chưa xóa được bản thường"
                }
            }
            dao.update(row.copy(state = VaultFileState.READY.name))
            bumpRevision()
        }
        var parent = source.parentFile
        while (parent != null && parent != completed && parent.canonicalPath.startsWith(completed.canonicalPath + File.separator)) {
            if (parent.listFiles()?.isEmpty() != true || !parent.delete()) break
            parent = parent.parentFile
        }
    }

    private fun revokeSource(file: File) {
        val uri = androidx.core.content.FileProvider.getUriForFile(app, com.filetransfer.app.BuildConfig.FILE_PROVIDER_AUTHORITY, file)
        app.revokeUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private suspend fun recover() {
        val (key, generation) = snapshot()
        try {
            for (row in dao.files()) {
                checkpoint(generation)
                if (row.state == VaultFileState.IMPORTING.name) {
                    deleteChecked(pendingFile(row.id)); deleteChecked(cipherFile(row.id)); dao.delete(row.id)
                } else if (row.sessionId != EXTERNAL_SESSION_ID && row.state != VaultFileState.READY.name) {
                    // A failed cleanup remains visible and retryable. Never silently remove its journal.
                    try { cleanup(row, key, generation) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        SafeLogger.w("VaultRepository", "Chưa hoàn tất dọn bản thường sau khi mở khóa (${row.id}): ${e.message}")
                    }
                }
            }
        } finally { key.fill(0) }
    }

    override suspend fun retryCleanup(id: String) = withContext(Dispatchers.IO) {
        gate.withLock {
            val (key, generation) = snapshot()
            try {
                val row = dao.file(id) ?: error("Không tìm thấy tệp")
                check(row.state != VaultFileState.IMPORTING.name)
                val source = File(row.sourcePath)
                VaultFileAccess.acquire(source)
                try { cleanup(row, key, generation) } finally { VaultFileAccess.release(source) }
            } finally { key.fill(0) }
        }
    }

    private suspend fun decrypt(row: VaultFileEntity, output: OutputStream, key: ByteArray, generation: Long) {
        check(row.state != VaultFileState.IMPORTING.name && row.state != VaultFileState.DELETING.name)
        check(row.formatVersion == VaultCrypto.FORMAT_VERSION)
        val raw = VaultCrypto.open(key, row.wrappedKeyset, VaultCrypto.aad(row.id))
        try {
            val actual = cipherFile(row.id).inputStream().use { input ->
                VaultCrypto.streaming(raw).newDecryptingStream(input, VaultCrypto.aad(row.id)).use { digest(it, generation, output) }
            }
            check(actual.first == row.sha256 && actual.second == row.size) { "Bản mã bị hỏng" }
            checkpoint(generation)
        } finally { raw.fill(0) }
    }

    override suspend fun preparePreview(id: String): String = withContext(Dispatchers.IO) {
        gate.withLock {
            val (key, generation) = snapshot()
            try {
                clearPreviews()
                val row = dao.file(id) ?: error("Không tìm thấy tệp")
                check(previewDir.usableSpace >= row.size + com.filetransfer.app.core.constant.AppConstants.FlowControl.DISK_SAFETY_MARGIN_BYTES) { "Không đủ dung lượng để mở tệp" }
                val dir = File(previewDir, UUID.randomUUID().toString()).apply { mkdirs() }
                val name = File(row.relativePath).name
                val file = File(dir, name)
                try {
                    FileOutputStream(file).use { decrypt(row, it, key, generation); it.fd.sync() }
                    checkpoint(generation)
                    previewLeaseUntil = SystemClock.elapsedRealtime() + VaultCrypto.PREVIEW_TTL_MS
                    val lease = ++previewGeneration
                    scope.launch { delay(VaultCrypto.PREVIEW_TTL_MS); gate.withLock { if (previewGeneration == lease) clearPreviews() } }
                    file.path
                } catch (e: Exception) { SafeFileDeleter.wipeDirectory(dir); throw e }
            } finally { key.fill(0) }
        }
    }

    override suspend fun export(id: String, output: OutputStream) = withContext(Dispatchers.IO) {
        gate.withLock {
            val (key, generation) = snapshot()
            try { decrypt(dao.file(id) ?: error("Không tìm thấy tệp"), output, key, generation) }
            finally { key.fill(0) }
        }
    }

    override suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        gate.withLock {
            val (key, generation) = snapshot()
            try {
                val row = dao.file(id) ?: return@withLock
                checkpoint(generation)
                // Pending rows may contain the only intact captured plaintext: finish cleanup first.
                check(row.state == VaultFileState.READY.name || row.state == VaultFileState.DELETING.name) { "Hãy hoàn tất dọn bản thường trước khi xóa" }
                dao.update(row.copy(state = VaultFileState.DELETING.name))
                deleteChecked(cipherFile(id)); deleteChecked(pendingFile(id))
                dao.delete(id)
                clearPreviews()
                bumpRevision()
            } finally { key.fill(0) }
        }
    }

    override suspend fun reset() = withContext(Dispatchers.IO) {
        gate.withLock {
            val canReset = synchronized(keyLock) { master != null } || dao.config()?.version == 0
            if (!canReset) {
                throw SecurityException("Cần mở khóa Kho bảo mật trước khi đặt lại")
            }
            lock()
            clearPreviews()
            dao.config()?.let { dao.saveConfig(it.copy(version = 0)) }
            // Explicitly confirmed reset is allowed without password. No source paths are touched.
            for (row in dao.files()) {
                val cleanup = cleanupFile(row.id)
                if (cleanup.exists()) check(SafeFileDeleter.wipeAndSanitizeFile(cleanup)) { "Chưa dọn được bản thường trong kho" }
                deleteChecked(cipherFile(row.id)); deleteChecked(pendingFile(row.id))
                dao.delete(row.id)
            }
            deviceKey.delete()
            dao.clearConfig()
            _status.value = VaultStatus()
            bumpRevision()
        }
    }

    private fun deleteChecked(file: File) { check(!file.exists() || file.delete()) { "Chưa dọn được tệp trong kho" } }
    private fun clearPreviews() {
        previewGeneration++
        previewLeaseUntil = 0L
        previewDir.listFiles()?.forEach { dir ->
            dir.walkTopDown().filter { it.isFile }.forEach { file ->
                val uri = androidx.core.content.FileProvider.getUriForFile(app, com.filetransfer.app.BuildConfig.FILE_PROVIDER_AUTHORITY, file)
                app.revokeUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            check(SafeFileDeleter.wipeDirectory(dir)) { "Chưa dọn được bản xem tạm" }
        }
        val legacyCachePreviewDir = File(app.cacheDir, AppConstants.StorageDirectory.VAULT_PREVIEW)
        if (legacyCachePreviewDir.exists()) {
            SafeFileDeleter.wipeDirectory(legacyCachePreviewDir)
        }
        previewDir.mkdirs()
    }
}
