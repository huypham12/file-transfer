package com.filetransfer.app.data.local.db.mapper

import com.filetransfer.app.data.local.db.entity.SecurityAuditLogEntity
import com.filetransfer.app.data.local.db.entity.SessionReceiverEntity
import com.filetransfer.app.data.local.db.entity.TransferSessionEntity
import com.filetransfer.app.data.local.db.entity.TrustedDeviceEntity
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.SecurityAuditLog
import com.filetransfer.app.domain.model.AuditSeverity
import com.filetransfer.app.domain.model.AuditEventType
import com.filetransfer.app.domain.model.SessionReceiver
import com.filetransfer.app.domain.model.SessionReceiverStatus
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferDirection
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.model.TransferType
import com.filetransfer.app.domain.model.TrustedDevice

/**
 * Các hàm tiện ích chuyển đổi giữa Room Entity (Data Layer) và Domain Model (Domain Layer) theo SDD Chương 5.
 */

// Session Mappings
fun TransferSessionEntity.toDomain(): TransferSession = TransferSession(
    sessionId = sessionId,
    sessionToken = sessionToken,
    direction = when (direction) {
        "SENDER", "OUTGOING" -> TransferDirection.SENDER
        "RECEIVER", "INCOMING" -> TransferDirection.RECEIVER
        else -> runCatching { TransferDirection.valueOf(direction) }.getOrDefault(TransferDirection.RECEIVER)
    },
    channel = when (channel) {
        "DIRECT_LAN" -> TransferChannel.DIRECT_LAN
        "RELAY_E2EE", "ZERO_KNOWLEDGE_RELAY" -> TransferChannel.RELAY_E2EE
        else -> runCatching { TransferChannel.valueOf(channel) }.getOrDefault(TransferChannel.DIRECT_LAN)
    },
    peerDeviceModel = peerDeviceModel,
    peerFingerprint = peerFingerprint,
    approvalMode = runCatching { ApprovalMode.valueOf(approvalMode) }.getOrDefault(ApprovalMode.MANUAL_APPROVAL),
    transferType = when (transferType) {
        "SINGLE_FILE" -> TransferType.SINGLE_FILE
        "BATCH_FILES", "FOLDER_ZIP" -> TransferType.BATCH_FILES
        else -> runCatching { TransferType.valueOf(transferType) }.getOrDefault(TransferType.SINGLE_FILE)
    },
    manifestJson = manifestJson,
    totalBytes = totalBytes,
    confirmedOffset = confirmedOffset,
    tempFilePath = tempFilePath,
    expectedSha256 = expectedSha256,
    status = runCatching { SessionStatus.valueOf(status) }.getOrDefault(SessionStatus.PENDING),
    errorCode = errorCode,
    startedAt = startedAt,
    completedAt = completedAt,
    maxReceivers = maxReceivers,
    expiresAt = expiresAt,
    closeReason = closeReason,
    relayClientId = relayClientId,
    exportedToDownloads = exportedToDownloads
)

fun TransferSession.toEntity(): TransferSessionEntity = TransferSessionEntity(
    sessionId = sessionId,
    sessionToken = sessionToken,
    direction = direction.name,
    channel = channel.name,
    peerDeviceModel = peerDeviceModel,
    peerFingerprint = peerFingerprint,
    approvalMode = approvalMode.name,
    transferType = transferType.name,
    manifestJson = manifestJson,
    totalBytes = totalBytes,
    confirmedOffset = confirmedOffset,
    tempFilePath = tempFilePath,
    expectedSha256 = expectedSha256,
    status = status.name,
    errorCode = errorCode,
    startedAt = startedAt,
    completedAt = completedAt,
    maxReceivers = maxReceivers,
    expiresAt = expiresAt,
    closeReason = closeReason,
    relayClientId = relayClientId,
    exportedToDownloads = exportedToDownloads
)

// Session Receiver Mappings
fun SessionReceiverEntity.toDomain(): SessionReceiver = SessionReceiver(
    sessionId = sessionId,
    receiverFingerprint = receiverFingerprint,
    deviceModel = deviceModel,
    deviceManufacturer = deviceManufacturer,
    status = runCatching { SessionReceiverStatus.valueOf(status) }.getOrDefault(SessionReceiverStatus.TRANSFERRING),
    channel = runCatching { TransferChannel.valueOf(channel) }.getOrDefault(TransferChannel.DIRECT_LAN),
    bytesTransferred = bytesTransferred,
    totalBytes = totalBytes,
    speedBytesPerSec = speedBytesPerSec,
    connectedAt = connectedAt,
    completedAt = completedAt,
    errorMessage = errorMessage
)

fun SessionReceiver.toEntity(): SessionReceiverEntity = SessionReceiverEntity(
    sessionId = sessionId,
    receiverFingerprint = receiverFingerprint,
    deviceModel = deviceModel,
    deviceManufacturer = deviceManufacturer,
    status = status.name,
    channel = channel.name,
    bytesTransferred = bytesTransferred,
    totalBytes = totalBytes,
    speedBytesPerSec = speedBytesPerSec,
    connectedAt = connectedAt,
    completedAt = completedAt,
    errorMessage = errorMessage
)

// Audit Mappings
fun SecurityAuditLogEntity.toDomain(): SecurityAuditLog = SecurityAuditLog(
    logId = logId,
    sessionId = sessionId,
    timestamp = timestamp,
    eventType = runCatching { AuditEventType.valueOf(eventType) }.getOrDefault(AuditEventType.SECURITY_ALERT),
    actorDevice = actorDevice,
    channel = channel,
    severity = runCatching { AuditSeverity.valueOf(severity) }.getOrDefault(AuditSeverity.INFO),
    details = details
)

fun SecurityAuditLog.toEntity(): SecurityAuditLogEntity = SecurityAuditLogEntity(
    logId = logId,
    sessionId = sessionId,
    timestamp = timestamp,
    eventType = eventType.name,
    actorDevice = actorDevice,
    channel = channel,
    severity = severity.name,
    details = details
)

// Trusted Device Mappings
fun TrustedDeviceEntity.toDomain(): TrustedDevice = TrustedDevice(
    fingerprint = fingerprint,
    deviceModel = deviceModel,
    manufacturer = manufacturer,
    alias = alias,
    trustedAt = trustedAt,
    lastConnectedAt = lastConnectedAt
)

fun TrustedDevice.toEntity(): TrustedDeviceEntity = TrustedDeviceEntity(
    fingerprint = TrustedDevice.normalizeFingerprint(fingerprint),
    deviceModel = deviceModel,
    manufacturer = manufacturer,
    alias = alias,
    trustedAt = trustedAt,
    lastConnectedAt = lastConnectedAt
)
