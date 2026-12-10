package com.filetransfer.app.core.storage.saf

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Shared with legacy file actions so an import cannot race an in-app export/delete. */
object VaultFileAccess {
    private val busy = ConcurrentHashMap.newKeySet<String>()
    @Synchronized fun acquire(file: File) { requireAvailable(file); busy.add(file.canonicalPath) }
    @Synchronized fun release(file: File) { busy.remove(file.canonicalPath) }
    @Synchronized fun requireAvailable(file: File) {
        val path = file.canonicalPath
        check(busy.none { it == path || it.startsWith(path + File.separator) || path.startsWith(it + File.separator) }) {
            "Tệp đang được chuyển vào kho bảo mật. Vui lòng chờ."
        }
    }
}
