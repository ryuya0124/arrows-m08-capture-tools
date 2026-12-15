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
import android.os.Parcel
import android.os.ResultReceiver
import net.ryuya_dev.arrowscapture.Settings

/** システム側で録画セッションの所有者を照合し、選択されたアプリの UID だけを返す。 */
class TargetBridge(
    private val context: Context,
    private val runtime: HostRuntime,
    private val recording: RecordingHooks,
) :
    BroadcastReceiver() {
    private val worker = HandlerThread("ArrowsCapture-Target")

    @Volatile private var closed = false
    private var registered = false
    private lateinit var handler: Handler
    private val targets = AudioTargetCache()

    /** 録画側のロック内では予約だけを行い、確定後のセッションを専用スレッドで読む。 */
    internal fun sessionChanged() {
        if (!closed) handler.post {
            if (!closed) runCatching { currentTarget() }.onFailure(runtime::warn)
        }
    }

    @Synchronized
    fun register() {
        check(!closed && !registered)
        try {
            worker.start()
            handler = Handler(worker.looper)
            // 登録途中で例外になった場合も解除を試みる。
            registered = true
            context.registerReceiver(
                this,
                IntentFilter(ACTION),
                PERMISSION,
                handler,
                Context.RECEIVER_EXPORTED,
            )
            recording.targetBridge = this
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        if (recording.targetBridge === this) recording.targetBridge = null
        try {
            if (registered) runCatching { context.unregisterReceiver(this) }.onFailure(runtime::warn)
        } finally {
            registered = false
            runCatching { worker.quitSafely() }.onFailure(runtime::warn)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (closed || !runtime.available()) return
        runtime.runIfCurrent { receive(intent) }
    }

    private fun receive(intent: Intent) {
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
                            runtime.active()
                    ) {
                        val id = RecordingId(intent.getIntExtra("display", -1), intent.getIntExtra("task", -1))
                        currentTarget()?.resolve(id, caller)
                    } else null
                if (uid != null && !closed && runtime.active()) {
                    result.send(Activity.RESULT_OK, Bundle().apply { putInt("uid", uid) })
                    return
                }
            }
            .onFailure(runtime::warn)
        runCatching { result.send(Activity.RESULT_CANCELED, Bundle.EMPTY) }.onFailure(runtime::warn)
    }

    /** 先行通知が間に合わない場合も同じ経路で解決する。キャッシュは現在のセッションに限る。 */
    private fun currentTarget(): AudioTarget? {
        val wm = recording.windowManager ?: return null
        synchronized(wm.required("mGlobalLock")) {
            val controller = wm.required("mContentRecordingController")
            val session = controller.call("getContentRecordingSessionLocked")
            return targets.current(session) { readTarget(controller, it) }
        }
    }

    private fun readTarget(controller: Any, session: Any): AudioTarget? {
        val content = session.call("getContentToRecord") as Int
        if (content != 1 || session.call("isWaitingForConsent") != false) return null
        val display = controller.call("getDisplayContent") ?: return null
        val info = display.required("mDisplayInfo")
        if (info.read("ownerPackageName") != Settings.SYSTEM_UI) return null
        val id = RecordingId(session.call("getVirtualDisplayId") as Int, session.call("getTaskId") as Int)
        if (display.call("getDisplayId") != id.display) return null
        val uid = session.call("getTargetUid") as Int
        if (uid < 0) return null
        return AudioTarget(id, content, info.required("ownerUid") as Int, uid)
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
        internal fun request(context: Context, id: RecordingId, reply: (Int?) -> Unit) {
            val receiver =
                object : ResultReceiver(null) {
                    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                        reply(if (resultCode == Activity.RESULT_OK) resultData?.getInt("uid", -1) else null)
                    }
                }
            val intent =
                Intent(ACTION)
                    .setPackage("android")
                    .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY or Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra("operation", "audio_uid")
                    .putExtra("display", id.display)
                    .putExtra("task", id.task)
                    .putExtra("receiver", receiver.forTransport())
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true)
            context.sendBroadcast(intent, PERMISSION, options.toBundle())
        }
    }
}
