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
    private val key = "1|${BuildConfig.VERSION_CODE}|$signature"

    companion object {
        fun validBindings(system: Boolean, bindings: Map<String, String>): Boolean {
            val keys = if (system) CaptureBindings.FRAMEWORK_KEYS else CaptureBindings.SYSTEM_UI_KEYS
            return keys.all { !bindings[it].isNullOrBlank() }
        }
    }

    fun read(system: Boolean): Map<String, String>? =
        runCatching {
                val props = HostFiles.read(file)
                if (props.remove("signature") != key) return null
                props.stringPropertyNames()
                    .associateWith { props.getProperty(it) }
                    .takeIf { validBindings(system, it) }
            }
            .getOrNull()

    /** 同じホストの検索を一つのブリッジで済ませる。失敗時は次回起動で再試行する。 */
    fun resolveFeaturesBatch(system: Boolean): Map<String, String> {
        ensureNativeLoaded()
        val result =
            DexKitBridge.create(apk).use { bridge ->
                bridge.setThreadNum(2)
                if (system) CaptureBindings.framework(bridge) else CaptureBindings.systemUi(bridge)
            }
        runCatching {
                HostFiles.update(file) {
                    it.clear()
                    it["signature"] = key
                    it.putAll(result)
                }
            }
            .onFailure { Log.w(Settings.LOG_TAG, "解析結果を保存できませんでした", it) }
        return result
    }

    private fun ensureNativeLoaded() {
        val extracted = module.nativeLibraryDir?.let { File(it, "libdexkit.so") }
        if (extracted?.isFile == true && runCatching { System.load(extracted.path) }.isSuccess)
            return
        val embedded = "${module.sourceDir}!/lib/arm64-v8a/libdexkit.so"
        if (runCatching { System.load(embedded) }.isFailure) System.loadLibrary("dexkit")
    }
}
