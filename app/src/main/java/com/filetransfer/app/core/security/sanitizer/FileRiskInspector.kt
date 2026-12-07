package com.filetransfer.app.core.security.sanitizer

import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Mức độ rủi ro khi phân tích phần mở rộng và phần đầu tệp (magic bytes).
 */
enum class FileRiskLevel {
    SAFE,
    HIGH_RISK_EXTENSION,
    SPOOFED_EXTENSION
}

/**
 * Kết quả đánh giá rủi ro của một tệp tin phía người nhận.
 */
data class FileRiskAssessment(
    val level: FileRiskLevel,
    val fileName: String,
    val extension: String,
    val detectedType: String? = null,
    val reason: String? = null
) {
    val isRisky: Boolean
        get() = level != FileRiskLevel.SAFE
}

/**
 * Bộ kiểm tra nhẹ giúp phát hiện tệp thực thi, gói cài đặt rủi ro cao hoặc tệp giả mạo phần mở rộng
 * dựa trên đuôi tệp và magic bytes đầu tệp trước khi tải hoặc trước khi mở qua FileProvider.
 */
object FileRiskInspector {

    private const val HEADER_READ_BYTES = 32
    private const val MAX_ZIP_ENTRIES_INSPECTED = 64

    val HIGH_RISK_EXTENSIONS: Set<String> = setOf(
        "apk", "xapk", "apks", "aab", "dex",
        "exe", "msi", "bat", "cmd", "ps1", "sh",
        "vbs", "js", "jar", "so", "scr"
    )

    private val ZIP_CONTAINER_EXTENSIONS: Set<String> = setOf(
        "zip", "apk", "xapk", "apks", "aab", "jar", "docx", "xlsx", "pptx", "odt", "ods"
    )

    private data class ExpectedSignature(
        val label: String,
        val matcher: (ByteArray) -> Boolean
    )

    private val EXPECTED_SIGNATURES: Map<String, ExpectedSignature> = mapOf(
        "pdf" to ExpectedSignature("PDF") { h ->
            h.size >= 5 && h[0] == 0x25.toByte() && h[1] == 0x50.toByte() &&
                h[2] == 0x44.toByte() && h[3] == 0x46.toByte() && h[4] == 0x2D.toByte() // %PDF-
        },
        "png" to ExpectedSignature("PNG") { h ->
            h.size >= 8 && h[0] == 0x89.toByte() && h[1] == 0x50.toByte() &&
                h[2] == 0x4E.toByte() && h[3] == 0x47.toByte() &&
                h[4] == 0x0D.toByte() && h[5] == 0x0A.toByte() &&
                h[6] == 0x1A.toByte() && h[7] == 0x0A.toByte()
        },
        "jpg" to ExpectedSignature("JPEG") { h ->
            h.size >= 3 && h[0] == 0xFF.toByte() && h[1] == 0xD8.toByte() && h[2] == 0xFF.toByte()
        },
        "jpeg" to ExpectedSignature("JPEG") { h ->
            h.size >= 3 && h[0] == 0xFF.toByte() && h[1] == 0xD8.toByte() && h[2] == 0xFF.toByte()
        },
        "gif" to ExpectedSignature("GIF") { h ->
            h.size >= 6 && h[0] == 0x47.toByte() && h[1] == 0x49.toByte() && h[2] == 0x46.toByte() &&
                h[3] == 0x38.toByte() && (h[4] == 0x37.toByte() || h[4] == 0x39.toByte()) && h[5] == 0x61.toByte()
        }
    )

    /**
     * Đánh giá nhanh dựa trên tên tệp ở bước xem trước trước khi tải.
     */
    fun inspectFileName(fileName: String): FileRiskAssessment {
        val trimmed = fileName.trim()
        val ext = extractExtension(trimmed)
        if (ext in HIGH_RISK_EXTENSIONS) {
            return FileRiskAssessment(
                level = FileRiskLevel.HIGH_RISK_EXTENSION,
                fileName = trimmed,
                extension = ext,
                reason = "Tệp có phần mở rộng .$ext thuộc nhóm tệp cài đặt hoặc thực thi có rủi ro bảo mật cao."
            )
        }
        return FileRiskAssessment(
            level = FileRiskLevel.SAFE,
            fileName = trimmed,
            extension = ext
        )
    }

