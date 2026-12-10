package com.filetransfer.app.core.storage.saf

import com.filetransfer.app.core.constant.AppConstants
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.Arrays

/**
 * Best-effort overwrite and unlink. Flash wear leveling and filesystem snapshots
 * mean this cannot guarantee physical erasure or defeat forensic recovery.
 * Tuân thủ chuẩn OWASP MASVS-STORAGE:
 * Ghi đè toàn bộ độ dài tệp vật lý bằng byte 0x00 và đồng bộ trực tiếp xuống Flash
 * trước khi xóa liên kết inode trên hệ thống tệp.
 */
object SafeFileDeleter {

    private const val BUFFER_SIZE = AppConstants.Buffer.IO_BUFFER_BYTES

    /**
     * Ghi đè toàn bộ nội dung tệp bằng 0x00 và đồng bộ xuống đĩa Flash (không xóa file).
     * @param file Tệp cần ghi đè an toàn
     * @return true nếu ghi đè thành công hoặc file rỗng
     */
    fun wipeFileContent(file: File): Boolean {
        if (!file.exists() || !file.isFile) return false
        return try {
            val length = file.length()
            if (length > 0) {
                val zeroBuffer = ByteArray(BUFFER_SIZE)
                Arrays.fill(zeroBuffer, 0.toByte())

                RandomAccessFile(file, "rws").use { raf ->
                    raf.seek(0)
                    var remaining = length
                    while (remaining > 0) {
                        val toWrite = minOf(remaining, zeroBuffer.size.toLong()).toInt()
                        raf.write(zeroBuffer, 0, toWrite)
                        remaining -= toWrite
                    }
                    raf.fd.sync() // Cưỡng bức flush bộ đệm xuống bộ nhớ flash
                }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Ghi đè toàn bộ nội dung tệp bằng 0x00 rồi xóa inode.
     * @param file Tệp cần tiêu hủy an toàn
     * @return true nếu xóa thành công hoặc tệp không tồn tại
     */
    fun wipeAndSanitizeFile(file: File): Boolean {
        if (runCatching { VaultFileAccess.requireAvailable(file) }.isFailure) return false
        if (!file.exists()) return true
        if (file.isDirectory) return wipeDirectory(file)

        wipeFileContent(file)
        return try {
            file.delete()
        } catch (e: Exception) {
            // Cố gắng xóa inode dù ghi đè thất bại
            file.delete()
        }
    }

    /**
     * Đóng toàn bộ tài nguyên đang giữ file handle (FileChannel, RandomAccessFile...) rồi tiêu hủy file an toàn.
     */
    fun closeAndWipe(file: File, vararg closeables: Closeable?): Boolean {
        for (resource in closeables) {
            try {
                resource?.close()
            } catch (_: Exception) {}
        }
        return wipeAndSanitizeFile(file)
    }

    /**
     * Quét đệ quy và tiêu hủy an toàn toàn bộ tệp trong thư mục.
     */
    fun wipeDirectory(dir: File): Boolean {
        if (runCatching { VaultFileAccess.requireAvailable(dir) }.isFailure) return false
        if (!dir.exists()) return true
        var success = true
        dir.listFiles()?.forEach { child ->
            val childSuccess = if (child.isDirectory) {
                wipeDirectory(child)
            } else {
                wipeAndSanitizeFile(child)
            }
            if (!childSuccess) success = false
        }
        return dir.delete() && success
    }
}

