package com.filetransfer.app.domain.usecase.transfer

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.platform.device.IDeviceIdentityManager
import com.filetransfer.app.core.platform.network.NetworkConfig
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.security.keystore.IKeyManager
import com.filetransfer.app.core.security.keystore.SoftwareKeyManager
import com.filetransfer.app.core.security.sanitizer.FilenameSanitizer
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.model.ISourceContentReader
import com.filetransfer.app.domain.model.LocalFileSourceContentReader
import com.filetransfer.app.domain.model.OutgoingFileSource
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.repository.IAuditRepository
import com.filetransfer.app.domain.repository.ITransferRepository
import com.filetransfer.app.domain.security.SessionSecretDeriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Kết quả khởi tạo phiên phát 1-N (Protocol v2).
 */
data class CreateSenderSessionResult(
    val session: TransferSession,
    val qrPayload: SessionQrPayload,
    val resolvedSources: List<OutgoingFileSource> = emptyList()
)

/**
 * FR-SND-03: Khởi tạo phiên chia sẻ & Sinh Dynamic QR Payload v2 (ADR-01, ADR-02, ADR-03 [T1], ADR-11 [11A]).
 *
 * - Sinh bí mật gốc OOB 32-byte `K_oob` và dẫn xuất một chiều qua RFC 5869 HKDF-SHA256.
 * - Ghim dấu vân tay SHA-256 chứng chỉ X.509 (`fp`) từ `AndroidKeyStore` vào QR để chống MitM trên TLS mTLS.
 * - Không lưu `sessionToken` hay `K_oob` xuống cơ sở dữ liệu SQLCipher (chỉ giữ trong RAM phiên đang mở).
 */