    /**
     * Đánh giá tệp trên đĩa bằng cách kết hợp phần mở rộng và kiểm tra magic bytes đầu tệp.
     */
    fun inspectFile(file: File): FileRiskAssessment {
        if (!file.exists() || file.isDirectory) {
            return FileRiskAssessment(
                level = FileRiskLevel.SAFE,
                fileName = file.name,
                extension = ""
            )
        }

        val nameAssessment = inspectFileName(file.name)
        val ext = nameAssessment.extension

        val header = readHeaderBytes(file) ?: return nameAssessment
        val detectedExecType = detectExecutableMagic(header)
        if (detectedExecType != null) {
            if (ext !in HIGH_RISK_EXTENSIONS) {
                return FileRiskAssessment(
                    level = FileRiskLevel.SPOOFED_EXTENSION,
                    fileName = file.name,
                    extension = ext,
                    detectedType = detectedExecType,
                    reason = "Tệp mang đuôi .$ext nhưng phần đầu tệp thực chất là $detectedExecType (nghi vấn giả mạo định dạng)."
                )
            }
            return nameAssessment.copy(detectedType = detectedExecType)
        }

        if (isZipHeader(header)) {
            val isAndroidPackage = containsAndroidPackageMarkers(file)
            if (isAndroidPackage && ext !in setOf("apk", "xapk", "apks", "aab")) {
                return FileRiskAssessment(
                    level = FileRiskLevel.SPOOFED_EXTENSION,
                    fileName = file.name,
                    extension = ext,
                    detectedType = "Gói cài đặt Android (APK)",
                    reason = "Tệp mang đuôi ${if (ext.isNotEmpty()) ".$ext" else "(không đuôi)"} nhưng cấu trúc bên trong chứa AndroidManifest.xml/classes.dex của gói APK."
                )
            }
            if (ext.isNotEmpty() && ext !in ZIP_CONTAINER_EXTENSIONS) {
                return FileRiskAssessment(
                    level = FileRiskLevel.SPOOFED_EXTENSION,
                    fileName = file.name,
                    extension = ext,
                    detectedType = "Kho lưu trữ ZIP",
                    reason = "Tệp mang đuôi .$ext nhưng định dạng thực tế là tệp nén ZIP."
                )
            }
        }

        val expectedSig = EXPECTED_SIGNATURES[ext]
        if (expectedSig != null && header.isNotEmpty() && !expectedSig.matcher(header)) {
            return FileRiskAssessment(
                level = FileRiskLevel.SPOOFED_EXTENSION,
                fileName = file.name,
                extension = ext,
                detectedType = "Không khớp chữ ký ${expectedSig.label}",
                reason = "Phần đầu tệp không khớp chữ ký chuẩn của định dạng ${expectedSig.label} dù mang đuôi .$ext."
            )
        }

        return nameAssessment
    }

    private fun extractExtension(fileName: String): String {
        val lastDot = fileName.lastIndexOf('.')
        if (lastDot <= 0 || lastDot >= fileName.length - 1) {
            return ""
        }
        return fileName.substring(lastDot + 1).lowercase(Locale.ROOT)
    }

    private fun readHeaderBytes(file: File): ByteArray? {
        return try {
            FileInputStream(file).use { fis ->
                val buffer = ByteArray(HEADER_READ_BYTES)
                val read = fis.read(buffer)
                if (read <= 0) ByteArray(0) else buffer.copyOf(read)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun detectExecutableMagic(h: ByteArray): String? {
        if (h.size >= 4 &&
            h[0] == 0x7F.toByte() && h[1] == 0x45.toByte() &&
            h[2] == 0x4C.toByte() && h[3] == 0x46.toByte()
        ) {
            return "Tệp thực thi ELF"
        }
        if (h.size >= 2 && h[0] == 0x4D.toByte() && h[1] == 0x5A.toByte()) {
            return "Tệp thực thi Windows PE/EXE (MZ)"
        }
        if (h.size >= 4 &&
            h[0] == 0x64.toByte() && h[1] == 0x65.toByte() &&
            h[2] == 0x78.toByte() && h[3] == 0x0A.toByte()
        ) {
            return "Mã bytecode Android DEX"
        }
        if (h.size >= 2 && h[0] == 0x23.toByte() && h[1] == 0x21.toByte()) {
            return "Tệp kịch bản Shell (#!)"
        }
        return null
    }

    private fun isZipHeader(h: ByteArray): Boolean {
        return h.size >= 4 &&
            h[0] == 0x50.toByte() && h[1] == 0x4B.toByte() &&
            ((h[2] == 0x03.toByte() && h[3] == 0x04.toByte()) ||
                (h[2] == 0x05.toByte() && h[3] == 0x06.toByte()))
    }

    private fun containsAndroidPackageMarkers(file: File): Boolean {
        return try {
            ZipInputStream(FileInputStream(file)).use { zis ->
                var inspected = 0
                var entry = zis.nextEntry
                while (entry != null && inspected < MAX_ZIP_ENTRIES_INSPECTED) {
                    val name = entry.name
                    if (name == "AndroidManifest.xml" || name == "classes.dex") {
                        return true
                    }
                    inspected++
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
                false
            }
        } catch (_: Exception) {
            false
        }
    }
}
