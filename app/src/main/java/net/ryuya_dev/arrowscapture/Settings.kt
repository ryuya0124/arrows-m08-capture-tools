package net.ryuya_dev.arrowscapture

object Settings {
    const val LOG_TAG = "ArrowsCapture"
    const val PREFS_GROUP = "arrows_capture_tools"
    const val SYSTEM_UI = "com.android.systemui"
    const val SYSTEM = "system"
    const val RESET = "guard_reset_epoch"
    val scopePackages = setOf(SYSTEM, "system_server", "android", SYSTEM_UI)
}

enum class Option(val key: String, val initial: Boolean) {
    ENABLED("enabled", true),
    ROTATION("rotation", true),
    IGNORE_HALF_TURNS("ignore_half_turns", false),
    SINGLE_WINDOW("single_window", false),
    APP_AUDIO_ONLY("app_audio_only", true),
}

/** 未設定と型異常を区別し、全体設定が読めない場合は拡張を停止する。 */
internal inline fun Option.parse(read: () -> Any?): Boolean {
    val value = runCatching(read).getOrNull()
    return value as? Boolean ?: if (this == Option.ENABLED) false else initial
}

internal fun Option.parse(values: Map<String, *>) =
    parse { if (values.containsKey(key)) values[key] else initial }
