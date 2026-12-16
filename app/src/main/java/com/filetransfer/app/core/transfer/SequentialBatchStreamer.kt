package com.filetransfer.app.core.transfer

import com.filetransfer.app.core.constant.AppConstants
import com.filetransfer.app.core.network.tls.TlsSecureChannel
import com.filetransfer.app.core.protocol.ChunkAckPayload
import com.filetransfer.app.core.protocol.ChunkFrame
import com.filetransfer.app.core.protocol.ControlSignalPayload
import com.filetransfer.app.core.protocol.DataChunkPayload
import com.filetransfer.app.core.protocol.ErrorAlertPayload
import com.filetransfer.app.core.protocol.FrameSerializer
import com.filetransfer.app.core.protocol.ManifestItemPayload
import com.filetransfer.app.core.protocol.VerifyResultPayload
import com.filetransfer.app.core.security.crypto.Sha256StreamCalculator
import com.filetransfer.app.core.security.sanitizer.FilenameSanitizer
import com.filetransfer.app.core.security.sanitizer.SafeLogger
import com.filetransfer.app.core.security.sanitizer.ZipSlipValidator
import com.filetransfer.app.core.storage.saf.SafeFileDeleter
import com.filetransfer.app.core.transfer.buffer.BufferPoolManager
import com.filetransfer.app.core.transfer.checkpoint.CheckpointTracker
import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.ErrorCode
import com.filetransfer.app.domain.model.ISourceContentReader
import com.filetransfer.app.domain.model.LocalFileSourceContentReader
import com.filetransfer.app.domain.model.OutgoingFileSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Kết quả tính toán điểm khôi phục (Resume) cho phiên truyền tuần tự nhiều tệp `BATCH_FILES`.
 */
data class BatchResumePlan(
    val startOffset: Long,
    val startFileIndex: Int,
    val startFileLocalOffset: Long,
    val totalBytes: Long
)

/**
 * Bộ truyền/nhận tuần tự đa tệp dùng chung cho cả [LanTransferEngine] và [RelayClientEngine].
 *
 * - Không đóng gói `.zip` trung gian (loại bỏ giới hạn ZIP32 4 GiB và nhu cầu đĩa 2x ở Receiver).
 * - Đọc thẳng từ [ISourceContentReader] (SAF `Uri` hoặc `File`) theo mô hình Zero-Disk Staging.
 * - Mỗi tệp được ghi qua tệp `.part`, xác thực SHA-256 độc lập trước khi đổi tên sang thư mục đích.
 */
object SequentialBatchStreamer {

    /**
     * Lỗi I/O phát sinh trực tiếp khi mở hoặc đọc dữ liệu từ tệp nguồn cục bộ/SAF,
     * dùng để phân biệt với lỗi I/O mạng khi gửi frame qua socket/WebSocket.
     */
    class SourceReadException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /**
     * Thu thập danh sách [OutgoingFileSource] từ một thư mục cục bộ theo thứ tự từ điển xác định.
     */
    fun collectSourcesFromDirectory(sourceDir: File): List<OutgoingFileSource> {
        if (!sourceDir.exists() || !sourceDir.isDirectory) return emptyList()
        val baseCanonical = sourceDir.canonicalFile
        return sourceDir.walkTopDown()
            .filter { it.isFile }
            .map { file ->
                val relPath = file.canonicalFile.toRelativeString(baseCanonical).replace('\\', '/')
                val sha = Sha256StreamCalculator.calculateFileSha256(file)
                OutgoingFileSource(
                    id = file.absolutePath,
                    fileName = relPath,
                    sizeBytes = file.length(),
                    mimeType = "application/octet-stream",
                    sha256 = sha,
                    localFile = file
                )
            }
            .sortedBy { it.fileName }
            .toList()
    }

