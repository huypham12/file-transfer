package com.filetransfer.app.core.storage.saf

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.security.sanitizer.FilenameSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException

enum class ExportOverwriteMode {
    OVERWRITE,      // Ghi đè tệp cũ nếu đã tồn tại
    CREATE_NEW_COPY // Tạo bản sao mới (MediaStore tự động sinh (1).ext)
}

/**
 * Tiện ích xuất tệp và thư mục an toàn ra thư mục công cộng Downloads/filetransfer của thiết bị.
 * Tương thích toàn diện với Android 10+ (API 29+ Scoped Storage MediaStore) và Android 9-.
 * Hỗ trợ kiểm tra chống trùng lặp (Idempotency Check) và ghi đè theo chủ đích người dùng.
 */
class PublicStorageExporter(private val context: Context) {

    /**
     * Kiểm tra xem tệp tin đã tồn tại trong thư mục Downloads/filetransfer hay chưa.
     */
    fun checkFileExistsInDownloads(fileName: String, subDir: String? = null): Boolean {
        val sanitizedName = FilenameSanitizer.sanitize(fileName)
        val relativeSubPath = buildRelativePath(subDir)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
                val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
                val selectionArgs = arrayOf(sanitizedName, "$relativeSubPath%")
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    null
                )?.use { cursor ->
                    if (cursor.count > 0) return true
                }
            }
        } catch (_: Throwable) {}

        // Fallback kiểm tra qua hệ thống tệp truyền thống (Android 9- hoặc môi trường test)
        return try {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val targetFolder = if (!subDir.isNullOrBlank()) {
                File(downloadsDir, "${AppConstants.StorageDirectory.PUBLIC_DOWNLOAD_SUBFOLDER}/$subDir")
            } else {
                File(downloadsDir, AppConstants.StorageDirectory.PUBLIC_DOWNLOAD_SUBFOLDER)
            }
            File(targetFolder, sanitizedName).exists()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Xuất một tệp đơn lẻ vào Downloads/filetransfer/[subDir]/[fileName].
     * @param sourceFile Tệp nguồn trong Sandbox
     * @param subDir Thư mục con tùy chọn
     * @param overwriteMode Chế độ xử lý khi tệp đã tồn tại (OVERWRITE hoặc CREATE_NEW_COPY)
     */
    suspend fun exportSingleFile(
        sourceFile: File,
        subDir: String? = null,
        overwriteMode: ExportOverwriteMode = ExportOverwriteMode.CREATE_NEW_COPY
    ): Result<String> = withContext(Dispatchers.IO) {
        try { VaultFileAccess.acquire(sourceFile) } catch (e: Exception) { return@withContext Result.failure(e) }
        try {
        if (!sourceFile.exists()) {
            return@withContext Result.failure(IOException("Tệp nguồn không tồn tại"))
        }

        val sanitizedName = FilenameSanitizer.sanitize(sourceFile.name)
        val relativeSubPath = buildRelativePath(subDir)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver

                // Nếu chọn OVERWRITE, xóa mục ghi cũ trong MediaStore nếu có
                if (overwriteMode == ExportOverwriteMode.OVERWRITE) {
                    try {
                        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
                        val selectionArgs = arrayOf(sanitizedName, "$relativeSubPath%")
                        resolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, selection, selectionArgs)
                    } catch (_: Throwable) {}
                }

                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, sanitizedName)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativeSubPath)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                    ?: return@withContext Result.failure(IOException("Không thể tạo mục ghi trong MediaStore.Downloads"))

                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out)
                    }
                } ?: return@withContext Result.failure(IOException("Không thể mở luồng ghi vào MediaStore"))

                Result.success("$relativeSubPath/$sanitizedName")
            } else {
                @Suppress("DEPRECATION")
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val targetFolder = if (!subDir.isNullOrBlank()) {
                    File(downloadsDir, "${AppConstants.StorageDirectory.PUBLIC_DOWNLOAD_SUBFOLDER}/$subDir")
                } else {
                    File(downloadsDir, AppConstants.StorageDirectory.PUBLIC_DOWNLOAD_SUBFOLDER)
                }.apply { mkdirs() }

                val destFile = File(targetFolder, sanitizedName)
                sourceFile.copyTo(destFile, overwrite = (overwriteMode == ExportOverwriteMode.OVERWRITE))
                Result.success(destFile.absolutePath)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
        } finally { VaultFileAccess.release(sourceFile) }
    }

    /**
     * Xuất danh sách nhiều tệp con (batch files) vào Downloads/filetransfer/[targetSubDir].
     * Trả về số lượng tệp đã xuất thành công.
     */
    suspend fun exportBatchFiles(sourceFiles: List<File>, targetSubDir: String? = null): Result<Int> = withContext(Dispatchers.IO) {
        if (sourceFiles.isEmpty()) {
            return@withContext Result.success(0)
        }

        var successCount = 0
        for (file in sourceFiles) {
            if (file.exists() && !file.isDirectory) {
                val res = exportSingleFile(file, targetSubDir)
                if (res.isSuccess) {
                    successCount++
                }
            }
        }

        if (successCount > 0) {
            Result.success(successCount)
        } else {
            Result.failure(IOException("Không thể lưu bất kỳ tệp tin nào vào thư mục Downloads"))
        }
    }

    /**
     * Xuất/Giải nén toàn bộ cây thư mục vào Downloads/filetransfer/[folderName]/...
     * Giữ nguyên cấu trúc thư mục con và các tệp bên trong.
     */
    suspend fun exportFolder(folder: File): Result<Int> = withContext(Dispatchers.IO) {
        if (!folder.exists() || !folder.isDirectory) {
            return@withContext Result.failure(IOException("Thư mục nguồn không hợp lệ"))
        }

        val folderName = FilenameSanitizer.sanitize(folder.name)
        val filesToExport = mutableListOf<File>()

        fun collectFiles(dir: File) {
            dir.listFiles()?.filterNot { it.name.startsWith(".") }?.forEach { f ->
                if (f.isDirectory) {
                    collectFiles(f)
                } else {
                    filesToExport.add(f)
                }
            }
        }
        collectFiles(folder)

        if (filesToExport.isEmpty()) {
            return@withContext Result.success(0)
        }

        var exportedCount = 0
        for (file in filesToExport) {
            val relParent = file.parentFile?.relativeToOrNull(folder)?.path?.replace('\\', '/')
            val subDir = if (!relParent.isNullOrBlank()) "$folderName/$relParent" else folderName
            val res = exportSingleFile(file, subDir)
            if (res.isSuccess) {
                exportedCount++
            }
        }

        Result.success(exportedCount)
    }

    private fun buildRelativePath(subDir: String?): String {
        return if (!subDir.isNullOrBlank()) {
            "${Environment.DIRECTORY_DOWNLOADS}/${AppConstants.StorageDirectory.PUBLIC_DOWNLOAD_SUBFOLDER}/$subDir"
        } else {
            "${Environment.DIRECTORY_DOWNLOADS}/${AppConstants.StorageDirectory.PUBLIC_DOWNLOAD_SUBFOLDER}"
        }
    }
}

