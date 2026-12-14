package com.filetransfer.app.domain.model

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * Đại diện cho một nguồn tệp đầu ra của Người gửi theo nguyên tắc Zero-Disk Staging (SDD Mục 4.5.3).
 * Cho phép giữ tham chiếu tới Android SAF `Uri` (`uriString`) hoặc tệp cục bộ (`localFile`)
 * mà không cần sao chép dữ liệu hàng GB vào thư mục cache tạm thời.
 */
data class OutgoingFileSource(
    val id: String,
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String = "application/octet-stream",
    val sha256: String = "",
    val uriString: String? = null,
    val localFile: File? = null
) {
    companion object {
        fun fromFile(file: File, mimeType: String = "application/octet-stream"): OutgoingFileSource {
            return OutgoingFileSource(
                id = file.absolutePath,
                fileName = file.name,
                sizeBytes = if (file.exists() && file.isFile) file.length() else 0L,
                mimeType = mimeType,
                localFile = file
            )
        }
    }
}

/**
 * Kênh đọc hỗ trợ `seek()` $O(1)$ kèm quản lý đóng tài nguyên gốc (như `ParcelFileDescriptor` hoặc `RandomAccessFile`).
 */
class SeekableSourceChannel(
    val channel: FileChannel,
    private val onClose: () -> Unit
) : Closeable {
    override fun close() {
        try {
            channel.close()
        } catch (_: Throwable) {
        }
        try {
            onClose()
        } catch (_: Throwable) {
        }
    }
}

/**
 * Hợp đồng đọc luồng byte trực tiếp từ [OutgoingFileSource] ở tầng Domain (không phụ thuộc Android SDK).
 */
interface ISourceContentReader {
    fun openInputStream(source: OutgoingFileSource): InputStream?
    fun openSeekableChannel(source: OutgoingFileSource): SeekableSourceChannel?
}

/**
 * Hiện thực mặc định thuần JVM đọc từ `source.localFile` phục vụ kiểm thử và chế độ File cục bộ.
 */
object LocalFileSourceContentReader : ISourceContentReader {
    override fun openInputStream(source: OutgoingFileSource): InputStream? {
        val file = source.localFile ?: return null
        if (!file.exists() || !file.isFile) return null
        return FileInputStream(file)
    }

    override fun openSeekableChannel(source: OutgoingFileSource): SeekableSourceChannel? {
        val file = source.localFile ?: return null
        if (!file.exists() || !file.isFile) return null
        val raf = RandomAccessFile(file, "r")
        return SeekableSourceChannel(raf.channel) {
            raf.close()
        }
    }
}
