package net.ryuya_dev.arrowscapture.hook

import android.app.Activity
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.ResultReceiver
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import net.ryuya_dev.arrowscapture.AudioSelection
import net.ryuya_dev.arrowscapture.Settings

/** システム側で録画セッションの所有者を照合し、選択されたアプリの UID だけを返す。 */
class TargetBridge(private val context: Context, private val runtime: HostRuntime) :
    BroadcastReceiver() {
    private val worker = HandlerThread("ArrowsCapture-Target")

    fun register() {
        worker.start()
        try {
            context.registerReceiver(
                this,
                IntentFilter(ACTION),
                PERMISSION,
                Handler(worker.looper),
                Context.RECEIVER_EXPORTED,
            )
        } catch (error: Throwable) {
            worker.quitSafely()
            throw error
        }
    }

    fun close() {
        runCatching { context.unregisterReceiver(this) }
        worker.quitSafely()
    }

    override fun onReceive(context: Context, intent: Intent) {
        runCatching {
                val caller = sentFromUid
                if (
                    caller < 0 ||
                        intent.action != ACTION ||
                        intent.getStringExtra("operation") != "audio_uid" ||
                        sentFromPackage != Settings.SYSTEM_UI ||
                        context.packageManager.getPackageUid(Settings.SYSTEM_UI, 0) != caller
                )
                    return
                val result =
                    intent.getParcelableExtra("receiver", ResultReceiver::class.java) ?: return
                val uid =
                    if (runtime.active()) runCatching { resolve(caller) }.getOrNull() else null
                if (uid == null) result.send(Activity.RESULT_CANCELED, Bundle.EMPTY)
                else result.send(Activity.RESULT_OK, Bundle().apply { putInt("uid", uid) })
            }
            .onFailure(runtime::warn)
    }

    private fun resolve(caller: Int): Int? {
        val wm =
            Class.forName("android.os.ServiceManager")
                .getDeclaredMethod("getService", String::class.java)
                .invoke(null, "window") ?: return null
        synchronized(wm.required("mGlobalLock")) {
            val session =
                wm.required("mContentRecordingController").call("getContentRecordingSessionLocked")
                    ?: return null
            val display =
                wm.required("mRoot")
                    .call("getDisplayContent", session.call("getVirtualDisplayId") as Int)
                    ?: return null
            val info = display.required("mDisplayInfo")
            if (info.read("ownerPackageName") != Settings.SYSTEM_UI) return null
            return AudioSelection.allowedUid(
                session.call("getContentToRecord") as Int,
                info.required("ownerUid") as Int,
                caller,
                session.call("getTargetUid") as Int,
            )
        }
    }

    companion object {
        private const val ACTION = "net.ryuya_dev.arrowscapture.AUDIO_TARGET"
        private const val PERMISSION = "android.permission.MANAGE_MEDIA_PROJECTION"

        /** 結果は Binder スレッドで受け取り、呼び出し元のメインループに依存しない。 */
        fun request(context: Context): Int {
            val latch = CountDownLatch(1)
            var uid = -1
            val receiver =
                object : ResultReceiver(null) {
                    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                        if (resultCode == Activity.RESULT_OK)
                            uid = resultData?.getInt("uid", -1) ?: -1
                        latch.countDown()
                    }
                }
            val intent =
                Intent(ACTION)
                    .setPackage("android")
                    .putExtra("operation", "audio_uid")
                    .putExtra("receiver", receiver)
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true)
            context.sendBroadcast(intent, PERMISSION, options.toBundle())
            if (!latch.await(1500, TimeUnit.MILLISECONDS) || uid < 0)
                throw IOException("録画対象のアプリを確認できませんでした")
            return uid
        }
    }
}
