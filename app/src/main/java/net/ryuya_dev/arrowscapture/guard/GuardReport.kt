package net.ryuya_dev.arrowscapture.guard

import android.os.Bundle
import net.ryuya_dev.arrowscapture.Settings

/** システム側で確定した版とプロセス番号を中継先で上書きしない。 */
internal data class GuardReport(
    val host: String,
    val pid: Int,
    val version: Int,
    val blocked: Boolean,
    val strikes: Int,
    val source: String,
    val epoch: Long,
    val audioUnavailable: Boolean = false,
) {
    fun toBundle() = Bundle().apply {
        putString("host", host)
        putInt("pid", pid)
        putInt("version", version)
        putBoolean("blocked", blocked)
        putInt("strikes", strikes)
        putString("source", source)
        putLong("epoch", epoch)
        putBoolean("audioUnavailable", audioUnavailable)
    }

    companion object {
        @Suppress("DEPRECATION")
        fun fromBundle(data: Bundle, callerPid: Int? = null): GuardReport? {
            val host = data.getString("host") ?: return null
            return read(host) { key ->
                if (key == "pid" && callerPid != null) callerPid else data.get(key)
            }
        }

        fun read(host: String, field: (String) -> Any?): GuardReport? {
            if (host != Settings.SYSTEM && host != "systemui") return null
            val pid = field("pid") as? Int ?: return null
            val version = field("version") as? Int ?: return null
            val strikes = field("strikes") as? Int ?: return null
            val source = field("source") as? String ?: return null
            val epoch = field("epoch") as? Long ?: return null
            if (pid <= 0 || version <= 0 || strikes < 0 || epoch < 0 || source.isBlank()) return null
            return GuardReport(
                host, pid, version, field("blocked") as? Boolean ?: return null, strikes, source, epoch,
                field("audioUnavailable") == true,
            )
        }
    }
}
