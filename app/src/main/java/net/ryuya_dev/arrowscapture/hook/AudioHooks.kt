package net.ryuya_dev.arrowscapture.hook

import android.content.Context
import android.media.AudioPlaybackCaptureConfiguration.Builder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger
import net.ryuya_dev.arrowscapture.AudioSelection
import net.ryuya_dev.arrowscapture.BuildConfig
import net.ryuya_dev.arrowscapture.Option
import net.ryuya_dev.arrowscapture.R

/** M08 の録画ダイアログと、対応する録音設定の構築を結び付ける。 */
class AudioHooks(private val runtime: HostRuntime) : HostHooks {
    private val choices = AudioSelection(SystemClock::elapsedRealtime)
    private val dialogs = Collections.synchronizedMap(WeakHashMap<Any, WeakReference<Dialog>>())
    private val main = Handler(Looper.getMainLooper())
    private val starting = AtomicInteger()
    private val appOnly = ThreadLocal<Boolean>()
    private val audioUid = ThreadLocal<Int>()
    private lateinit var options: Field

    override fun idleForHotReload() =
        starting.get() == 0 &&
            choices.prune() &&
            synchronized(dialogs) {
                dialogs.values.none { it.get()?.row?.isAttachedToWindow == true }
            }

    override fun settingsChanged() {
        if (!runtime.active()) choices.clear()
        main.post {
            synchronized(dialogs) {
                dialogs.forEach { (binder, ref) ->
                    runCatching { ref.get()?.refresh(binder) }.onFailure(runtime::warn)
                }
            }
        }
    }

    override fun install(access: Access) {
        val prefix = "com.android.systemui.screenrecord."
        val media = access.owner("start", prefix + "ScreenMediaRecorder")
        val binder = access.owner("bind", prefix + "ScreenRecordPermissionViewBinder")
        val region = access.field("region", media, "mCaptureRegion")
        options = access.field("options", binder, "options")
        val start = access.method("start", media, "start")
        val audio = access.constructor("audio", prefix + "ScreenInternalAudioRecorder")
        val bind = access.method("bind", binder, "bind", View::class.java)
        val request =
            access.method("request", binder, "requestScreenCapture", region.type, Integer.TYPE)
        val selected =
            access.method(
                "selected",
                checkNotNull(binder.superclass),
                "onItemSelected",
                AdapterView::class.java,
                View::class.java,
                Integer.TYPE,
                java.lang.Long.TYPE,
            )

        runtime.hook(bind) { chain ->
            val result = chain.proceed()
            if (runtime.active())
                runCatching { attach(checkNotNull(chain.thisObject)) }.onFailure(runtime::warn)
            result
        }
        runtime.hook(selected) { chain ->
            val result = chain.proceed()
            val host = chain.thisObject
            if (host != null)
                runCatching { dialogs[host]?.get()?.refresh(host) }.onFailure(runtime::warn)
            result
        }
        runtime.hook(request) { chain ->
            if (runtime.active())
                runCatching {
                        val target = key(chain.getArg(0)) ?: return@runCatching
                        val state = dialogs[chain.thisObject]?.get() ?: return@runCatching
                        choices.remember(target, state.scope.selectedItemPosition == 0)
                        main.postDelayed({ choices.prune() }, AudioSelection.TTL)
                    }
                    .onFailure(runtime::warn)
            chain.proceed()
        }

        // 対象を確認できない場合は純正の録画開始エラーとして扱い、端末全体の録音に切り替えない。
        runtime.hook(start, strict = true) { chain ->
            if (!runtime.active()) return@hook chain.proceed()
            starting.incrementAndGet()
            try {
                val target = region.get(chain.thisObject)
                val fallback = runtime.value(Option.APP_AUDIO_ONLY)
                val only =
                    if (target == null) false
                    else key(target)?.let { choices.take(it, fallback) } ?: fallback
                appOnly.withValue(only) { chain.proceed() }
            } finally {
                starting.decrementAndGet()
            }
        }
        runtime.hook(audio, strict = true) { chain ->
            if (!runtime.active() || appOnly.get() != true) return@hook chain.proceed()
            val context = chain.args.filterIsInstance<Context>().single()
            val uid = TargetBridge.request(context)
            audioUid.withValue(uid) { chain.proceed() }
        }
        runtime.hook(Builder::class.java.getDeclaredMethod("build"), strict = true) { chain ->
            val uid = audioUid.get()
            if (uid != null && uid >= 0) (chain.thisObject as Builder).addMatchingUid(uid)
            chain.proceed()
        }
        runCatching { runtime.api.deoptimize(audio) }
    }

    private fun key(target: Any?): AudioSelection.Target? {
        val cookie = target?.read("launchCookie")?.read("binder") as? IBinder ?: return null
        return AudioSelection.Target(cookie, target.required("taskId") as Int)
    }

    private inner class Dialog(val row: LinearLayout, val source: Spinner, val scope: Spinner) {
        fun refresh(binder: Any) {
            val app = binder.read("selectedScreenShareOption")?.read("mode") == 0
            val available = AudioSelection.playback((source.selectedItem as? Enum<*>)?.name)
            row.visibility = if (runtime.active() && app) View.VISIBLE else View.GONE
            scope.isEnabled = available
            row.alpha = if (available) 1f else .4f
        }
    }

    private fun attach(binder: Any) {
        val source = options.get(binder) as Spinner
        if (dialogs[binder]?.get()?.source === source) return
        val audio = runCatching { binder.read("audioView") as? View }.getOrNull()
        val anchor =
            audio?.takeIf { it.parent is LinearLayout }
                ?: generateSequence<View>(source) { it.parent as? View }
                    .first { (it.parent as? LinearLayout)?.orientation == LinearLayout.VERTICAL }
        val parent = anchor.parent as LinearLayout
        val context = source.context
        val strings = context.createPackageContext(BuildConfig.APPLICATION_ID, 0)
        val row = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val label = TextView(context).apply { text = strings.getString(R.string.audio_scope) }
        val scope =
            Spinner(context, Spinner.MODE_DROPDOWN).apply {
                id = View.generateViewId()
                minimumHeight = (48 * resources.displayMetrics.density).toInt()
                adapter =
                    ArrayAdapter(
                            context,
                            android.R.layout.simple_spinner_item,
                            listOf(
                                strings.getString(R.string.audio_target),
                                strings.getString(R.string.audio_device),
                            ),
                        )
                        .apply {
                            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                        }
                setSelection(if (runtime.value(Option.APP_AUDIO_ONLY)) 0 else 1)
            }
        label.labelFor = scope.id
        row.addView(label, -1, -2)
        row.addView(scope, -1, -2)
        val state = Dialog(row, source, scope)
        state.refresh(binder)
        val original = source.onItemSelectedListener
        source.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long,
                ) {
                    original?.onItemSelected(parent, view, position, id)
                    runCatching { state.refresh(binder) }.onFailure(runtime::warn)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {
                    original?.onNothingSelected(parent)
                    runCatching { state.refresh(binder) }.onFailure(runtime::warn)
                }
            }
        dialogs[binder] = WeakReference(state)
        parent.addView(row, parent.indexOfChild(anchor) + 1, LinearLayout.LayoutParams(-1, -2))
    }

    private inline fun <T> ThreadLocal<T>.withValue(value: T, block: () -> Any?): Any? {
        val old = get()
        set(value)
        return try {
            block()
        } finally {
            if (old == null) remove() else set(old)
        }
    }
}