    /**
     * Đọc tuần tự một hoặc nhiều [OutgoingFileSource] từ [startOffset] và đẩy qua kênh [TlsSecureChannel].
     *
     * @return Tổng số byte hiện tại đã gửi xong (bằng [totalBytes] nếu hoàn tất, nhỏ hơn nếu bị hủy).
     */
    suspend fun streamSourcesToChannel(
        sources: List<OutgoingFileSource>,
        sourceReader: ISourceContentReader?,
        channel: TlsSecureChannel,
        streamId: Int,
        serializer: FrameSerializer,
        bufferPool: BufferPoolManager,
        startOffset: Long,
        totalBytes: Long,
        initialChunkSeq: Int,
        isCancelled: () -> Boolean,
        isPaused: () -> Boolean,
        waitForBackpressure: (suspend (Long) -> Boolean)? = null,
        onProgress: (bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) -> Unit
    ): Long {
        val reader = sourceReader ?: LocalFileSourceContentReader
        var cumulativeStart = 0L
        var currentOffset = startOffset.coerceIn(0L, totalBytes)
        var chunkSeq = initialChunkSeq
        var lastSpeedTimestamp = System.currentTimeMillis()
        var bytesSinceLastSpeed = 0L

        for (source in sources) {
            if (isCancelled()) break
            val fileEnd = cumulativeStart + source.sizeBytes
            if (currentOffset >= fileEnd) {
                cumulativeStart = fileEnd
                continue
            }

            val localOffset = (currentOffset - cumulativeStart).coerceAtLeast(0L)
            var fileRemaining = source.sizeBytes - localOffset

            val seekable = try {
                reader.openSeekableChannel(source)
            } catch (ioe: IOException) {
                throw SourceReadException("Không thể mở kênh đọc tệp: ${source.fileName}", ioe)
            }
            val fallbackStream = if (seekable == null) {
                try {
                    reader.openInputStream(source)
                        ?: throw SourceReadException("Không thể mở luồng đọc tệp: ${source.fileName}")
                } catch (sre: SourceReadException) {
                    throw sre
                } catch (ioe: IOException) {
                    throw SourceReadException("Không thể mở luồng đọc tệp: ${source.fileName}", ioe)
                }
            } else {
                null
            }

            try {
                try {
                    if (seekable != null) {
                        seekable.channel.position(localOffset)
                    } else if (fallbackStream != null && localOffset > 0L) {
                        skipExactly(fallbackStream, localOffset)
                    }
                } catch (ioe: IOException) {
                    throw SourceReadException("Không thể tua tới vị trí resume của tệp: ${source.fileName}", ioe)
                }

                while (fileRemaining > 0L && !isCancelled()) {
                    while (isPaused() && !isCancelled()) {
                        delay(AppConstants.Timeout.PAUSE_POLL_INTERVAL_MS)
                    }
                    if (isCancelled()) break

                    if (waitForBackpressure != null && !waitForBackpressure(currentOffset)) {
                        break
                    }
                    if (isCancelled()) break

                    val buffer = bufferPool.acquire()
                    val chunkData = try {
                        val maxToRead = minOf(buffer.size.toLong(), fileRemaining).toInt()
                        val bytesRead = try {
                            if (seekable != null) {
                                seekable.channel.read(ByteBuffer.wrap(buffer, 0, maxToRead))
                            } else {
                                fallbackStream!!.read(buffer, 0, maxToRead)
                            }
                        } catch (ioe: IOException) {
                            throw SourceReadException("Lỗi đọc dữ liệu từ tệp nguồn ${source.fileName}", ioe)
                        }
                        if (bytesRead <= 0) {
                            throw SourceReadException("Tệp nguồn ${source.fileName} bị rút ngắn hoặc không đọc đủ dữ liệu khi đang truyền")
                        }
                        if (bytesRead == buffer.size) buffer.copyOf() else buffer.copyOfRange(0, bytesRead)
                    } finally {
                        bufferPool.release(buffer)
                    }

                    val frame = serializer.buildDataChunkFrame(
                        streamId,
                        DataChunkPayload(
                            chunkSeq = chunkSeq++,
                            chunkOffset = currentOffset,
                            chunkData = chunkData
                        )
                    )
                    channel.sendFrame(frame)

                    val count = chunkData.size
                    currentOffset += count
                    fileRemaining -= count
                    bytesSinceLastSpeed += count

                    val now = System.currentTimeMillis()
                    val delta = now - lastSpeedTimestamp
                    if (delta >= AppConstants.Timeout.PROGRESS_THROTTLE_INTERVAL_MS || currentOffset >= totalBytes) {
                        val speed = (bytesSinceLastSpeed * 1000L) / maxOf(delta, 1L)
                        onProgress(currentOffset, totalBytes, speed)
                        lastSpeedTimestamp = now
                        bytesSinceLastSpeed = 0L
                    }
                }
            } finally {
                try { seekable?.close() } catch (_: Throwable) {}
                try { fallbackStream?.close() } catch (_: Throwable) {}
            }

            cumulativeStart = fileEnd
        }

        return currentOffset
    }

