package net.ryuya_dev.arrowscapture.guard

import java.io.File
import java.io.FileOutputStream
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import net.ryuya_dev.arrowscapture.Settings

/** ロック解除前も読めるホスト別の保存先。端末の暗号化ストレージ以外には退避しない。 */
class HostFiles(host: String, deviceData: String) {
    private val dir =
        sequenceOf(
                deviceData.takeIf { it.isNotBlank() }?.let { File(it, "files/arrowscapture_guard") },
                if (host == Settings.SYSTEM) File("/data/system/arrowscapture_guard") else null,
            )
            .filterNotNull()
            .first { directory ->
                runCatching {
                        (directory.isDirectory || directory.mkdirs()) && directory.canWrite()
                    }
                    .getOrDefault(false)
            }
    val guard = File(dir, "guard_$host")
    val cache = File(dir, "dexkit_$host")

    companion object {
        private val locks = ConcurrentHashMap<String, Any>()

        fun read(file: File): Properties =
            Properties().apply { if (file.isFile) file.inputStream().use { load(it) } }

        /** 同じディレクトリ内で置換し、読み手には常に完全なファイルだけを見せる。 */
        fun <T> update(file: File, change: (Properties) -> T): T {
            val canonical = file.canonicalFile
            val lock = locks.computeIfAbsent(canonical.path) { Any() }
            return synchronized(lock) {
                canonical.parentFile?.mkdirs()
                updateLocked(canonical, change)
            }
        }

        private fun <T> updateLocked(file: File, change: (Properties) -> T): T {
            FileOutputStream(File(file.parentFile, file.name + ".lock")).use { stream ->
                stream.channel.lock().use {
                    val data = runCatching { read(file) }.getOrDefault(Properties())
                    val result = change(data)
                    val temp = File.createTempFile(file.name, ".tmp", file.parentFile)
                    try {
                        FileOutputStream(temp).use { out ->
                            data.store(out, null)
                            out.fd.sync()
                        }
                        check(temp.renameTo(file)) { "状態ファイルを更新できませんでした" }
                    } finally {
                        temp.delete()
                    }
                    return result
                }
            }
        }
    }
}
