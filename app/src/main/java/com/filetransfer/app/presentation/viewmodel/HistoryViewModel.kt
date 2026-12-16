package com.filetransfer.app.presentation.viewmodel

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.model.VaultFileState
import com.filetransfer.app.domain.model.VaultFileSummary
import com.filetransfer.app.domain.repository.ITransferRepository
import com.filetransfer.app.domain.usecase.platform.OpenFileSecurelyUseCase
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class HistoryTab {
    RECEIVED,
    SENT
}

enum class HistoryLocationState {
    IN_APP,
    IN_VAULT,
    MIXED_BATCH,
    IN_DOWNLOADS,
    MISSING
}

data class HistoryFileChildItem(
    val name: String,
    val sizeBytes: Long,
    val localFile: File? = null,
    val vaultFile: VaultFileSummary? = null
)

data class HistoryManifestItem(
    val name: String,
    val sizeBytes: Long,
    val mimeType: String = ""
)

data class HistorySessionDisplaySummary(
    val title: String,
    val subtitleDetail: String? = null,
    val fileCount: Int = 1,
    val isMultiFile: Boolean = false,
    val items: List<HistoryManifestItem> = emptyList()
)

data class HistoryUiState(
    val receivedSessions: List<TransferSession> = emptyList(),
    val sentSessions: List<TransferSession> = emptyList(),
    val selectedTab: HistoryTab = HistoryTab.RECEIVED,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val actionFeedbackMessage: String? = null,
    val vaultCounts: Map<String, Int> = emptyMap(),
    val vaultFilesBySession: Map<String, List<VaultFileSummary>> = emptyMap(),
    val downloadsSessionIds: Set<String> = emptySet()
)

/**
 * ViewModel quản lý lịch sử truyền nhận tệp (FR-HIS-01).
 * Cung cấp khả năng tra cứu, mở tệp và xuất tệp ra thư mục Tải về.
 */
