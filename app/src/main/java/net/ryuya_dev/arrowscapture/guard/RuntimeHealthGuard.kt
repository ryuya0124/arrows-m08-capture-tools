package net.ryuya_dev.arrowscapture.guard

import java.io.File
import java.nio.file.Files

/** 監視スレッドだけで更新し、フックからは停止フラグだけを参照する。 */
internal class RuntimeHealthGuard {
    data class Sample(
        val availableKiB: Long? = null,
        val swapFreeKiB: Long? = null,
        val swapTotalKiB: Long? = null,
        val descriptors: Int? = null,
        val limit: Long? = null,
        val heapRatio: Double? = null,
        val exhausted: Boolean = false,
    )

    @Volatile var tripped = false
        private set
    @Volatile var pressure = false
        private set
    val paused get() = tripped || pressure
    private var previousDescriptors: Int? = null
    private var highHeapSamples = 0
    private var recoveryStart: Long? = null
    val intervalSeconds get() = if (paused) 2L else 10L

    fun emergencyStop() {
        tripped = true
        pressure = true
        recoveryStart = null
    }

    fun observe(sample: Sample, elapsedMillis: Long) {
        val available = sample.availableKiB
        val swapTotal = sample.swapTotalKiB
        val swapFree = sample.swapFreeKiB
        val lowSwap = swapTotal != null && swapTotal > 0 && swapFree != null &&
            swapFree < swapTotal * 0.15
        val lowMemory = available != null &&
            (available < 256 * 1024 || (available < 512 * 1024 && lowSwap))
        val count = sample.descriptors
        val limit = sample.limit
        val ratio = if (count != null && limit != null && limit > 0) count.toDouble() / limit else null
        val jump = count != null && count - (previousDescriptors ?: count) >= 256
        if (count != null) previousDescriptors = count
        val excessiveFiles = ratio != null && (ratio > 0.80 || (ratio > 0.60 && jump))
        val heap = sample.heapRatio
        highHeapSamples = if (heap != null && heap > 0.92) highHeapSamples + 1 else 0
        pressure = sample.exhausted || (available != null && available < 512 * 1024) ||
            (ratio != null && ratio > 0.60) || jump || (heap != null && heap > 0.85)
        if (sample.exhausted || lowMemory || excessiveFiles || highHeapSamples >= 3) {
            emergencyStop()
        } else if (tripped) {
            if (available != null && available >= 1024 * 1024 && ratio != null &&
                ratio <= 0.60 && !jump && heap != null && heap <= 0.85) {
                val start = recoveryStart ?: elapsedMillis.also { recoveryStart = it }
                if (elapsedMillis - start >= 30_000) {
                    tripped = false
                    recoveryStart = null
                }
            } else recoveryStart = null
        }
    }

    companion object {
        internal fun isExhausted(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.take(8).any {
                val message = it.message.orEmpty()
                message.contains("EMFILE") || message.contains("Too many open files", true)
            }

        /** 読めない項目は不明のまま残し、他の測定項目を独立して利用する。 */
        fun sample(proc: File = File("/proc")): Sample {
            var exhausted = false
            fun <T> measure(read: () -> T): T? {
                if (exhausted) return null
                return try {
                    read()
                } catch (error: Exception) {
                    exhausted = isExhausted(error)
                    null
                }
            }
            val memory = measure {
                File(proc, "meminfo").bufferedReader().use { reader ->
                    val values = mutableMapOf<String, Long>()
                    reader.lineSequence().forEach { line ->
                        val key = line.substringBefore(':')
                        if (key == "MemAvailable" || key == "SwapFree" || key == "SwapTotal") {
                            line.substringAfter(':').trim().substringBefore(' ').toLongOrNull()
                                ?.takeIf { it >= 0 }?.let { values[key] = it }
                        }
                    }
                    values
                }
            }
            val limit = measure {
                File(proc, "self/limits").bufferedReader().use { reader ->
                    reader.lineSequence().firstOrNull { it.startsWith("Max open files") }
                        ?.removePrefix("Max open files")?.trim()?.substringBefore(' ')?.toLongOrNull()
                }
            }
            val count = measure {
                Files.newDirectoryStream(File(proc, "self/fd").toPath()).use { it.count() }
            }
            val heap = Runtime.getRuntime()
            return Sample(
                memory?.get("MemAvailable"), memory?.get("SwapFree"), memory?.get("SwapTotal"),
                count, limit, (heap.totalMemory() - heap.freeMemory()).toDouble() / heap.maxMemory(),
                exhausted,
            )
        }
    }
}
