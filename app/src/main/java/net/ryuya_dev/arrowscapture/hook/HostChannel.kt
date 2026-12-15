package net.ryuya_dev.arrowscapture.hook

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Process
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

    fun register() {
        val filter = if (system) IntentFilter(UPDATE) else IntentFilter(REQUEST).apply {
            addAction(REPORT)
        }
        context.registerReceiver(this, filter, PERMISSION, null, Context.RECEIVER_EXPORTED)
    }

    fun close() = context.unregisterReceiver(this)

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
    for (option in Option.entries) {
        data.putBoolean(option.key, runCatching { getBoolean(option.key, option.initial) }
            .getOrElse { fallbackFor(option) })
    }
    data.putLong(Settings.RESET, getLong(Settings.RESET, 0L))
    data.putString(VectorSafetyGate.KEY, getString(VectorSafetyGate.KEY, null))
}