class CreateSenderSessionUseCase(
    private val transferRepository: ITransferRepository,
    private val deviceIdentityManager: IDeviceIdentityManager,
    private val auditRepository: IAuditRepository? = null,
    private val keyManager: IKeyManager = SoftwareKeyManager(),
    private val sourceReader: ISourceContentReader? = null
) {
    suspend fun execute(
        files: List<File>,
        senderIp: String,
        senderPort: Int = NetworkConfig.DEFAULT_LAN_PORT,
        approvalMode: ApprovalMode = ApprovalMode.AUTO_ACCEPT,
        channel: TransferChannel = TransferChannel.DIRECT_LAN,
        relayUrl: String = "",
        ttlSeconds: Long = AppConstants.Timeout.QR_TTL_SECONDS,
        maxReceivers: Int = AppConstants.FlowControl.MAX_SESSION_RECEIVERS
    ): Result<CreateSenderSessionResult> {
        if (files.isEmpty()) {
            return Result.failure(IllegalArgumentException("Danh sách tệp tin chia sẻ không được rỗng"))
        }
        return executeSources(
            sources = files.map { OutgoingFileSource.fromFile(it) },
            senderIp = senderIp,
            senderPort = senderPort,
            approvalMode = approvalMode,
            channel = channel,
            relayUrl = relayUrl,
            ttlSeconds = ttlSeconds,
            maxReceivers = maxReceivers
        )
    }

    suspend fun executeSources(
        sources: List<OutgoingFileSource>,
        senderIp: String,
        senderPort: Int = NetworkConfig.DEFAULT_LAN_PORT,
        approvalMode: ApprovalMode = ApprovalMode.AUTO_ACCEPT,
        channel: TransferChannel = TransferChannel.DIRECT_LAN,
        relayUrl: String = "",
        ttlSeconds: Long = AppConstants.Timeout.QR_TTL_SECONDS,
        maxReceivers: Int = AppConstants.FlowControl.MAX_SESSION_RECEIVERS,
        onHashingProgress: ((index: Int, total: Int, fileName: String) -> Unit)? = null
    ): Result<CreateSenderSessionResult> = withContext(Dispatchers.IO) {
        if (sources.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Danh sách tệp tin chia sẻ không được rỗng"))
        }

        val effectiveReader = sourceReader ?: LocalFileSourceContentReader
        val kOob = SessionSecretDeriver.generateOobSecret()
        try {
            // Đảm bảo thiết bị có cặp khóa ECDSA + chứng chỉ X.509 phục vụ TLS mTLS & QR Pinning
            if (!keyManager.hasKey(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)) {
                keyManager.generateDeviceKeyPair()
            }
            val senderCertSha256 = keyManager.getDeviceCertificateSha256(IKeyManager.DEVICE_IDENTITY_KEY_ALIAS)
                ?: throw IllegalStateException("Không thể lấy dấu vân tay SHA-256 chứng chỉ thiết bị để ghim vào QR v2")

            val uniqueSources = resolveUniqueFileNames(sources)
            val transferType = if (uniqueSources.size > 1) TransferType.BATCH_FILES else TransferType.SINGLE_FILE

            var totalBytes = 0L
            val manifestArray = JSONArray()
            val resolvedSources = ArrayList<OutgoingFileSource>(uniqueSources.size)

            uniqueSources.forEachIndexed { idx, source ->
                onHashingProgress?.invoke(idx + 1, uniqueSources.size, source.fileName)
                val stream = effectiveReader.openInputStream(source)
                    ?: throw IOException("Không thể đọc tệp nguồn: ${source.fileName}")
                val (sha, actualBytes) = Sha256StreamCalculator.calculateStreamSha256WithCount(stream)
                if (source.sizeBytes > 0L && actualBytes != source.sizeBytes) {
                    throw IOException("Tệp ${source.fileName} đã bị thay đổi kích thước trước khi tạo mã")
                }
                val finalSize = if (source.sizeBytes > 0L) source.sizeBytes else actualBytes
                totalBytes += finalSize
                val resolved = source.copy(sizeBytes = finalSize, sha256 = sha)
                resolvedSources.add(resolved)

                val itemJson = JSONObject().apply {
                    put("relativePath", resolved.fileName)
                    put("fileSize", finalSize)
                    put("mimeType", resolved.mimeType.ifBlank { "application/octet-stream" })
                    put("sha256", sha)
                }
                manifestArray.put(itemJson)
            }

            val deviceProfile = deviceIdentityManager.getDeviceProfile()
            val expiresAt = System.currentTimeMillis() + (ttlSeconds * 1000L)

            val (qrPayload, derived) = SessionQrPayload.createV2(
                oobSecretBytes = kOob,
                senderCertSha256 = senderCertSha256,
                senderIp = senderIp,
                senderPort = senderPort,
                channel = channel,
                transferType = transferType,
                totalBytes = totalBytes,
                itemCount = resolvedSources.size,
                senderDeviceModel = deviceProfile.model,
                relayUrl = relayUrl,
                expiresAt = expiresAt
            )

            // Phiên làm việc trong RAM giữ `sessionToken` dẫn xuất để xác thực kết nối bên trong TLS mTLS
            val liveSession = TransferSession(
                sessionId = derived.sessionId,
                sessionToken = derived.sessionToken,
                direction = TransferDirection.SENDER,
                channel = channel,
                peerDeviceModel = "",
                peerFingerprint = "",
                approvalMode = approvalMode,
                transferType = transferType,
                manifestJson = manifestArray.toString(),
                totalBytes = totalBytes,
                confirmedOffset = 0L,
                tempFilePath = "",
                expectedSha256 = if (resolvedSources.size == 1) resolvedSources[0].sha256 else "",
                status = SessionStatus.PENDING,
                startedAt = System.currentTimeMillis(),
                maxReceivers = maxReceivers,
                expiresAt = expiresAt
            )

            // ADR-10: Không lưu bí mật `sessionToken` xuống DB SQLCipher lâu dài
            transferRepository.createSession(liveSession.copy(sessionToken = ""))

            val modeText = if (approvalMode == ApprovalMode.AUTO_ACCEPT) "Tự động chấp nhận" else "Duyệt thủ công"
            val sizeMb = (totalBytes + 1024 * 1024 - 1) / (1024 * 1024)
            val sizeDisplay = if (sizeMb > 0) "$sizeMb MB" else "$totalBytes B"
            auditRepository?.logEvent(
                SecurityAuditLog(
                    sessionId = derived.sessionId,
                    actorDevice = deviceProfile.model,
                    eventType = AuditEventType.SESSION_CREATED,
                    severity = AuditSeverity.INFO,
                    details = "Đã tạo phiên chia sẻ (Dung lượng: $sizeDisplay, Chế độ: $modeText). Đang chờ thiết bị nhận kết nối."
                )
            )

            Result.success(CreateSenderSessionResult(liveSession, qrPayload, resolvedSources))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            kOob.fill(0)
        }
    }

    private fun resolveUniqueFileNames(sources: List<OutgoingFileSource>): List<OutgoingFileSource> {
        val usedLower = HashSet<String>(sources.size)
        return sources.map { source ->
            val cleanName = FilenameSanitizer.sanitize(source.fileName).ifBlank { "file" }
            var candidate = cleanName
            var suffix = 1
            while (!usedLower.add(candidate.lowercase())) {
                val dotIndex = cleanName.lastIndexOf('.')
                candidate = if (dotIndex > 0) {
                    val base = cleanName.substring(0, dotIndex)
                    val ext = cleanName.substring(dotIndex)
                    "$base ($suffix)$ext"
                } else {
                    "$cleanName ($suffix)"
                }
                suffix++
            }
            if (candidate == source.fileName) source else source.copy(fileName = candidate)
        }
    }
}
