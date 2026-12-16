package com.filetransfer.app.core.transfer

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.platform.network.INetworkMonitor
import com.filetransfer.app.core.platform.network.NetworkConfig
import com.filetransfer.app.core.platform.network.NetworkType
import com.filetransfer.app.core.platform.service.ITransferForegroundServiceLauncher
import com.filetransfer.app.core.platform.service.ITransferServiceController
import com.filetransfer.app.core.platform.service.TransferServiceController
import com.filetransfer.app.core.security.keystore.IKeyManager
import com.filetransfer.app.core.storage.saf.SafeFileDeleter
import com.filetransfer.app.core.storage.saf.StorageDirectoryManager
import java.io.File
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.repository.IAuditRepository
import com.filetransfer.app.domain.repository.ITransferRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Nhạc trưởng Điều phối Truyền tải Đa môi trường (TransferCoordinator).
 * Đảm nhiệm:
 * 1. Định tuyến tự động kênh truyền: Ưu tiên Direct LAN khi cùng Wi-Fi; chuyển sang Zero-Knowledge Relay khi khác mạng.
 * 2. Điều phối trạng thái vòng đời phiên truyền tải (Tạm dừng, Tiếp tục, Hủy phiên).
 * 3. Cập nhật đồng bộ dịch vụ Android Foreground Service (TransferServiceController).
 */
class TransferCoordinator(
    private val lanEngine: LanTransferEngine,
    private val relayEngine: RelayClientEngine,
    private val networkMonitor: INetworkMonitor,
    private val transferRepository: ITransferRepository,
    private val serviceController: ITransferServiceController = TransferServiceController,
    private val serviceLauncher: ITransferForegroundServiceLauncher? = null,
    private val directoryManager: StorageDirectoryManager? = null,
    private val auditRepository: IAuditRepository? = null,
    private val keyManager: IKeyManager? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    private val activeSessions = ConcurrentHashMap<String, TransferSession>()
    private val isPausedMap = ConcurrentHashMap<String, AtomicBoolean>()

    /**
     * Xác định kênh truyền phù hợp dựa trên trạng thái mạng và thông tin kết nối.
     * Hỗ trợ thăm dò kết nối LAN (Pre-flight Probe TCP) khi có cổng kết nối cụ thể.
     */
    fun selectTransferChannel(peerIp: String?, port: Int = 0): TransferChannel {
        val currentNetwork = networkMonitor.getCurrentNetworkType()
        val isLocalLanNetwork = currentNetwork == NetworkType.WIFI_SAME_LAN || currentNetwork == NetworkType.ETHERNET
        if (!isLocalLanNetwork || peerIp.isNullOrBlank()) {
            return TransferChannel.RELAY_E2EE
        }

        if (!NetworkConfig.isUsableLanAdvertisedHost(peerIp) && port <= 0) {
            return TransferChannel.RELAY_E2EE
        }

        if (port > 0) {
            val isReachable = try {
                java.net.Socket().use { socket ->
                    socket.connect(java.net.InetSocketAddress(peerIp, port), AppConstants.Timeout.LAN_FAST_PROBE_MS.toInt())
                    true
                }
            } catch (_: Exception) {
                false
            }
            if (!isReachable) {
                return TransferChannel.RELAY_E2EE
            }
        }

        return TransferChannel.DIRECT_LAN
    }

    /**
     * Tạm dừng phiên truyền tải đang hoạt động.
     */
    suspend fun pauseSession(sessionId: String) = withContext(ioDispatcher) {
        isPausedMap[sessionId]?.set(true)
        lanEngine.pause()
        relayEngine.pause()
        serviceController.requestPause()
        transferRepository.updateSessionStatus(sessionId, SessionStatus.PAUSED)
    }

    /**
     * Tiếp tục phiên truyền tải đã tạm dừng.
     */
    suspend fun resumeSession(sessionId: String) = withContext(ioDispatcher) {
        isPausedMap[sessionId]?.set(false)
        lanEngine.resume()
        relayEngine.resume()
        serviceController.requestResume()
        transferRepository.updateSessionStatus(sessionId, SessionStatus.TRANSFERRING)
    }

    /**
     * Hủy phiên truyền tải và dọn dẹp toàn bộ dữ liệu tạm (cả khi đang truyền lẫn khi đang dừng/lỗi).
     */
    suspend fun cancelSession(sessionId: String) = withContext(ioDispatcher) {
        lanEngine.cancel()
        relayEngine.cancel()
        serviceController.requestCancel()
        activeSessions.remove(sessionId)
        isPausedMap.remove(sessionId)
        wipeIncompleteSessionFiles(sessionId)
        runCatching { transferRepository.updateCheckpoint(sessionId, 0L) }
        transferRepository.updateSessionStatus(sessionId, SessionStatus.CANCELLED)
    }

    private suspend fun wipeIncompleteSessionFiles(sessionId: String) {
        val session = runCatching { transferRepository.getSessionById(sessionId) }.getOrNull()
        val isCompletedSession = session?.status == SessionStatus.COMPLETED
        val shortPrefix = "${sessionId.take(8)}_"
        val partPrefixFull = "${AppConstants.StorageDirectory.PART_FILE_PREFIX}$sessionId"
        val partPrefixShort = "${AppConstants.StorageDirectory.PART_FILE_PREFIX}${sessionId.take(8)}"

        directoryManager?.tempRootDir?.listFiles()?.forEach { candidate ->
            val name = candidate.name
            if (name.startsWith(shortPrefix) || name.startsWith(partPrefixFull) || name.startsWith(partPrefixShort)) {
                runCatching {
                    if (candidate.isDirectory) SafeFileDeleter.wipeDirectory(candidate)
                    else SafeFileDeleter.wipeAndSanitizeFile(candidate)
                }
            }
        }

        if (!isCompletedSession) {
            directoryManager?.completedRootDir?.let { completedRoot ->
                val batchDir = File(completedRoot, "${AppConstants.StorageDirectory.BATCH_DIR_PREFIX}${sessionId.take(8)}")
                if (batchDir.exists() && batchDir.isDirectory) {
                    runCatching { SafeFileDeleter.wipeDirectory(batchDir) }
                }
            }
            val tempPath = session?.tempFilePath?.trim().orEmpty()
            if (tempPath.isNotBlank()) {
                val target = File(tempPath)
                if (target.exists()) {
                    runCatching {
                        if (target.isDirectory) SafeFileDeleter.wipeDirectory(target)
                        else SafeFileDeleter.wipeAndSanitizeFile(target)
                    }
                }
            }
        }
    }

    /**
     * Lấy phiên truyền tải hiện tại nếu đang hoạt động.
     */
    fun getActiveSession(sessionId: String): TransferSession? = activeSessions[sessionId]

    /**
     * Đăng ký phiên truyền tải hoạt động (phục vụ test hoặc khởi tạo trước).
     */
    fun registerActiveSession(session: TransferSession) {
        activeSessions[session.sessionId] = session
    }

    /**
     * Đánh dấu phiên đã có tệp được xuất ra thư mục Tải xuống công cộng.
     */
    suspend fun markSessionExportedToDownloads(sessionId: String) = withContext(ioDispatcher) {
        if (sessionId.isBlank()) return@withContext
        runCatching { transferRepository.markExportedToDownloads(sessionId, true) }
    }
}
