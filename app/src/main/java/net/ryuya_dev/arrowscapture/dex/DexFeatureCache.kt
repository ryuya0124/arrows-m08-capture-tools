package net.ryuya_dev.arrowscapture.dex

import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
import java.io.File
import net.ryuya_dev.arrowscapture.BuildConfig
import net.ryuya_dev.arrowscapture.Settings
import net.ryuya_dev.arrowscapture.guard.HostFiles
import org.luckypray.dexkit.DexKitBridge

/** キャッシュが有効ならネイティブライブラリを読み込まず、その場でフックを登録できる。 */
class DexFeatureCache(
    private val module: ApplicationInfo,
    private val file: File,
    private val apk: String,
    splits: List<String>,
) {
    val signature =
        (listOf(apk) + splits.sorted()).joinToString("|") {
            val path = File(it)
            "$it:${path.length()}:${path.lastModified()}"
        } + "|${Build.FINGERPRINT}|${Build.VERSION.SDK_INT}"
    private val results = FeatureResults(file, "2|${BuildConfig.VERSION_CODE}|$signature")

    companion object {
        @Volatile private var nativeLoaded = false

        fun validBindings(system: Boolean, bindings: Map<String, String>): Boolean {
            val keys = if (system) CaptureBindings.FRAMEWORK_KEYS else CaptureBindings.SYSTEM_UI_KEYS
            return keys.all { !bindings[it].isNullOrBlank() }
        }
    }

    fun read(system: Boolean) = runCatching { results.read(system) }.getOrNull()

    private fun rejectBindings() {
        runCatching { results.reject() }
            .onFailure { Log.w(Settings.LOG_TAG, "解析失敗を保存できませんでした", it) }
    }

    fun resolveFeaturesBatch(system: Boolean, permitsWork: () -> Boolean): Map<String, String> {
        // system_server ではネイティブライブラリを読み込まない。
        if (system) return emptyMap()
        val result = try {
            // 負荷による中断を解析失敗として保存しない。
            if (!permitsWork()) return emptyMap()
            ensureNativeLoaded()
            if (!permitsWork()) return emptyMap()
            DexKitBridge.create(apk).use { bridge ->
                if (!permitsWork()) return emptyMap()
                bridge.setThreadNum(2)
                CaptureBindings.systemUi(bridge)
            }
        } catch (error: Throwable) {
            rejectBindings()
            throw error
        }
        if (!validBindings(system, result)) {
            rejectBindings()
            return emptyMap()
        }
        return result
    }

    internal fun <T> installCandidate(
        bindings: Map<String, String>, cached: Boolean, installAndActivate: () -> T,
    ): T = results.installCandidate(bindings, cached, installAndActivate)

    private fun ensureNativeLoaded() {
        if (nativeLoaded) return
        synchronized(Companion) {
            if (nativeLoaded) return
            val extracted = module.nativeLibraryDir?.let { File(it, "libdexkit.so") }
            if (extracted?.isFile != true || runCatching { System.load(extracted.path) }.isFailure) {
                val embedded = "${module.sourceDir}!/lib/arm64-v8a/libdexkit.so"
                if (runCatching { System.load(embedded) }.isFailure) System.loadLibrary("dexkit")
            }
            nativeLoaded = true
        }
    }
}

/** 空の結果は反射へ直行し、期限切れと署名変更時だけ再解析する。 */
internal class FeatureResults(
    private val file: File,
    private val key: String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun read(system: Boolean): Map<String, String>? {
        val props = HostFiles.read(file)
        if (props.remove("signature") != key) return null
        val retryAt = props.getProperty("retryAt")?.toLongOrNull()
        if (retryAt != null) {
            return if (retryAt - now() in 1..MAX_DELAY) emptyMap() else null
        }
        return props.stringPropertyNames().associateWith { props.getProperty(it) }
            .takeIf { DexFeatureCache.validBindings(system, it) }
    }

    fun reject() {
        HostFiles.update(file) { props ->
            val previous = if (props["signature"] == key)
                props.getProperty("failures")?.toIntOrNull() ?: 0 else 0
            val failures = previous.coerceIn(0, 6) + 1
            val delay = (1_800_000L shl (failures - 1)).coerceAtMost(MAX_DELAY)
            props.clear()
            props["signature"] = key
            props["failures"] = failures.toString()
            props["retryAt"] = (now() + delay).toString()
        }
    }

    /** 登録と有効化の両方が完了した記述子だけで失敗履歴を消す。 */
    fun <T> installCandidate(
        bindings: Map<String, String>, cached: Boolean, installAndActivate: () -> T,
    ): T {
        if (bindings.isEmpty()) return installAndActivate()
        val installed = runCatching(installAndActivate)
        runCatching {
            if (installed.isFailure) reject()
            else if (!cached) save(bindings)
        }.onFailure { Log.w(Settings.LOG_TAG, "登録結果を保存できませんでした", it) }
        return installed.getOrThrow()
    }

    private fun save(bindings: Map<String, String>) {
        HostFiles.update(file) {
            it.clear()
            it["signature"] = key
            it.putAll(bindings)
        }
    }

    private companion object {
        const val MAX_DELAY = 86_400_000L
    }
}
