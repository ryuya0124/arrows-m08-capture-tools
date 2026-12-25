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
    @Volatile private var handler: Handler? = null
    private val targets = AudioTargetCache()

    /** 録画側のロック内では予約だけを行い、確定後のセッションを専用スレッドで読む。 */
    internal fun sessionChanged() {
        if (!closed) handler?.post {
            if (!closed) runCatching { currentTarget() }.onFailure(runtime::warn)
        }
    }

    @Synchronized
    fun register() {
        check(!closed && !registered)
        try {
            worker.start()
            handler = Handler(worker.looper)
            context.registerReceiver(
                this,
                IntentFilter(ACTION),
                PERMISSION,
                handler,
                Context.RECEIVER_EXPORTED,
            )
            registered = true
            recording.targetBridge = this
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    @Synchronized
    fun close() {
        if (closed && !registered && !worker.isAlive) return
        closed = true
        if (recording.targetBridge === this) recording.targetBridge = null
        try {
            if (registered) context.unregisterReceiver(this)
            registered = false
        } finally {
            handler = null
            if (worker.isAlive) {
                worker.quitSafely()
                // 古い受信処理が残ったまま次の世代へ移らない。
                if (Thread.currentThread() !== worker) {
                    var interrupted = false
                    while (worker.isAlive) {
                        try {
                            worker.join()
                        } catch (_: InterruptedException) {
                            interrupted = true
                        }
                    }
                    if (interrupted) Thread.currentThread().interrupt()
                }
            }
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
        return recording.audioAccess?.current(wm, targets)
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

/** 録画開始前に端末ごとのセッションと仮想ディスプレイの取得経路を確定する。 */
internal class RecordingControllerAccess(manager: Class<*>) {
    private val controller = requireNotNull(manager.fieldOrNull("mContentRecordingController"))
    private val sessionGetter = controller.type.methodOrNull("getContentRecordingSessionLocked")
    private val sessionField = controller.type.fieldOrNull("mSession")
        ?: controller.type.fieldOrNull("mContentRecordingSession")
    private val displayGetter = controller.type.methodOrNull("getDisplayContent")
    private val displayField = controller.type.fieldOrNull("mDisplayContent")
    private val root = manager.fieldOrNull("mRoot")
    private val displayById = root?.type?.methodOrNull("getDisplayContent", Integer.TYPE)

    init {
        requireNotNull(manager.fieldOrNull("mGlobalLock"))
        val session = requireNotNull(sessionGetter?.returnType ?: sessionField?.type)
        for (name in listOf("getContentToRecord", "getVirtualDisplayId", "getTaskId", "getTargetUid")) {
            require(session.methodOrNull(name)?.returnType == Integer.TYPE) { "録画対象の取得に未対応です: $name" }
        }
        require(session.methodOrNull("isWaitingForConsent")?.returnType == java.lang.Boolean.TYPE)
        val display = requireNotNull(displayGetter?.returnType ?: displayField?.type ?: displayById?.returnType)
        require(display.methodOrNull("getDisplayId")?.returnType == Integer.TYPE)
        val info = requireNotNull(display.fieldOrNull("mDisplayInfo")).type
        require(info.fieldOrNull("ownerPackageName")?.type == String::class.java)
        require(info.fieldOrNull("ownerUid")?.type == Integer.TYPE)
    }

    fun current(manager: Any, cache: AudioTargetCache): AudioTarget? {
        synchronized(manager.required("mGlobalLock")) {
            val owner = controller.get(manager) ?: return null
            val session = if (sessionGetter != null) sessionGetter.invoke(owner) else sessionField?.get(owner)
            return cache.current(session) { readTarget(manager, owner, it) }
        }
    }

    private fun readTarget(manager: Any, owner: Any, session: Any): AudioTarget? {
        val content = session.call("getContentToRecord") as Int
        if (content != 1 || session.call("isWaitingForConsent") != false) return null
        val id = RecordingId(session.call("getVirtualDisplayId") as Int, session.call("getTaskId") as Int)
        val display = when {
            displayGetter != null -> displayGetter.invoke(owner)
            displayField != null -> displayField.get(owner)
            else -> displayById?.invoke(root?.get(manager), id.display)
        } ?: return null
        if (display.call("getDisplayId") != id.display) return null
        val info = display.required("mDisplayInfo")
        if (info.read("ownerPackageName") != Settings.SYSTEM_UI) return null
        val uid = session.call("getTargetUid") as Int
        if (uid < 0) return null
        return AudioTarget(id, content, info.required("ownerUid") as Int, uid)
    }
}
