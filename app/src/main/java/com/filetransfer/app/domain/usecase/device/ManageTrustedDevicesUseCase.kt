package com.filetransfer.app.domain.usecase.device

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.model.DeviceProfile
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.domain.model.TrustedDevice
import com.filetransfer.app.domain.repository.IAuditRepository
import com.filetransfer.app.domain.repository.ITrustedDeviceRepository
import kotlinx.coroutines.flow.Flow

/**
 * UseCase quản lý danh sách Thiết bị Tin cậy (thêm, kiểm tra, đổi tên gợi nhớ, gỡ bỏ)
 * kết hợp ghi nhận nhật ký hoạt động bảo mật.
 */
class ManageTrustedDevicesUseCase(
    private val trustedDeviceRepository: ITrustedDeviceRepository,
    private val auditRepository: IAuditRepository? = null
) {
    fun observeTrustedDevices(): Flow<List<TrustedDevice>> = trustedDeviceRepository.observeAll()

    suspend fun getAllTrustedDevices(): List<TrustedDevice> = trustedDeviceRepository.getAll()

    suspend fun isDeviceTrusted(fingerprint: String): Boolean {
        val normalized = TrustedDevice.normalizeFingerprint(fingerprint)
        if (normalized.isBlank()) return false
        return trustedDeviceRepository.isTrusted(normalized)
    }

    suspend fun getTrustedDevice(fingerprint: String): TrustedDevice? {
        val normalized = TrustedDevice.normalizeFingerprint(fingerprint)
        if (normalized.isBlank()) return null
        return trustedDeviceRepository.getByFingerprint(normalized)
    }

    suspend fun trustDevice(
        profile: DeviceProfile,
        alias: String = "",
        sessionId: String? = null,
        channel: String = "",
        actorDevice: String = "LOCAL_DEVICE"
    ): TrustedDevice? {
        val normalized = TrustedDevice.normalizeFingerprint(profile.fingerprint)
        if (normalized.isBlank()) return null
        val now = System.currentTimeMillis()
        val existing = trustedDeviceRepository.getByFingerprint(normalized)
        val sanitizedAlias = alias.trim().take(AppConstants.Protocol.MAX_TRUSTED_DEVICE_ALIAS_LENGTH)
        val device = TrustedDevice(
            fingerprint = normalized,
            deviceModel = profile.model.trim().take(AppConstants.Protocol.MAX_DEVICE_MODEL_LENGTH),
            manufacturer = profile.manufacturer.trim().take(AppConstants.Protocol.MAX_DEVICE_MODEL_LENGTH),
            alias = sanitizedAlias.ifBlank { existing?.alias.orEmpty() },
            trustedAt = existing?.trustedAt ?: now,
            lastConnectedAt = now
        )
        trustedDeviceRepository.trustDevice(device)
        auditRepository?.logEvent(
            SecurityAuditLog(
                sessionId = sessionId?.takeIf { it.isNotBlank() },
                eventType = AuditEventType.TRUSTED_DEVICE_ADDED,
                actorDevice = actorDevice,
                channel = channel,
                severity = AuditSeverity.INFO,
                details = "Đã lưu thiết bị tin cậy: ${device.displayName}"
            )
        )
        return device
    }

    suspend fun renameDevice(fingerprint: String, alias: String) {
        val normalized = TrustedDevice.normalizeFingerprint(fingerprint)
        if (normalized.isBlank()) return
        val sanitizedAlias = alias.trim().take(AppConstants.Protocol.MAX_TRUSTED_DEVICE_ALIAS_LENGTH)
        trustedDeviceRepository.updateAlias(normalized, sanitizedAlias)
    }

    suspend fun recordTrustedConnection(fingerprint: String, timestamp: Long = System.currentTimeMillis()) {
        val normalized = TrustedDevice.normalizeFingerprint(fingerprint)
        if (normalized.isBlank()) return
        trustedDeviceRepository.touchLastConnected(normalized, timestamp)
    }

    suspend fun recordTrustedConnection(
        profile: DeviceProfile,
        sessionId: String? = null,
        logAutoApproval: Boolean = false,
        actorDevice: String = "LOCAL_DEVICE"
    ) {
        val normalized = TrustedDevice.normalizeFingerprint(profile.fingerprint)
        if (normalized.isBlank()) return
        val existing = trustedDeviceRepository.getByFingerprint(normalized) ?: return
        trustedDeviceRepository.touchLastConnected(normalized, System.currentTimeMillis())
        if (logAutoApproval) {
            auditRepository?.logEvent(
                SecurityAuditLog(
                    sessionId = sessionId?.takeIf { it.isNotBlank() },
                    eventType = AuditEventType.SESSION_APPROVED,
                    actorDevice = actorDevice,
                    severity = AuditSeverity.INFO,
                    details = "Tự động chấp nhận thiết bị tin cậy: ${existing.displayName}"
                )
            )
        }
    }

    suspend fun removeDevice(
        fingerprint: String,
        displayName: String = "",
        sessionId: String? = null,
        actorDevice: String = "LOCAL_DEVICE"
    ) {
        val normalized = TrustedDevice.normalizeFingerprint(fingerprint)
        if (normalized.isBlank()) return
        val targetName = displayName.trim().ifBlank {
            trustedDeviceRepository.getByFingerprint(normalized)?.displayName ?: "Thiết bị nhận"
        }
        trustedDeviceRepository.removeByFingerprint(normalized)
        auditRepository?.logEvent(
            SecurityAuditLog(
                sessionId = sessionId?.takeIf { it.isNotBlank() },
                eventType = AuditEventType.TRUSTED_DEVICE_REMOVED,
                actorDevice = actorDevice,
                severity = AuditSeverity.INFO,
                details = "Đã gỡ thiết bị khỏi danh sách tin cậy: $targetName"
            )
        )
    }

    suspend fun clearAllDevices(actorDevice: String = "LOCAL_DEVICE") {
        val count = trustedDeviceRepository.getAll().size
        if (count == 0) return
        trustedDeviceRepository.removeAll()
        auditRepository?.logEvent(
            SecurityAuditLog(
                eventType = AuditEventType.TRUSTED_DEVICE_REMOVED,
                actorDevice = actorDevice,
                severity = AuditSeverity.WARNING,
                details = "Đã xóa toàn bộ $count thiết bị khỏi danh sách tin cậy"
            )
        )
    }
}
