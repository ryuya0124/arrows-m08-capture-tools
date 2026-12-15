package net.ryuya_dev.arrowscapture.hook

import android.annotation.SuppressLint
import android.graphics.Point
import android.graphics.Rect
import android.os.Handler
import android.view.SurfaceControl
import android.view.SurfaceControl.Transaction
import android.view.WindowManager
import java.lang.reflect.Method
import java.util.WeakHashMap
import net.ryuya_dev.arrowscapture.Option
import net.ryuya_dev.arrowscapture.RecordingTransform
import net.ryuya_dev.arrowscapture.RotationPolicy
import net.ryuya_dev.arrowscapture.SecureCapturePolicy

/** 純正の録画用ディスプレイに対して、合成前のミラーだけを調整する。 */
class RecordingHooks(private val runtime: HostRuntime) : HostHooks {
    private class Session(val token: Any, val initial: Int) : WindowPinState() {
        var source: SurfaceControl? = null
        var mirror: SurfaceControl? = null
        var lastRotation = initial
        val policy = RotationPolicy(initial, true, true)
    }

    private val sessions = WeakHashMap<Any, Session>()

    private lateinit var updateMirror: Method
    private lateinit var fetchSize: Method
    private lateinit var stop: Method
    private val control = SurfaceControl::class.java
    private val integer = Integer.TYPE
    private val decimal = java.lang.Float.TYPE
    private val crop =
        Transaction::class.java.getDeclaredMethod("setWindowCrop", control, integer, integer)
    private val matrix =
        Transaction::class
            .java
            .getDeclaredMethod("setMatrix", control, decimal, decimal, decimal, decimal)

    // system_server の ContentRecorder と同じ環境でのみ、固定を有効にしたときに解決する。
    @SuppressLint("BlockedPrivateApi")
    private fun resolveMirror() = control.getDeclaredMethod("mirrorSurface", control)

    private val mirrorSurface by lazy { resolveMirror() }

    private fun sessionFor(recorder: Any) = synchronized(sessions) { sessions[recorder] }

    override fun idleForHotReload() =
        synchronized(sessions) {
            sessions.keys.removeAll { recorder ->
                runCatching { recorder.read("mContentRecordingSession") == null }.getOrDefault(false)
            }
            sessions.isEmpty()
        }

    override fun dispose() {
        synchronized(sessions) { sessions.clear() }
    }

    override fun install(access: Access) {
        val owner = access.owner("mirror", "com.android.server.wm.ContentRecorder")
        updateMirror =
            access.method(
                "mirror",
                owner,
                "updateMirroredSurface",
                Transaction::class.java,
                Rect::class.java,
                Point::class.java,
            )
        fetchSize = access.method("size", owner, "fetchSurfaceSizeIfPresent")
        stop = access.method("stop", owner, "stopMediaProjection", integer)
        val clear = access.method("clear", owner, "clearContentRecordingSession")
        val update = access.method("update", owner, "updateRecording")
        val removed =
            owner.declaredMethods.firstOrNull { it.name == "onRemoved" && it.parameterCount == 0 }
        // 一時停止でも呼ばれる stopRecording では固定先を破棄しない。
        for (method in listOfNotNull(clear, removed).distinct()) {
            runtime.hook(method) { chain ->
                try {
                    chain.proceed()
                } finally {
                    synchronized(sessions) { sessions.remove(chain.thisObject) }
                }
            }
        }
        runtime.hook(updateMirror) { chain ->
            val result = chain.proceed()
            val recorder = checkNotNull(chain.thisObject)
            if (runtime.active()) {
                runCatching {
                        if (owned(recorder))
                            transform(
                                recorder,
                                chain.getArg(0) as Transaction,
                                chain.getArg(1) as Rect,
                                chain.getArg(2) as Point,
                            )
                    }
                    .onFailure { fail(recorder, it, chain.getArg(0) as? Transaction) }
            }
            result
        }
        runtime.hook(update) { chain ->
            val result = chain.proceed()
            val recorder = checkNotNull(chain.thisObject)
            val session = sessionFor(recorder)
            if (runtime.active() && session != null && !session.stopping) {
                runCatching {
                        if (
                            !owned(recorder) ||
                                recorder.read("mContentRecordingSession") !== session.token ||
                                recorder.read("mRecordedSurface") == null
                        ) return@runCatching
                        if (session.mustStop(runtime.value(Option.SINGLE_WINDOW))) {
                            stopOnce(recorder, session)
                            return@runCatching
                        }
                        val container =
                            recorder.read("mRecordedWindowContainer") ?: return@runCatching
                        val rotation = rotationOf(container) ?: return@runCatching
                        // 180度の回転では縦横の寸法が変わらず、純正側が更新を省く場合がある。
                        if (
                            (runtime.value(Option.ROTATION) && rotation != session.lastRotation) ||
                                needsWindowRefresh(session, container)
                        ) refresh(recorder)
                    }
                    .onFailure { fail(recorder, it) }
            }
            result
        }
        // 短いセッション終了処理が呼び出し元に展開された場合にも後始末を行う。
        owner.declaredMethods
            .filter {
                it.name in
                    setOf(
                        "stopRecording",
                        "onRemoved",
                        "startRecordingIfNeeded",
                        "onConfigurationChanged",
                    )
            }
            .forEach { runCatching { runtime.api.deoptimize(it) } }
    }

