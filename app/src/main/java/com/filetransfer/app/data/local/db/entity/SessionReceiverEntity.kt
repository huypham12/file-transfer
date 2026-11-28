package com.filetransfer.app.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/**
 * Thực thể CSDL bảng 'session_receivers' lưu trữ thông tin và trạng thái của từng thiết bị nhận trong phiên chia sẻ 1-N.
 */
@Entity(
    tableName = "session_receivers",
    primaryKeys = ["session_id", "receiver_fingerprint"],
    foreignKeys = [
        ForeignKey(
            entity = TransferSessionEntity::class,
            parentColumns = ["session_id"],
            childColumns = ["session_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(name = "index_session_receivers_session_id", value = ["session_id"])
    ]
)
data class SessionReceiverEntity(
    @ColumnInfo(name = "session_id")
    val sessionId: String,

    @ColumnInfo(name = "receiver_fingerprint")
    val receiverFingerprint: String,

    @ColumnInfo(name = "device_model")
    val deviceModel: String,

    @ColumnInfo(name = "device_manufacturer")
    val deviceManufacturer: String,

    @ColumnInfo(name = "status")
    val status: String,

    @ColumnInfo(name = "channel")
    val channel: String = "DIRECT_LAN",

    @ColumnInfo(name = "bytes_transferred")
    val bytesTransferred: Long = 0L,

    @ColumnInfo(name = "total_bytes")
    val totalBytes: Long = 0L,

    @ColumnInfo(name = "speed_bytes_per_sec", defaultValue = "0")
    val speedBytesPerSec: Long = 0L,

    @ColumnInfo(name = "connected_at")
    val connectedAt: Long = System.currentTimeMillis(),

    @ColumnInfo(name = "completed_at")
    val completedAt: Long? = null,

    @ColumnInfo(name = "error_message")
    val errorMessage: String? = null
)
