package net.ryuya_dev.arrowscapture.hook

import android.content.Context
import android.hardware.display.VirtualDisplay
import android.media.AudioPlaybackCaptureConfiguration.Builder
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import java.io.IOException
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import net.ryuya_dev.arrowscapture.AudioSelection
import net.ryuya_dev.arrowscapture.Option

/** M08 の録画ダイアログと、対応する録音設定の構築を結び付ける。 */
class AudioHooks(private val runtime: HostRuntime) : HostHooks {
    private companion object {
        const val ROW_TAG = "arrows_capture_audio_scope_row"
    }

    private val choices = AudioSelection(SystemClock::elapsedRealtime)
    private val dialogs = Collections.synchronizedMap(WeakHashMap<Any, WeakReference<Dialog>>())
    private val main = Handler(Looper.getMainLooper())
    private val attached = mutableListOf<WeakReference<Dialog>>()
    private val prune = object : Runnable {
        override fun run() {
            runtime.runIfCurrent { schedulePrune() }
        }
    }

    @Synchronized
    private fun schedulePrune() {
        main.removeCallbacks(prune)
        if (!runtime.active()) return
        choices.delayUntilExpiry()?.let { main.postDelayed(prune, it) }
    }

    private val restrictedStarts = AtomicInteger()
    private inner class RestrictedStart(val recorder: Any, val task: Int) {
        val targets = AudioTargetRequest(sender)
    }
    private val restricted = ThreadLocal<RestrictedStart?>()
    private val sender = ThreadPoolExecutor(
        1, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue(8),
    ) { task ->
        Thread(task, "ArrowsCapture-AudioTarget").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
    private class AudioFilter(val uid: Int) {
        var applied = false
    }
    private val audioFilter = ThreadLocal<AudioFilter>()
    private lateinit var options: Field

    override fun idleForHotReload() =
        choices.prune() &&
            synchronized(dialogs) {
                dialogs.values.none { it.get()?.row?.isAttachedToWindow == true }
            }

    override fun dispose() {
        sender.shutdownNow()
        suspendHooks()
    }

    override fun suspendHooks() {
        main.removeCallbacksAndMessages(null)
        choices.clear()
        fun restore() {
            attached.forEach { it.get()?.detach() }
            attached.clear()
            dialogs.clear()
        }
        if (Looper.myLooper() == main.looper) restore() else main.post { restore() }
    }

    override fun settingsChanged(changed: Int) {
        if (!runtime.active()) choices.clear()
        main.post {
            runtime.runIfCurrent {
                synchronized(dialogs) {
                    dialogs.forEach { (binder, ref) ->
                        runCatching { ref.get()?.refresh(binder) }.onFailure(runtime::warn)
                    }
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
                binder,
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
            if (runtime.available() && host != null)
                runCatching { dialogs[host]?.get()?.refresh(host) }.onFailure(runtime::warn)
            result
        }
        runtime.hook(request) { chain ->
            if (runtime.active())
                runCatching {
                        val target = key(chain.getArg(0)) ?: return@runCatching
                        val state = dialogs[chain.thisObject]?.get() ?: return@runCatching
                        choices.remember(target, state.scope.selectedItemPosition == 0)
                        schedulePrune()
                    }
                    .onFailure(runtime::warn)
            chain.proceed()
        }

        // 対象を確認できない場合は純正の録画開始エラーとして扱い、端末全体の録音に切り替えない。
        runtime.hook(start, strict = true) { chain ->
            if (!runtime.active()) return@hook chain.proceed()
            val recorder = checkNotNull(chain.thisObject)
            val target = runCatching { region.get(recorder) }.getOrElse {
                throw IOException("録画範囲を確認できませんでした", it)
            }
            val request = target?.let {
                val selected = key(it) ?: throw IOException("録画対象を識別できませんでした")
                if (choices.take(selected, runtime.value(Option.APP_AUDIO_ONLY)))
                    RestrictedStart(recorder, selected.taskId) else null
            }
            if (request != null) restrictedStarts.incrementAndGet()
            try {
                restricted.withValue(request) { chain.proceed() }
            } finally {
                if (request != null) {
                    request.targets.cancel()
                    restrictedStarts.decrementAndGet()
                }
            }
        }
        // 録画開始の同じスレッドで仮想ディスプレイが確定した時点から問い合わせる。
        // 先行取得に未対応の端末では、録音設定の構築時に改めて要求する。
        runCatching {
            val create = MediaProjection::class.java.getDeclaredMethod(
                "createVirtualDisplay", String::class.java, Integer.TYPE, Integer.TYPE,
                Integer.TYPE, Integer.TYPE, Surface::class.java, VirtualDisplay.Callback::class.java,
                Handler::class.java,
            )
            runtime.hook(create) { chain ->
                val display = chain.proceed()
                val request = restricted.get()
                if (display is VirtualDisplay && request != null) runCatching {
                    val id = RecordingId(display.display.displayId, request.task)
                    request.targets.prefetch(id) { reply ->
                        TargetBridge.request(checkNotNull(currentContext()), id, reply)
                    }
                }.onFailure(runtime::warn)
                display
            }
        }.onFailure(runtime::warn)

        // 録音設定の構築中に停止しても、選択済みのアプリ限定を解除しない。
        val abortRestricted = XposedInterface.Hooker { chain ->
            if (restrictedStarts.get() != 0 && restricted.get() != null)
                throw IOException("対象を限定した録音の開始を中止しました")
            chain.proceed()
        }
        runtime.hook(audio, strict = true, onStop = abortRestricted) { chain ->
            val startRequest = restricted.get() ?: return@hook chain.proceed()
            val uid =
                try {
                    val context = chain.args.firstOrNull { it is Context } as? Context
                    val display = startRequest.recorder.required("mVirtualDisplay") as VirtualDisplay
                    val id = RecordingId(display.display.displayId, startRequest.task)
                    startRequest.targets.request(id) { reply ->
                        TargetBridge.request(context ?: checkNotNull(currentContext()), id, reply)
                    }
                } catch (error: IOException) {
                    throw error
                } catch (error: Throwable) {
                    if (error is InterruptedException) Thread.currentThread().interrupt()
                    throw IOException("録音対象を確認できませんでした", error)
                }
            val filter = AudioFilter(uid)
            audioFilter.withValue(filter) {
                val result = chain.proceed()
                // 最適化などで構築フックを通らなかった録音は開始させない。
                if (!filter.applied) throw IOException("録音対象の限定を確認できませんでした")
                result
            }
        }
        runtime.hook(
            Builder::class.java.getDeclaredMethod("build"), strict = true, onStop = abortRestricted,
        ) { chain ->
            val filter = audioFilter.get()
            if (filter != null) {
                try {
                    (chain.thisObject as Builder).addMatchingUid(filter.uid)
                    filter.applied = true
                } catch (error: RuntimeException) {
                    throw IOException("録音対象のアプリを限定できませんでした", error)
                }
            }
            chain.proceed()
        }
        runtime.deoptimizeIfSafe(audio)
    }

    private fun key(target: Any?): AudioSelection.Target? =
        runCatching {
                val cookie =
                    target?.read("launchCookie")?.read("binder") as? IBinder
                        ?: return@runCatching null
                val taskId = target.read("taskId") as? Int ?: return@runCatching null
                AudioSelection.Target(cookie, taskId)
            }
            .onFailure(runtime::warn)
            .getOrNull()

    private inner class Dialog(
        val row: LinearLayout,
        val source: Spinner,
        val scope: Spinner,
        val audioSwitch: CompoundButton?,
    ) {
        val listeners = mutableListOf<ListenerBinding<*, *>>()

        fun detach() {
            listeners.forEach { runCatching { it.restore() }.onFailure(runtime::warn) }
            listeners.clear()
            runCatching { (row.parent as? ViewGroup)?.removeView(row) }.onFailure(runtime::warn)
        }

        fun refresh(binder: Any) {
            val app = binder.read("selectedScreenShareOption")?.read("mode") == 0
            val available =
                AudioSelection.canSelectScope(
                    audioSwitch?.isChecked ?: true,
                    source.visibility == View.VISIBLE,
                    source.isEnabled,
                    (source.selectedItem as? Enum<*>)?.name,
                )
            row.visibility = if (runtime.active() && app) View.VISIBLE else View.GONE
            scope.isEnabled = available
            row.alpha = if (available) 1f else .4f
        }
    }

    private fun attach(binder: Any) {
        val source = options.get(binder) as? Spinner ?: return
        val audioSwitch = runCatching { binder.optional("audioSwitch") as? CompoundButton }.getOrNull()
        val audio = runCatching { binder.optional("audioView") as? View }.getOrNull()
        val anchor =
            audio?.takeIf { it.parent is LinearLayout }
                ?: generateSequence<View>(source) { it.parent as? View }
                    .firstOrNull { (it.parent as? LinearLayout)?.orientation == LinearLayout.VERTICAL }
                ?: return
        val parent = anchor.parent as? LinearLayout ?: return
        val existing = dialogs[binder]?.get()
        if (existing != null && existing.source === source && existing.audioSwitch === audioSwitch &&
            existing.listeners.isNotEmpty() && existing.listeners.all { it.isInstalled() }) {
            existing.refresh(binder)
            if (existing.row.parent === parent) return
            (existing.row.parent as? ViewGroup)?.removeView(existing.row)
            insertRow(parent, anchor, existing.row)
            return
        }
        attached.removeAll { ref ->
            val old = ref.get() ?: return@removeAll true
            if (old === existing || old.source === source ||
                (audioSwitch != null && old.audioSwitch === audioSwitch)) {
                old.detach()
                true
            } else false
        }
        val context = source.context
        val locales = context.resources.configuration.locales
        val japanese = !locales.isEmpty && locales[0].language == "ja"
        fun textFor(ja: String, en: String) = if (japanese) ja else en
        val row =
            LinearLayout(context).apply {
                tag = ROW_TAG
                orientation = LinearLayout.VERTICAL
            }
        val label = TextView(context).apply {
            text = textFor("内部音声の範囲", "Playback audio")
        }
        val scope =
            Spinner(context, Spinner.MODE_DROPDOWN).apply {
                id = View.generateViewId()
                minimumHeight = (48 * resources.displayMetrics.density).toInt()
                adapter =
                    ArrayAdapter(
                            context,
                            android.R.layout.simple_spinner_item,
                            listOf(
                                textFor("対象アプリのみ", "Selected app only"),
                                textFor("端末全体", "Entire device"),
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
        val state = Dialog(row, source, scope, audioSwitch)
        state.refresh(binder)
        val binderRef = WeakReference(binder)
        fun refresh() {
            val host = binderRef.get() ?: return
            runtime.runIfCurrent {
                runCatching { state.refresh(host) }.onFailure(runtime::warn)
            }
        }
        val original = source.onItemSelectedListener
        val wrapper =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long,
                ) {
                    original?.onItemSelected(parent, view, position, id)
                    refresh()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {
                    original?.onNothingSelected(parent)
                    refresh()
                }
            }
        state.listeners += ListenerBinding(
            source, original, wrapper, { it.onItemSelectedListener },
            { view, listener -> view.onItemSelectedListener = listener },
        )
        source.onItemSelectedListener = wrapper
        if (audioSwitch != null) {
            // 読み取り失敗とリスナー未設定を区別し、純正のリスナーを失わないようにする。
            runCatching {
                    audioSwitch.read("mOnCheckedChangeListener")
                        as CompoundButton.OnCheckedChangeListener?
                }
                .onSuccess { previous ->
                    val checkedWrapper = CompoundButton.OnCheckedChangeListener { button, checked ->
                        previous?.onCheckedChanged(button, checked)
                        refresh()
                    }
                    state.listeners += ListenerBinding(
                        audioSwitch, previous, checkedWrapper,
                        { it.read("mOnCheckedChangeListener") as CompoundButton.OnCheckedChangeListener? },
                        { view, listener -> view.setOnCheckedChangeListener(listener) },
                    )
                    audioSwitch.setOnCheckedChangeListener(checkedWrapper)
                }
                .onFailure(runtime::warn)
        }
        try {
            insertRow(parent, anchor, row)
            val reference = WeakReference(state)
            dialogs[binder] = reference
            attached += reference
        } catch (error: Throwable) {
            state.detach()
            throw error
        }
    }

    private fun insertRow(parent: LinearLayout, anchor: View, row: LinearLayout) {
        for (index in parent.childCount - 1 downTo 0) {
            if (parent.getChildAt(index).tag == ROW_TAG) parent.removeViewAt(index)
        }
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
