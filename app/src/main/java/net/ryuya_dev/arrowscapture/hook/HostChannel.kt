package net.ryuya_dev.arrowscapture.hook

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import net.ryuya_dev.arrowscapture.Option
import net.ryuya_dev.arrowscapture.Settings
import net.ryuya_dev.arrowscapture.guard.GuardReport
import net.ryuya_dev.arrowscapture.guard.VectorSafetyGate

/** 外部サービスとの同期通信は SystemUI のワーカーに集約する。 */
internal class HostChannel(
    private val context: Context,
    private val system: Boolean,
    private val receive: (Bundle?) -> Unit,
) : BroadcastReceiver() {
    private companion object {
        const val UPDATE = "net.ryuya_dev.arrowscapture.SYSTEM_SETTINGS"
        const val REQUEST = "net.ryuya_dev.arrowscapture.REQUEST_SETTINGS"
        const val REPORT = "net.ryuya_dev.arrowscapture.SYSTEM_REPORT"
        const val PERMISSION = "android.permission.MANAGE_MEDIA_PROJECTION"
    }

    private val registered = AtomicBoolean(false)

    fun register() {
        val filter = if (system) IntentFilter(UPDATE) else IntentFilter(REQUEST).apply {
            addAction(REPORT)
        }
        context.registerReceiver(this, filter, PERMISSION, null, Context.RECEIVER_EXPORTED)
        registered.set(true)
    }

    fun close() {
        if (registered.compareAndSet(true, false)) context.unregisterReceiver(this)
    }

    override fun onReceive(context: Context, intent: Intent) {
        // 送信側にも受信側にも特権を要求し、メインループでは処理を予約するだけにする。
        if (system) {
            if (sentFromPackage == Settings.SYSTEM_UI && intent.action == UPDATE)
                receive(intent.extras ?: return)
        } else if (sentFromUid == Process.SYSTEM_UID) {
            when (intent.action) {
                REQUEST -> receive(null)
                REPORT -> receive(intent.extras ?: return)
            }
        }
    }

    private fun send(action: String, data: Bundle? = null) {
        val intent = Intent(action).setPackage(if (system) Settings.SYSTEM_UI else "android")
            .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
        if (data != null) intent.putExtras(data)
        val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true)
        context.sendBroadcast(intent, PERMISSION, options.toBundle())
    }

    fun request() = send(REQUEST)
    fun report(data: GuardReport) {
        check(system && data.host == Settings.SYSTEM)
        send(REPORT, data.toBundle())
    }
    fun update(settings: Bundle) = send(UPDATE, settings)
}

internal fun SharedPreferences.snapshot() = Bundle().also { data ->
    snapshot(data::putBoolean, data::putLong, data::putString)
}

/** 設定の型が壊れていても、読み取れない項目だけを既定値に戻す。 */
internal inline fun SharedPreferences.snapshot(
    putBoolean: (String, Boolean) -> Unit,
    putLong: (String, Long) -> Unit,
    putString: (String, String?) -> Unit,
) {
    for (option in Option.entries) {
        putBoolean(option.key, runCatching { getBoolean(option.key, option.initial) }
            .getOrElse { fallbackFor(option) })
    }
    putLong(Settings.RESET, runCatching { getLong(Settings.RESET, 0L) }.getOrDefault(0L))
    putString(VectorSafetyGate.KEY, runCatching { getString(VectorSafetyGate.KEY, null) }.getOrDefault(null))
}