    private fun owned(recorder: Any) =
        SecureCapturePolicy.ownsDisplay(
            recorder.read("mDisplayContent")?.read("mDisplayInfo")?.read("ownerPackageName")
        )

    private fun rotationOf(container: Any) =
        container.read("mDisplayContent")?.read("mDisplayInfo")?.read("rotation") as? Int

    private fun needsWindowRefresh(session: Session, container: Any): Boolean {
        if (!session.pinned) {
            return session.waiting && container.call("getTopMostActivity") != null
        }
        val window =
            session.activityRef?.get()?.call("findMainWindow", false) ?: return !session.waiting
        val surface = window.call("getSurfaceControl") as? SurfaceControl
        if (!session.waiting) return surface !== session.source || !available(window, surface)
        return available(window, surface) &&
            (window.read("mWindowFrames")?.read("mFrame") as? Rect)?.isEmpty == false
    }

    private fun available(window: Any, surface: SurfaceControl?): Boolean {
        val attrs = window.required("mAttrs") as WindowManager.LayoutParams
        return SecureCapturePolicy.canPin(
            attrs.flags,
            window.call("isAttached") == true,
            surface?.isValid == true,
        )
    }

    private fun stopOnce(recorder: Any, session: Session?) {
        if (session == null || session.beginStop()) stop.invoke(recorder, 4)
    }

    private fun transform(recorder: Any, tx: Transaction, bounds: Rect, output: Point) {
        val token = recorder.read("mContentRecordingSession") ?: return
        val type = token.call("getContentToRecord") as Int
        if (type !in 0..1) return
        val container = recorder.read("mRecordedWindowContainer") ?: return
        val rotation = rotationOf(container) ?: return
        val session =
            synchronized(sessions) {
                sessions[recorder]?.takeIf { it.token === token }
                    ?: Session(token, rotation).also { sessions[recorder] = it }
            }
        if (session.stopping) return
        session.lastRotation = rotation
        val primary = recorder.read("mRecordedSurface") as? SurfaceControl ?: return
        val pin = type == 1 && runtime.value(Option.SINGLE_WINDOW)
        val rotate = runtime.value(Option.ROTATION)
        if (session.mustStop(pin)) {
            // 録画の途中で対象範囲が広がらないよう固定解除時は終了する。
            stopOnce(recorder, session)
            return
        }
        if (!pin && session.waiting) {
            session.waiting = false
            allMirrors(recorder, primary).forEach { if (it.isValid) tx.setAlpha(it, 1f) }
        }
        if (!pin && !rotate) return
        val source: Rect
        val surfaces: Set<SurfaceControl>
        if (pin) {
            val activity = session.activity { container.call("getTopMostActivity") }
            val window = activity?.call("findMainWindow", false)
            val frame = window?.read("mWindowFrames")?.read("mFrame") as? Rect
            val target = window?.call("getSurfaceControl") as? SurfaceControl
            if (
                window == null ||
                    frame == null ||
                    frame.isEmpty ||
                    target == null ||
                    !available(window, target) ||
                    output.x <= 0 ||
                    output.y <= 0
            ) {
                session.waiting = true
                allMirrors(recorder, primary, session.mirror).forEach {
                    if (it.isValid) tx.setAlpha(it, 0f)
                }
                return
            }
            if (session.source !== target || session.mirror !== primary || !primary.isValid) {
                // 純正のトランザクションが適用される前に、タスクと追加レイヤーを一緒に外す。
                val next = mirrorSurface.invoke(null, target) as SurfaceControl
                check(next.isValid)
                val parent =
                    recorder.required("mDisplayContent").call("getSurfaceControl") as SurfaceControl
                val previous = allMirrors(recorder, primary, session.mirror)
                tx.reparent(next, parent)
                tx.setVisibility(next, true)
                previous.forEach {
                    if (it.isValid && it !== next) {
                        tx.setVisibility(it, false)
                        tx.reparent(it, null)
                    }
                }
                recorder.write("mRecordedSurface", next)
                recorder.replaceOptionalCollection("mMirroredSurfaces", next)
                session.source = target
                session.mirror = next
            }
            source = frame
            surfaces = setOf(checkNotNull(session.mirror))
        } else {
            source = bounds
            surfaces = allMirrors(recorder, primary)
        }
        if (source.isEmpty || output.x <= 0 || output.y <= 0) return
        val turns =
            when {
                !rotate -> 0
                runtime.value(Option.IGNORE_HALF_TURNS) -> session.policy.update(rotation)
                else -> Math.floorMod(rotation - session.initial, 4)
            }
        val transform =
            RecordingTransform.fit(source.width(), source.height(), output.x, output.y, turns)
        for (surface in surfaces) {
            if (!surface.isValid) continue
            crop.invoke(tx, surface, source.width(), source.height())
            matrix.invoke(tx, surface, transform.a, transform.b, transform.c, transform.d)
            tx.setPosition(surface, transform.x, transform.y)
            if (pin) tx.setAlpha(surface, 1f)
        }
    }

