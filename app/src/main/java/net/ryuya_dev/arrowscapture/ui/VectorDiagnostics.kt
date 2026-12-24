package net.ryuya_dev.arrowscapture.ui

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import net.ryuya_dev.arrowscapture.guard.ServerGeneration
import net.ryuya_dev.arrowscapture.guard.VectorInspection
import net.ryuya_dev.arrowscapture.guard.VectorSafetyGate
import net.ryuya_dev.arrowscapture.guard.VectorSafetyState

/** 管理画面からのみ実行する。検査、設定の書き込み、再読込要求の順序を固定する。 */
internal object VectorDiagnostics {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "ArrowsCapture-UIWorker") }
    private val gate = VectorSafetyGate()

    fun submit(action: () -> Unit) = worker.execute(action)

    fun canSave(resetGuard: Boolean): Boolean {
        val current = gate.result
        return current.state != VectorSafetyState.CONTAMINATED &&
            (!resetGuard || current.isFresh(SystemClock.elapsedRealtime()))
    }

    fun inspect(context: Context): VectorInspection {
        check(Looper.myLooper() != Looper.getMainLooper())
        val store = context.createDeviceProtectedStorageContext()
            .getSharedPreferences("vector_safety", Context.MODE_PRIVATE)
        val previous = VectorInspection.decode(store.getString(VectorSafetyGate.KEY, null))
        val current = runCatching { probe(context) }.getOrDefault(VectorInspection.unknown)
        val server = current.server ?: runCatching { unprivilegedGeneration() }.getOrNull()
        val boot = current.boot ?: VectorInspection.kernelBootId
        val now = SystemClock.elapsedRealtime()
        gate.restore(previous, boot, now)
        gate.observe(server, current.copy(server = server, checkedAt = now, boot = boot))
        val result = gate.result
        if (!store.edit().putString(VectorSafetyGate.KEY, result.encode()).commit() &&
            result.allowsActions) return VectorInspection.unknown
        return result
    }

    private fun unprivilegedGeneration(): ServerGeneration? {
        val (exit, output) = runShell("/system/bin/sh",
            "getprop sys.system_server.start_count; getprop sys.system_server.start_elapsed", 2)
        val lines = output.trim().lines()
        if (exit != 0 || lines.size != 2) return null
        return ServerGeneration(lines[0].toInt(), lines[1].toLong())
            .takeIf { it.count >= 0 && it.elapsed > 0 }
    }

    private fun probe(context: Context): VectorInspection {
        val script = context.assets.open("vector-probe.sh").bufferedReader().use { it.readText() }
        // su 自体の拒否と、権限取得後に FD を検証できなかった場合を区別する。
        val (exit, output) = try {
            runShell("su", "echo PROBE_START\n$script", 15)
        } catch (_: SuUnavailable) {
            return VectorInspection(VectorSafetyState.NO_ROOT)
        }
        return parseProbe(output, exit, SystemClock.elapsedRealtime())
    }

    internal fun parseProbe(output: String, exit: Int, now: Long): VectorInspection {
        val marker = "PROBE_START\n"
        if (!output.contains(marker)) return if (exit != 0)
            VectorInspection(VectorSafetyState.NO_ROOT) else VectorInspection.unknown
        val record = output.substringAfter(marker)
        if (record.trim() == "UNKNOWN root") return VectorInspection(VectorSafetyState.NO_ROOT)
        return VectorInspection.fromProbe(record, exit, now)
    }

    private class SuUnavailable : IOException()

    internal fun runShell(command: String, script: String, seconds: Long): Pair<Int, String> {
        val process = try {
            ProcessBuilder(command, "-c", script)
                .redirectError(ProcessBuilder.Redirect.to(java.io.File("/dev/null"))).start()
        } catch (error: IOException) {
            if (command == "su") throw SuUnavailable()
            throw error
        }
        val started = AtomicBoolean()
        val output = FutureTask {
            process.inputStream.bufferedReader().use { reader ->
                val first = reader.read()
                if (first == -1) "" else {
                    started.set(true)
                    first.toChar() + reader.readText()
                }
            }
        }
        try {
            process.outputStream.close()
            // 読み取りと終了待ちで制限時間を共有し、大量出力や無応答でも停止しない。
            val timeout = TimeUnit.SECONDS.toNanos(seconds)
            val start = System.nanoTime()
            Thread(output, "ArrowsCapture-ShellReader").apply { isDaemon = true }.start()
            val text = try {
                output.get(timeout, TimeUnit.NANOSECONDS)
            } catch (error: TimeoutException) {
                // su が許可待ちのまま終わったときだけ未許可扱い。検査開始後の失敗は不明。
                if (command == "su" && !started.get()) throw SuUnavailable()
                throw error
            }
            val remaining = (timeout - (System.nanoTime() - start)).coerceAtLeast(0)
            check(process.waitFor(remaining, TimeUnit.NANOSECONDS))
            return process.exitValue() to text
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        } finally {
            process.destroyForcibly()
            output.cancel(true)
            runCatching { process.inputStream.close() }
        }
    }
}
