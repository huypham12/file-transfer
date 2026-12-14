package com.filetransfer.app.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Thực thể Room lưu trữ danh sách thiết bị nhận tin cậy trong CSDL mã hóa SQLCipher.
 */
@Entity(tableName = "trusted_devices")
data class TrustedDeviceEntity(
    @PrimaryKey
    @ColumnInfo(name = "fingerprint")
    val fingerprint: String,

    @ColumnInfo(name = "device_model")
    val deviceModel: String,

    @ColumnInfo(name = "manufacturer")
    val manufacturer: String,

    @ColumnInfo(name = "alias")
    val alias: String = "",

    @ColumnInfo(name = "trusted_at")
    val trustedAt: Long,

    @ColumnInfo(name = "last_connected_at")
    val lastConnectedAt: Long
)