    /**
     * Tính toán vị trí Resume toàn cục cho danh sách tệp `BATCH_FILES`.
     * Đồng thời thẩm định toàn bộ đường dẫn bằng [ZipSlipValidator] trước khi tạo/mở tệp.
     */
    fun resolveBatchResumePlan(
        manifest: List<ManifestItemPayload>,
        completedBatchDir: File,
        tempDir: File,
        sessionId: String,
        confirmedDbOffset: Long
    ): BatchResumePlan {
        val totalBytes = manifest.sumOf { it.fileSize }
        // Thẩm định toàn bộ đường dẫn trong manifest trước khi tính toán resume hoặc tạo thư mục đích
        manifest.forEach { item ->
            validateSafeTargetFile(completedBatchDir, item.relativePath)
        }
        var cumulativeBase = 0L

        for ((index, item) in manifest.withIndex()) {
            val targetFile = validateSafeTargetFile(completedBatchDir, item.relativePath)
            val partFile = buildBatchPartFile(tempDir, sessionId, index, item.relativePath)

            if (targetFile.exists() && targetFile.isFile && targetFile.length() == item.fileSize) {
                if (partFile.exists()) {
                    SafeFileDeleter.wipeAndSanitizeFile(partFile)
                }
                cumulativeBase += item.fileSize
                continue
            }

            val physicalLen = if (partFile.exists()) partFile.length() else 0L
            val validLen = if (physicalLen > item.fileSize) {
                partFile.delete()
                0L
            } else {
                physicalLen
            }
            val dbLocal = (confirmedDbOffset - cumulativeBase).coerceAtLeast(0L)
            val resumeLocal = if (validLen > 0L && dbLocal > 0L) {
                minOf(validLen, dbLocal)
            } else {
                validLen
            }
            val plan = BatchResumePlan(
                startOffset = cumulativeBase + resumeLocal,
                startFileIndex = index,
                startFileLocalOffset = resumeLocal,
                totalBytes = totalBytes
            )
            SafeLogger.i(
                "SequentialBatchStreamer",
                "resolveBatchResumePlan sid=${sessionId.take(8)} idx=$index/${manifest.size} validLen=$validLen dbLocal=$dbLocal dbOffset=$confirmedDbOffset startOffset=${plan.startOffset} total=$totalBytes"
            )
            return plan
        }

        val completedPlan = BatchResumePlan(
            startOffset = totalBytes,
            startFileIndex = manifest.size,
            startFileLocalOffset = 0L,
            totalBytes = totalBytes
        )
        SafeLogger.i(
            "SequentialBatchStreamer",
            "resolveBatchResumePlan sid=${sessionId.take(8)} allCompleted idx=${manifest.size}/${manifest.size} dbOffset=$confirmedDbOffset total=$totalBytes"
        )
        return completedPlan
    }