    private fun allMirrors(
        recorder: Any,
        primary: SurfaceControl,
        previous: SurfaceControl? = null,
    ): Set<SurfaceControl> = buildSet {
        add(primary)
        if (previous != null) add(previous)
        val extra = runCatching { recorder.read("mMirroredSurfaces") }.getOrNull() as? Collection<*>
        extra?.filterIsInstanceTo(this)
    }

    private fun refresh(recorder: Any) {
        val container = recorder.read("mRecordedWindowContainer") ?: return
        val size = fetchSize.invoke(recorder) as? Point ?: return
        val tx = container.call("getSyncTransaction") as Transaction
        updateMirror.invoke(recorder, tx, container.call("getBounds"), size)
        container.call("scheduleAnimation")
    }

    override fun settingsChanged() {
        val recorders = synchronized(sessions) { sessions.keys.toList() }
        for (recorder in recorders) {
            runCatching { postSettingsChange(recorder) }.onFailure(runtime::warn)
        }
    }

    private fun postSettingsChange(recorder: Any) {
        val wm = recorder.read("mDisplayContent")?.read("mWmService") ?: return
        (wm.required("mH") as Handler).post {
            runCatching {
                    synchronized(wm.required("mGlobalLock")) {
                        val current = sessionFor(recorder) ?: return@synchronized
                        if (
                            current.stopping ||
                                !owned(recorder) ||
                                recorder.read("mContentRecordingSession") !== current.token
                        ) return@synchronized
                        if (current.mustStop(runtime.active() && runtime.value(Option.SINGLE_WINDOW))) {
                            stopOnce(recorder, current)
                        } else if (recorder.read("mRecordedSurface") != null) {
                            refresh(recorder)
                        }
                    }
                }
                .onFailure(runtime::warn)
        }
    }

    private fun fail(recorder: Any, error: Throwable, tx: Transaction? = null) {
        runtime.warn(error)
        runCatching {
                val token = recorder.read("mContentRecordingSession") ?: return
                val session = sessionFor(recorder)?.takeIf { it.token === token }
                if (
                    !owned(recorder) ||
                        (!runtime.value(Option.SINGLE_WINDOW) && session?.pinned != true) ||
                        token.call("getContentToRecord") != 1
                ) return
                val surface = recorder.read("mRecordedSurface") as? SurfaceControl
                if (tx != null && surface != null) {
                    allMirrors(recorder, surface, session?.mirror).forEach {
                        runCatching { if (it.isValid) tx.setAlpha(it, 0f) }
                    }
                }
                stopOnce(recorder, session)
            }
            .onFailure(runtime::warn)
    }
}
