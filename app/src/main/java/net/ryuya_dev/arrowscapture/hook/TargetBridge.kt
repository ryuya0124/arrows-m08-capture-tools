package net.ryuya_dev.arrowscapture.hook

import android.app.Activity
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Parcel
import android.os.ResultReceiver
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
        val result =
            runCatching { intent.getParcelableExtra("receiver", ResultReceiver::class.java) }
                .onFailure(runtime::warn)
                .getOrNull() ?: return
        runCatching {
                val caller = sentFromUid
                val uid =
                    if (
                        caller >= 0 &&
                            intent.action == ACTION &&
                            intent.getStringExtra("operation") == "audio_uid" &&
                            sentFromPackage == Settings.SYSTEM_UI &&
                            systemUiUid(context) == caller &&
                            runtime.active()
                    ) {
                        resolve(caller)
                    } else null
                if (uid != null) {
                    result.send(Activity.RESULT_OK, Bundle().apply { putInt("uid", uid) })
                    return
                }
            }
            .onFailure(runtime::warn)
        runCatching { result.send(Activity.RESULT_CANCELED, Bundle.EMPTY) }.onFailure(runtime::warn)
    }

    private fun systemUiUid(context: Context): Int? =
        try {
            context.packageManager.getPackageUid(Settings.SYSTEM_UI, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            null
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

        /** 別プロセスでモジュール固有の匿名クラスを復元する必要がないようにする。 */
        private fun ResultReceiver.forTransport(): ResultReceiver {
            val parcel = Parcel.obtain()
            return try {
                writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                ResultReceiver.CREATOR.createFromParcel(parcel)
            } finally {
                parcel.recycle()
            }
        }

        /** 結果は Binder スレッドで受け取り、呼び出し元のメインループに依存しない。 */
        fun request(context: Context): Int {
            val latch = CountDownLatch(1)
            val uid = AtomicInteger(-1)
            val receiver =
                object : ResultReceiver(null) {
                    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                        try {
                            if (resultCode == Activity.RESULT_OK)
                                uid.set(resultData?.getInt("uid", -1) ?: -1)
                        } finally {
                            latch.countDown()
                        }
                    }
                }
            val intent =
                Intent(ACTION)
                    .setPackage("android")
                    .putExtra("operation", "audio_uid")
                    .putExtra("receiver", receiver.forTransport())
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true)
            context.sendBroadcast(intent, PERMISSION, options.toBundle())
            val target = if (latch.await(1500, TimeUnit.MILLISECONDS)) uid.get() else -1
            if (target < 0) throw IOException("録画対象のアプリを確認できませんでした")
            return target
        }
    }
}
