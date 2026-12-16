package com.filetransfer.app.core.transfer

import com.filetransfer.app.core.storage.saf.SafeFileDeleter
import java.io.File

/**
 * Tiện ích chuẩn hóa tên và vòng đời tệp tạm Single File dùng chung giữa LAN và Relay.
 *
 * - Khi có [tempDirectory]: chuẩn hóa về `<sid8>_stream.part` (không lộ tên tệp trước TLS manifest theo ADR-11 [11A]).
 * - Tự động nhận diện và chuyển tiếp các tệp tạm legacy (`<sid8>_*.tmp` hoặc `<sid8>_file_<sid8>.part`)
 *   khi phiên chuyển kênh giữa LAN và Relay.
 * - Khi [tempDirectory] là null (các unit test trực tiếp): giữ nguyên [directFallbackFile].
 */
object SharedTransferTempFiles {

    private val batchIndexedPartRegex = Regex("^\\d+_.*\\.part$", RegexOption.IGNORE_CASE)

    private fun isBatchIndexedPartFile(sessionId: String, fileName: String): Boolean {
        val prefix = "${sessionId.take(8)}_"
        if (!fileName.startsWith(prefix)) return false
        return batchIndexedPartRegex.matches(fileName.removePrefix(prefix))
    }

    fun canonicalSingleTempName(sessionId: String): String {
        return "${sessionId.take(8)}_stream.part"
    }

    fun resolveSingleTempFile(
        sessionId: String,
        tempDirectory: File?,
        directFallbackFile: File,
        totalFileSize: Long
    ): File {
        if (tempDirectory == null) {
            return directFallbackFile
        }
        tempDirectory.mkdirs()
        val canonical = File(tempDirectory, canonicalSingleTempName(sessionId))
        if (canonical.exists()) {
            return canonical
        }

        val prefix = "${sessionId.take(8)}_"
        val candidates = tempDirectory.listFiles()?.filter { candidate ->
            candidate.isFile &&
                candidate.name.startsWith(prefix) &&
                !isBatchIndexedPartFile(sessionId, candidate.name) &&
                (candidate.name.endsWith(".tmp", ignoreCase = true) ||
                    candidate.name.endsWith(".part", ignoreCase = true)) &&
                candidate.name != canonical.name
        }.orEmpty()

        val bestLegacy = candidates
            .filter { it.length() in 1L until totalFileSize.coerceAtLeast(1L) }
            .maxByOrNull { it.length() }
            ?: candidates.firstOrNull()

        if (bestLegacy != null) {
            if (bestLegacy.renameTo(canonical)) {
                return canonical
            }
            return bestLegacy
        }
        return canonical
    }

    fun resolveResumeOffset(
        tempFile: File,
        dbOffset: Long,
        totalFileSize: Long
    ): Long {
        if (!tempFile.exists()) return 0L
        val physicalLen = tempFile.length()
        if (totalFileSize > 0L && physicalLen >= totalFileSize) {
            tempFile.delete()
            return 0L
        }
        if (physicalLen <= 0L) return 0L
        return if (dbOffset > 0L) {
            minOf(dbOffset, physicalLen)
        } else {
            physicalLen
        }
    }

    fun wipeOtherLegacySingleTempFiles(
        tempDirectory: File?,
        sessionId: String,
        keepFile: File? = null
    ) {
        if (tempDirectory == null || !tempDirectory.exists()) return
        val prefix = "${sessionId.take(8)}_"
        tempDirectory.listFiles()?.forEach { candidate ->
            if (candidate.isFile &&
                candidate.name.startsWith(prefix) &&
                !isBatchIndexedPartFile(sessionId, candidate.name) &&
                (candidate.name.endsWith(".tmp", ignoreCase = true) ||
                    candidate.name.endsWith(".part", ignoreCase = true)) &&
                candidate.absolutePath != keepFile?.absolutePath
            ) {
                runCatching { SafeFileDeleter.wipeAndSanitizeFile(candidate) }
            }
        }
    }
}
