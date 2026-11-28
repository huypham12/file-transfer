package com.filetransfer.app.domain.model

/**
 * Đại diện cho một thiết bị nhận đã kết nối vào phiên chia sẻ (1-N).
 */
data class SessionReceiver(
    val sessionId: String,
    val receiverFingerprint: String,
    val deviceModel: String,
    val deviceManufacturer: String,
    val status: SessionReceiverStatus = SessionReceiverStatus.TRANSFERRING,
    val channel: TransferChannel = TransferChannel.DIRECT_LAN,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val connectedAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null,
    val errorMessage: String? = null
) {
    val progressPercent: Float
        get() = if (totalBytes > 0L) (bytesTransferred.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f

    val isCompleted: Boolean
        get() = status == SessionReceiverStatus.COMPLETED
}
