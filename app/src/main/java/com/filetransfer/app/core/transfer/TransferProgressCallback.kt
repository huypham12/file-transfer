package com.filetransfer.app.core.transfer

import com.filetransfer.app.domain.model.TransferChannel

/**
 * Trạng thái vòng đời thời gian thực của Động cơ Truyền tải (Transfer Engine: LAN và Relay E2EE).
 */
enum class TransferEngineState {
    IDLE,
    CONNECTING,
    RECONNECTING,
    HANDSHAKING,
    WAITING_APPROVAL,
    TRANSFERRING,
    PAUSED,
    VERIFYING,
    COMPLETED,
    FAILED,
    CANCELLED
}

/**
 * Giao diện lắng nghe sự kiện tiến trình truyền tải dữ liệu thời gian thực.
 */
interface TransferProgressCallback {
    /**
     * Thông báo tiến trình truyền byte và tốc độ ước tính.
     */
    fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) {}

    /**
     * Thông báo sự thay đổi trạng thái của động cơ.
     */
    fun onStateChanged(newState: TransferEngineState) {}

    /**
     * Thông báo nguồn gốc lệnh tạm dừng (true nếu người gửi tạm dừng toàn phiên, false nếu do máy nhận hoặc đã mở khóa).
     */
    fun onPauseOriginChanged(isPausedBySender: Boolean) {}

    /**
     * Thông báo tệp thứ mấy đang được truyền trong gói nhiều tệp (`BATCH_FILES`).
     */
    fun onItemProgress(itemIndex: Int, totalItems: Int, itemName: String) {}

    /**
     * Thông báo hoàn tất truyền và xác minh toàn vẹn tệp thành công.
     */
    fun onCompleted(transferId: String, finalSha256: String) {}

    /**
     * Thông báo lỗi trong quá trình truyền tải.
     */
    fun onError(errorCode: String, message: String) {}

    /**
     * Thông báo kênh truyền thực tế đang được sử dụng (LAN trực tiếp hoặc Relay).
     */
    fun onChannelChanged(channel: TransferChannel) {}
}