    /**
     * Nhận tuần tự danh sách tệp `BATCH_FILES` từ [channel], xác thực SHA-256 từng tệp độc lập
     * và lưu hoàn chỉnh vào [completedBatchDir].
     */
    suspend fun receiveBatchStream(
        manifest: List<ManifestItemPayload>,
        completedBatchDir: File,
        tempDir: File,
        sessionId: String,
        streamId: Int,
        channel: TlsSecureChannel,
        serializer: FrameSerializer,
        checkpointTracker: CheckpointTracker,
        resumePlan: BatchResumePlan,
        isCancelled: () -> Boolean,
        isPaused: () -> Boolean,
        onPauseSignal: (Int) -> Unit,
        onResumeSignal: (Int) -> Unit,
        onRevokeSignal: () -> Nothing,
        onCancelSignal: () -> Unit,
        onProgress: (bytesTransferred: Long, totalBytes: Long, speedBytesPerSec: Long) -> Unit,
        onError: (errorCode: String, message: String) -> Unit,
        onItemProgress: ((itemIndex: Int, totalItems: Int, itemName: String) -> Unit)? = null,
        onVerifying: (() -> Unit)? = null
    ): File {
        completedBatchDir.mkdirs()
        tempDir.mkdirs()

        val grandTotal = resumePlan.totalBytes
        var totalReceived = resumePlan.startOffset
        var expectedChunkSeq = 0
        var lastSpeedTimestamp = System.currentTimeMillis()
        var bytesSinceLastSpeed = 0L
        var lastVerifiedSha = ""

        val sessionPartFiles = mutableListOf<File>()

        for (idx in resumePlan.startFileIndex until manifest.size) {
            val item = manifest[idx]
            val finalFile = validateSafeTargetFile(completedBatchDir, item.relativePath)
            val displayItemName = FilenameSanitizer.sanitize(File(item.relativePath.replace('\\', '/')).name)
            onItemProgress?.invoke(idx + 1, manifest.size, displayItemName)
            val partFile = buildBatchPartFile(tempDir, sessionId, idx, item.relativePath).also {
                sessionPartFiles.add(it)
            }
            val localStart = if (idx == resumePlan.startFileIndex) resumePlan.startFileLocalOffset else 0L

            var raf: RandomAccessFile? = null
            var fileChannel: java.nio.channels.FileChannel? = null
            try {
                val openRaf = RandomAccessFile(partFile, "rw").also { raf = it }
                if (partFile.exists() && partFile.length() > localStart) {
                    openRaf.setLength(localStart)
                }
                openRaf.seek(localStart)
                val openChannel = openRaf.channel.also { fileChannel = it }

                var fileReceived = localStart
                while (fileReceived < item.fileSize && !isCancelled()) {
                    val frame = try {
                        channel.receiveFrame()
                    } catch (timeout: SocketTimeoutException) {
                        if (isPaused()) {
                            continue
                        }
                        throw timeout
                    }

                    when (frame.msgType) {
                        ChunkFrame.TYPE_DATA_CHUNK -> {
                            val chunk = DataChunkPayload.fromBytes(frame.payload)
                            if (chunk.chunkSeq != expectedChunkSeq || chunk.chunkOffset != totalReceived) {
                                SafeLogger.e(
                                    "SequentialBatchStreamer",
                                    "CẢNH BÁO AN NINH: Sai thứ tự/offset chunk (seq=${chunk.chunkSeq} vs $expectedChunkSeq, off=${chunk.chunkOffset} vs $totalReceived)"
                                )
                                checkpointTracker.flushFinal(openChannel)
                                SafeFileDeleter.closeAndWipe(partFile, openChannel, openRaf)
                                fileChannel = null
                                raf = null
                                onError(ErrorCode.ERR_CRYPTO_TAMPERED, "Phát hiện chèn hoặc hoán đổi gói tin trên đường truyền")
                                throw DomainError.CryptoTampered
                            }
                            expectedChunkSeq++

                            val data = chunk.chunkData
                            if (fileReceived + data.size > item.fileSize) {
                                SafeLogger.e("SequentialBatchStreamer", "Kích thước chunk vượt quá dung lượng tệp ${item.relativePath}")
                                checkpointTracker.flushFinal(openChannel)
                                SafeFileDeleter.closeAndWipe(partFile, openChannel, openRaf)
                                fileChannel = null
                                raf = null
                                onError(ErrorCode.ERR_MANIFEST_MISMATCH, DomainError.ManifestMismatch.technicalMessage)
                                throw DomainError.ManifestMismatch
                            }

                            openChannel.write(ByteBuffer.wrap(data))
                            fileReceived += data.size
                            totalReceived += data.size
                            bytesSinceLastSpeed += data.size

                            val ackOffset = checkpointTracker.recordBytesWritten(openChannel, data.size)
                            if (ackOffset != null) {
                                channel.sendFrame(serializer.buildChunkAckFrame(streamId, ChunkAckPayload(ackOffset)))
                            }

                            val now = System.currentTimeMillis()
                            val delta = now - lastSpeedTimestamp
                            if (delta >= AppConstants.Timeout.PROGRESS_THROTTLE_INTERVAL_MS || totalReceived >= grandTotal) {
                                val speed = (bytesSinceLastSpeed * 1000L) / maxOf(delta, 1L)
                                onProgress(totalReceived, grandTotal, speed)
                                lastSpeedTimestamp = now
                                bytesSinceLastSpeed = 0L
                            }
                        }

                        ChunkFrame.TYPE_CONTROL_SIGNAL -> {
                            val sig = ControlSignalPayload.fromBytes(frame.payload)
                            when (sig.command) {
                                ControlSignalPayload.CMD_PAUSE -> onPauseSignal(sig.reasonCode)
                                ControlSignalPayload.CMD_RESUME -> onResumeSignal(sig.reasonCode)
                                ControlSignalPayload.CMD_REVOKE -> {
                                    SafeFileDeleter.closeAndWipe(partFile, openChannel, openRaf)
                                    fileChannel = null
                                    raf = null
                                    SafeFileDeleter.wipeDirectory(completedBatchDir)
                                    onRevokeSignal()
                                }
                                ControlSignalPayload.CMD_CANCEL -> {
                                    onCancelSignal()
                                    throw CancellationException("Phía gửi yêu cầu CANCEL phiên truyền")
                                }
                            }
                        }

                        ChunkFrame.TYPE_ERROR_ALERT -> {
                            val err = ErrorAlertPayload.fromBytes(frame.payload)
                            onError(err.errorCode, err.errorMessage)
                            throw DomainError.fromCode(err.errorCode, err.errorMessage)
                        }
                    }
                }

                if (isCancelled()) {
                    SafeFileDeleter.closeAndWipe(partFile, openChannel, openRaf)
                    fileChannel = null
                    raf = null
                    SafeFileDeleter.wipeDirectory(completedBatchDir)
                    throw CancellationException("Phiên truyền đã bị người dùng hủy")
                }

                checkpointTracker.flushFinal(openChannel)
                openChannel.close()
                fileChannel = null
                openRaf.close()
                raf = null

                if (idx == manifest.lastIndex) {
                    onVerifying?.invoke()
                }
                val actualSha = Sha256StreamCalculator.calculateFileSha256(partFile)
                if (item.sha256.isNotBlank() && !actualSha.equals(item.sha256, ignoreCase = true)) {
                    SafeFileDeleter.wipeAndSanitizeFile(partFile)
                    channel.sendFrame(
                        serializer.buildVerifyResultFrame(
                            streamId,
                            VerifyResultPayload(sessionId, VerifyResultPayload.STATUS_CHECKSUM_FAILED, actualSha)
                        )
                    )
                    val err = "Sai lệch mã băm SHA-256 tệp ${item.relativePath}: kỳ vọng ${item.sha256}, thực tế $actualSha"
                    onError(ErrorCode.ERR_CHECKSUM_MISMATCH, err)
                    throw SecurityException(err)
                }

                lastVerifiedSha = actualSha
                finalFile.parentFile?.mkdirs()
                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.inputStream().use { input ->
                        finalFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    SafeFileDeleter.wipeAndSanitizeFile(partFile)
                }
            } catch (e: Throwable) {
                val shouldWipe = e is CancellationException ||
                    e is SecurityException ||
                    e is DomainError.CryptoTampered ||
                    e is DomainError.ManifestMismatch ||
                    isCancelled()
                if (!shouldWipe) {
                    fileChannel?.let { ch ->
                        if (ch.isOpen) {
                            runCatching { checkpointTracker.flushFinal(ch) }
                        }
                    }
                }
                try { fileChannel?.close() } catch (_: Throwable) {}
                try { raf?.close() } catch (_: Throwable) {}
                if (shouldWipe) {
                    sessionPartFiles.forEach { runCatching { SafeFileDeleter.wipeAndSanitizeFile(it) } }
                    runCatching { SafeFileDeleter.wipeDirectory(completedBatchDir) }
                }
                throw e
            }
        }

        val finalHash = if (lastVerifiedSha.isNotBlank()) {
            lastVerifiedSha
        } else {
            val combined = manifest.joinToString("|") { it.sha256 }.toByteArray(Charsets.UTF_8)
            MessageDigest.getInstance("SHA-256").digest(combined).joinToString("") { "%02x".format(it) }
        }

        channel.sendFrame(
            serializer.buildVerifyResultFrame(
                streamId,
                VerifyResultPayload(sessionId, VerifyResultPayload.STATUS_SUCCESS, finalHash)
            )
        )
        return completedBatchDir
    }

    fun validateSafeTargetFile(completedBatchDir: File, rawRelativePath: String): File {
        val normalized = rawRelativePath.replace('\\', '/')
        // Chặn tuyệt đối các segment leo thang trước khi sanitize từng phần
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.any { it == ".." || it == "." } || normalized.startsWith("/")) {
            throw SecurityException("Cảnh báo Path Traversal: Đường dẫn tệp không hợp lệ: $rawRelativePath")
        }
        val sanitizedRelative = segments.joinToString("/") { FilenameSanitizer.sanitize(it) }
        return ZipSlipValidator.validatePath(completedBatchDir, sanitizedRelative)
    }

    fun buildBatchPartFile(tempDir: File, sessionId: String, index: Int, rawRelativePath: String): File {
        val leafName = FilenameSanitizer.sanitize(File(rawRelativePath.replace('\\', '/')).name)
        return File(tempDir, "${sessionId.take(8)}_${index}_$leafName.part")
    }

    private fun skipExactly(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val skipBuf = ByteArray(64 * 1024)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), remaining).toInt())
                if (read <= 0) {
                    throw IOException("Không thể tua tới vị trí resume $bytesToSkip trong luồng nguồn")
                }
                remaining -= read.toLong()
            }
        }
    }
}