class HistoryViewModel(
    private val transferRepository: ITransferRepository,
    private val openFileSecurelyUseCase: OpenFileSecurelyUseCase? = null,
    private val biometricAuthManager: com.filetransfer.app.core.security.biometric.IBiometricAuthManager? = null,
    private val fileProviderGateway: com.filetransfer.app.core.storage.saf.FileProviderGateway? = null,
    private val customScope: CoroutineScope? = null,
    private val vaultRepository: com.filetransfer.app.domain.repository.IVaultRepository? = null
) : ViewModel() {

    private val scope: CoroutineScope get() = customScope ?: viewModelScope

    private val _uiState = MutableStateFlow(HistoryUiState())
    val uiState: StateFlow<HistoryUiState> = _uiState.asStateFlow()

    private var loadJob: Job? = null

    init {
        loadHistory()
    }

    fun loadHistory() {
        loadJob?.cancel()
        loadJob = scope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            try {
                val sessionsFlow = transferRepository.getAllSessions()
                val sourceFlow = vaultRepository?.vaultRevision?.let { revFlow ->
                    combine(sessionsFlow, revFlow) { sessions, _ -> sessions }
                } ?: sessionsFlow
                sourceFlow.collect { sessions ->
                    val (vaultCounts, vaultFilesBySession) = fetchVaultSnapshot()
                    val received = sessions.filter { it.direction.isReceiver }
                    val sent = sessions.filter { it.direction.isSender }
                    _uiState.update { current ->
                        current.copy(
                            receivedSessions = received,
                            sentSessions = sent,
                            vaultCounts = vaultCounts,
                            vaultFilesBySession = vaultFilesBySession,
                            isLoading = false,
                            errorMessage = null
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, errorMessage = e.message ?: "Chưa tải được lịch sử.") }
            }
        }
    }

    fun refreshVaultState() {
        val repo = vaultRepository ?: return
        scope.launch(Dispatchers.IO) {
            val (vaultCounts, vaultFilesBySession) = fetchVaultSnapshot(repo)
            _uiState.update { current ->
                current.copy(
                    vaultCounts = vaultCounts,
                    vaultFilesBySession = vaultFilesBySession
                )
            }
        }
    }

    private suspend fun fetchVaultSnapshot(
        repo: com.filetransfer.app.domain.repository.IVaultRepository? = vaultRepository
    ): Pair<Map<String, Int>, Map<String, List<VaultFileSummary>>> {
        val vaultCounts = try {
            repo?.sessionCounts() ?: emptyMap()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyMap()
        }
        val vaultFilesBySession = try {
            repo?.fileSummaries()
                ?.filter { !it.isExternal }
                ?.groupBy { it.sessionId }
                ?: emptyMap()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyMap()
        }
        return vaultCounts to vaultFilesBySession
    }

    fun selectTab(tab: HistoryTab) {
        _uiState.update { it.copy(selectedTab = tab) }
    }

    /**
     * Quan sát danh sách các máy nhận đã kết nối / hoàn tất của một phiên chia sẻ.
     */
    fun observeSessionReceivers(sessionId: String): kotlinx.coroutines.flow.Flow<List<com.filetransfer.app.domain.model.SessionReceiver>> {
        return transferRepository.observeSessionReceivers(sessionId)
    }

    /**
     * Tìm tệp tương ứng trên đĩa cục bộ.
     */
    fun resolveSessionFile(context: Context? = null, session: TransferSession): File? {
        if (session.tempFilePath.isNotBlank()) {
            val f = File(session.tempFilePath)
            if (f.exists()) return f
        }

        if (context != null) {
            val manifestName = parseManifestItems(session).firstOrNull()?.name

            if (!manifestName.isNullOrBlank()) {
                val completedDir = File(context.filesDir, "${AppConstants.StorageDirectory.TRANSFERS}/${AppConstants.StorageDirectory.COMPLETED}")
                val f = File(completedDir, manifestName)
                if (f.exists()) return f
            }
        }

        return null
    }

    fun resolveSessionLocationState(
        context: Context?,
        session: TransferSession
    ): HistoryLocationState {
        val localFiles = collectLocalFiles(context, session)
        val vaultFiles = _uiState.value.vaultFilesBySession[session.sessionId].orEmpty()
        val readyVaultCount = vaultFiles.count { it.state == VaultFileState.READY }
        val totalVaultCount = vaultFiles.size.coerceAtLeast(_uiState.value.vaultCounts[session.sessionId] ?: 0)
        return when {
            totalVaultCount > 0 && localFiles.isEmpty() -> HistoryLocationState.IN_VAULT
            totalVaultCount > 0 && localFiles.isNotEmpty() -> {
                if (readyVaultCount > 0 || localFiles.size > totalVaultCount) HistoryLocationState.MIXED_BATCH
                else HistoryLocationState.IN_APP
            }
            localFiles.isNotEmpty() -> HistoryLocationState.IN_APP
            session.exportedToDownloads && session.sessionId in _uiState.value.downloadsSessionIds -> HistoryLocationState.IN_DOWNLOADS
            else -> HistoryLocationState.MISSING
        }
    }

    fun collectLocalFiles(context: Context?, session: TransferSession): List<File> {
        val resolved = resolveSessionFile(context, session) ?: return emptyList()
        if (!resolved.exists()) return emptyList()
        if (!resolved.isDirectory) return listOf(resolved)
        val result = mutableListOf<File>()
        fun walk(dir: File) {
            dir.listFiles()?.filterNot { it.name.startsWith(".") }?.forEach { child ->
                if (child.isDirectory) walk(child) else result.add(child)
            }
        }
        walk(resolved)
        return result.sortedBy { it.name }
    }

    fun buildBatchChildItems(context: Context?, session: TransferSession): List<HistoryFileChildItem> {
        val localFiles = collectLocalFiles(context, session)
        val vaultFiles = _uiState.value.vaultFilesBySession[session.sessionId].orEmpty()
        val vaultBySourcePath = vaultFiles.associateBy { it.sourcePath }
        val items = mutableListOf<HistoryFileChildItem>()
        val matchedVaultIds = mutableSetOf<String>()

        for (file in localFiles) {
            val matchedVault = vaultBySourcePath[file.absolutePath]
            if (matchedVault != null) matchedVaultIds.add(matchedVault.id)
            items.add(
                HistoryFileChildItem(
                    name = file.name,
                    sizeBytes = file.length(),
                    localFile = file,
                    vaultFile = matchedVault
                )
            )
        }
        for (vf in vaultFiles) {
            if (vf.id !in matchedVaultIds) {
                items.add(
                    HistoryFileChildItem(
                        name = File(vf.relativePath).name.ifBlank { vf.relativePath },
                        sizeBytes = vf.size,
                        localFile = null,
                        vaultFile = vf
                    )
                )
            }
        }
        return items.sortedBy { it.name.lowercase() }
    }

    fun refreshDownloadsStatus(context: Context) {
        val received = _uiState.value.receivedSessions
        if (received.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val exporter = com.filetransfer.app.core.storage.saf.PublicStorageExporter(context)
            val foundIds = mutableSetOf<String>()
            for (session in received) {
                if (!session.exportedToDownloads) continue
                val names = extractSessionDownloadNames(session)
                if (names.any { exporter.checkFileExistsInDownloads(it) }) {
                    foundIds.add(session.sessionId)
                }
            }
            _uiState.update { it.copy(downloadsSessionIds = foundIds) }
        }
    }

    private fun extractSessionDownloadNames(session: TransferSession): List<String> {
        val names = mutableListOf<String>()
        if (session.tempFilePath.isNotBlank()) {
            val base = File(session.tempFilePath).name
            if (base.isNotBlank()) names.add(base)
        }
        parseManifestItems(session).forEach { item ->
            val clean = File(item.name).name
            if (clean.isNotBlank()) names.add(clean)
        }
        return names.distinct()
    }

    fun openDownloadsFolder(context: Context): Boolean {
        val gateway = fileProviderGateway ?: com.filetransfer.app.core.storage.saf.FileProviderGateway(context)
        return runCatching {
            context.startActivity(gateway.createOpenDirectoryIntent(File(Environment.DIRECTORY_DOWNLOADS)))
            true
        }.getOrElse { false }
    }

    /**
     * Mở tệp an toàn kèm xác thực sinh trắc học vân tay từ TransferSession.
     */
    fun openFileSecurely(
        activity: FragmentActivity?,
        session: TransferSession,
        onResult: (Boolean, String?) -> Unit
    ) {
        val file = resolveSessionFile(activity, session)
        if (file == null || !file.exists()) {
            onResult(false, "Không còn tệp trong ứng dụng. Nếu đã lưu, hãy tìm trong Tải xuống/filetransfer hoặc nhận lại từ người gửi.")
            return
        }
        openFileSecurely(activity, file, onResult)
    }

    /**
     * Mở tệp an toàn kèm xác thực sinh trắc học vân tay từ đối tượng File cụ thể.
     */
    fun openFileSecurely(
        activity: FragmentActivity?,
        file: File,
        onResult: (Boolean, String?) -> Unit
    ) {
        if (!file.exists()) {
            onResult(false, "Không còn tệp trong ứng dụng. Nếu đã lưu, hãy tìm trong Tải xuống/filetransfer hoặc nhận lại từ người gửi.")
            return
        }

        val useCase = openFileSecurelyUseCase
        if (useCase == null) {
            onResult(false, "Chức năng mở tệp chưa được khởi tạo")
            return
        }

        val prefs = if (activity != null) {
            com.filetransfer.app.core.platform.preference.AppPreferencesManager.getInstance(activity)
        } else {
            null
        }
        val isBiometricEnforced = prefs?.requireBiometricForOpen?.value ?: false
        val canAuth = biometricAuthManager?.canAuthenticate() ?: true
        val requireBiometric = isBiometricEnforced

        scope.launch {
            try {
                val result = useCase.execute(
                    file = file,
                    requireBiometric = requireBiometric,
                    authenticate = {
                        val bio = biometricAuthManager ?: return@execute false
                        if (activity == null) return@execute false
                        val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
                        bio.authenticate(
                            activity = activity,
                            title = "Xác nhận để mở tệp",
                            subtitle = "Dùng vân tay hoặc mã khóa màn hình để mở ${file.name}.",
                            negativeButtonText = "Hủy",
                            onSuccess = { deferred.complete(true) },
                            onError = { _, errString -> deferred.completeExceptionally(SecurityException(errString)) },
                            onFailed = { deferred.completeExceptionally(SecurityException("Chưa xác nhận được")) }
                        )
                        deferred.await()
                    }
                )
                result.onSuccess { authorizedFile ->
                    if (activity != null) {
                        val gateway = fileProviderGateway ?: com.filetransfer.app.core.storage.saf.FileProviderGateway(activity)
                        val intent = if (authorizedFile.isDirectory) {
                            gateway.createOpenDirectoryIntent(authorizedFile)
                        } else {
                            gateway.createViewIntent(authorizedFile)
                        }
                        activity.startActivity(intent)
                    }
                    onResult(true, null)
                }.onFailure { err ->
                    val userFriendlyMsg = when {
                        err.message?.contains("0x401") == true && !canAuth ->
                            "Thiết bị chưa cài mã khóa màn hình. Hãy cài PIN/vân tay hoặc tắt \"Xác nhận khi mở tệp\" trong Cài đặt."
                        err.message?.contains("0x401") == true ->
                            "Chưa xác nhận được. Thử lại bằng vân tay hoặc mã khóa màn hình."
                        else ->
                            "Chưa mở được tệp. Kiểm tra tệp còn trên máy và đã có ứng dụng phù hợp để mở."
                    }
                    onResult(false, userFriendlyMsg)
                }
            } catch (e: Exception) {
                val userFriendlyMsg = when {
                    e.message?.contains("0x401") == true && !canAuth ->
                        "Thiết bị chưa cài mã khóa màn hình. Hãy cài PIN/vân tay hoặc tắt \"Xác nhận khi mở tệp\" trong Cài đặt."
                    e.message?.contains("0x401") == true ->
                        "Chưa xác nhận được. Thử lại bằng vân tay hoặc mã khóa màn hình."
                    else ->
                        "Chưa mở được tệp. Kiểm tra tệp còn trên máy và đã có ứng dụng phù hợp để mở."
                }
                onResult(false, userFriendlyMsg)
            }
        }
    }

    /**
     * Xuất tệp hoặc thư mục ra thư mục công cộng Downloads/filetransfer của máy.
     * Tự động nhận diện tệp đơn lẻ hoặc thư mục để trích xuất trực tiếp thay vì nén .zip.
     */
    fun exportFileToDownloads(
        context: Context,
        session: TransferSession,
        onResult: (Boolean, String?) -> Unit
    ) {
        val file = resolveSessionFile(context, session)
        if (file == null || !file.exists()) {
            onResult(false, "Không còn tệp trong ứng dụng. Nếu đã lưu, hãy tìm trong Tải xuống/filetransfer hoặc nhận lại từ người gửi.")
            return
        }

        scope.launch(Dispatchers.IO) {
            val exporter = com.filetransfer.app.core.storage.saf.PublicStorageExporter(context)
            try {
                if (file.isDirectory) {
                    val result = exporter.exportFolder(file)
                    if (result.isSuccess) {
                        runCatching { transferRepository.markExportedToDownloads(session.sessionId, true) }
                    }
                    withContext(Dispatchers.Main) {
                        result.onSuccess { count ->
                            onResult(true, "Đã lưu $count tệp vào Tải xuống/filetransfer/${file.name}")
                        }.onFailure {
                            onResult(false, "Chưa lưu được tệp. Kiểm tra dung lượng và quyền lưu tệp rồi thử lại.")
                        }
                    }
                } else {
                    val alreadyExisted = exporter.checkFileExistsInDownloads(file.name)
                    val result = exporter.exportSingleFile(file)
                    if (result.isSuccess) {
                        runCatching { transferRepository.markExportedToDownloads(session.sessionId, true) }
                    }
                    withContext(Dispatchers.Main) {
                        result.onSuccess { path ->
                            val msg = if (alreadyExisted) "Đã lưu thêm bản sao tại $path" else "Đã lưu tệp vào $path"
                            onResult(true, msg)
                        }.onFailure {
                            onResult(false, "Chưa lưu được tệp. Kiểm tra dung lượng và quyền lưu tệp rồi thử lại.")
                        }
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onResult(false, "Chưa lưu được tệp. Kiểm tra dung lượng và quyền lưu tệp rồi thử lại.")
                }
            }
        }
    }

    /**
     * Kiểm tra xem tệp đã tồn tại trong thư mục Download/filetransfer công cộng hay chưa.
     */
    fun checkFileExistsInDownloads(context: Context, file: File): Boolean {
        if (!file.exists()) return false
        val exporter = com.filetransfer.app.core.storage.saf.PublicStorageExporter(context)
        return exporter.checkFileExistsInDownloads(file.name)
    }

    /**
     * Lưu một tệp con riêng lẻ trong thư mục hoặc gói tệp ra Downloads/filetransfer.
     */
    fun exportSingleChildFile(
        context: Context,
        childFile: File,
        sessionId: String? = null,
        onResult: (Boolean, String?) -> Unit
    ) {
        if (!childFile.exists()) {
            onResult(false, "Không còn tệp trong ứng dụng. Nếu đã lưu, hãy tìm trong Tải xuống/filetransfer hoặc nhận lại từ người gửi.")
            return
        }

        scope.launch(Dispatchers.IO) {
            val exporter = com.filetransfer.app.core.storage.saf.PublicStorageExporter(context)
            val alreadyExisted = exporter.checkFileExistsInDownloads(childFile.name)
            val result = exporter.exportSingleFile(childFile)
            if (result.isSuccess && !sessionId.isNullOrBlank()) {
                runCatching { transferRepository.markExportedToDownloads(sessionId, true) }
            }
            withContext(Dispatchers.Main) {
                result.onSuccess { path ->
                    val msg = if (alreadyExisted) "Đã lưu thêm bản sao ${childFile.name} tại $path" else "Đã lưu ${childFile.name} vào $path"
                    onResult(true, msg)
                }.onFailure {
                    onResult(false, "Chưa lưu được ${childFile.name}. Kiểm tra dung lượng và quyền lưu tệp rồi thử lại.")
                }
            }
        }
    }

    fun clearFeedback() {
        _uiState.update { it.copy(actionFeedbackMessage = null, errorMessage = null) }
    }

    override fun onCleared() {
        super.onCleared()
        loadJob?.cancel()
    }

    companion object {
        private val PLACEHOLDER_PREFIXES = listOf(
            AppConstants.StorageDirectory.PART_FILE_PREFIX,
            AppConstants.StorageDirectory.FILE_PREFIX,
            AppConstants.StorageDirectory.BATCH_DIR_PREFIX,
            AppConstants.StorageDirectory.SESSION_DIR_PREFIX,
            AppConstants.StorageDirectory.FOLDER_PREFIX
        )

        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp")
        private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v")
        private val AUDIO_EXTENSIONS = setOf("mp3", "wav", "aac", "flac", "ogg", "m4a")

        fun parseManifestItems(session: TransferSession): List<HistoryManifestItem> {
            val trimmed = session.manifestJson.trim()
            if (trimmed.isBlank() || trimmed == "[]") return emptyList()
            if (trimmed.startsWith("[")) {
                return runCatching {
                    val array = org.json.JSONArray(trimmed)
                    buildList {
                        for (i in 0 until array.length()) {
                            val obj = array.optJSONObject(i) ?: continue
                            val rel = obj.optString("relativePath").trim()
                            val fallbackName = obj.optString("fileName").trim()
                            val rawName = rel.ifBlank { fallbackName }
                            if (rawName.isBlank()) continue
                            val baseName = File(rawName.replace('\\', '/')).name.ifBlank { rawName }
                            add(
                                HistoryManifestItem(
                                    name = baseName,
                                    sizeBytes = obj.optLong("fileSize", 0L).coerceAtLeast(0L),
                                    mimeType = obj.optString("mimeType", "").trim()
                                )
                            )
                        }
                    }
                }.getOrDefault(emptyList())
            }
            return listOf(
                HistoryManifestItem(
                    name = trimmed,
                    sizeBytes = session.totalBytes.coerceAtLeast(0L),
                    mimeType = ""
                )
            )
        }

        private fun resolveNonPlaceholderTempFileName(session: TransferSession): String? {
            val rawPath = session.tempFilePath.trim()
            if (rawPath.isBlank()) return null
            val baseName = File(rawPath).name.trim()
            if (baseName.isBlank()) return null
            val isPlaceholder = PLACEHOLDER_PREFIXES.any { baseName.startsWith(it, ignoreCase = true) }
            return baseName.takeUnless { isPlaceholder }
        }

        private fun buildMediaCompositionSummary(items: List<HistoryManifestItem>): String {
            var images = 0
            var videos = 0
            var audios = 0
            var others = 0
            for (item in items) {
                val mime = item.mimeType.lowercase()
                val ext = item.name.substringAfterLast('.', "").lowercase()
                when {
                    mime.startsWith("image/") || ext in IMAGE_EXTENSIONS -> images++
                    mime.startsWith("video/") || ext in VIDEO_EXTENSIONS -> videos++
                    mime.startsWith("audio/") || ext in AUDIO_EXTENSIONS -> audios++
                    else -> others++
                }
            }
            val parts = mutableListOf<String>()
            if (images > 0) parts.add("$images ảnh")
            if (videos > 0) parts.add("$videos video")
            if (audios > 0) parts.add("$audios âm thanh")
            if (others > 0) parts.add(if (parts.isEmpty()) "$others tệp" else "$others tệp khác")
            return parts.joinToString(", ")
        }

        fun resolveDisplaySummary(session: TransferSession): HistorySessionDisplaySummary {
            val items = parseManifestItems(session)
            if (items.size > 1) {
                val firstName = items.first().name
                val remaining = items.size - 1
                return HistorySessionDisplaySummary(
                    title = "${items.size} tệp tin ($firstName và $remaining tệp khác)",
                    subtitleDetail = buildMediaCompositionSummary(items),
                    fileCount = items.size,
                    isMultiFile = true,
                    items = items
                )
            }
            if (items.size == 1) {
                val single = items.first()
                return HistorySessionDisplaySummary(
                    title = single.name,
                    subtitleDetail = null,
                    fileCount = 1,
                    isMultiFile = session.transferType == TransferType.BATCH_FILES,
                    items = items
                )
            }
            val tempName = resolveNonPlaceholderTempFileName(session)
            return HistorySessionDisplaySummary(
                title = tempName.orEmpty(),
                subtitleDetail = null,
                fileCount = if (session.transferType == TransferType.BATCH_FILES) 0 else 1,
                isMultiFile = session.transferType == TransferType.BATCH_FILES,
                items = emptyList()
            )
        }

        /** Trích xuất tiêu đề tệp hiển thị từ manifestJson, fallback về basename của tempFilePath thật. */
        fun resolveDisplayFileName(session: TransferSession): String? {
            val summary = resolveDisplaySummary(session)
            return summary.title.takeIf { it.isNotBlank() }
        }
    }
}

