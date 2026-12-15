package net.ryuya_dev.arrowscapture.hook

import android.annotation.SuppressLint
import android.graphics.Point
import android.graphics.Rect
import android.os.Handler
import android.view.SurfaceControl
import android.view.SurfaceControl.Transaction
import android.view.WindowManager
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import net.ryuya_dev.arrowscapture.Option
import net.ryuya_dev.arrowscapture.RecordingTransform
import net.ryuya_dev.arrowscapture.RotationPolicy
import net.ryuya_dev.arrowscapture.SecureCapturePolicy

/** 純正の録画用ディスプレイに対して、合成前のミラーだけを調整する。 */
class RecordingHooks(private val runtime: HostRuntime) : HostHooks {
    private class Session(val token: Any, val initial: Int) {
        var activity: Any? = null
        var source: SurfaceControl? = null
        var mirror: SurfaceControl? = null
        var waiting = false
        var lastRotation = initial
        val policy = RotationPolicy(initial, true, true)
    }

    private val sessions = Collections.synchronizedMap(WeakHashMap<Any, Session>())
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

    override fun idleForHotReload() = sessions.isEmpty()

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
        runtime.hook(clear) { chain ->
            try {
                chain.proceed()
            } finally {
                sessions.remove(chain.thisObject)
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
            val session = sessions[recorder]
            if (runtime.active() && session != null) {
                runCatching {
                        if (
                            owned(recorder) &&
                                recorder.read("mContentRecordingSession") === session.token &&
                                recorder.read("mRecordedSurface") != null
                        ) {
                            // 180度の回転では縦横の寸法が変わらず、純正側が更新を省く場合がある。
                            val rotationChanged =
                                runtime.value(Option.ROTATION) &&
                                    rotationOf(recorder.required("mRecordedWindowContainer")) !=
                                        session.lastRotation
                            val window = session.activity?.call("findMainWindow", false)
                            val replace =
                                session.activity != null &&
                                    !session.waiting &&
                                    (window == null ||
                                        window.call("getSurfaceControl") !== session.source ||
                                        !available(window))
                            if (
                                rotationChanged ||
                                    replace ||
                                    session.waiting &&
                                        window != null &&
                                        available(window) &&
                                        (window.required("mWindowFrames").read("mFrame") as? Rect)
                                            ?.isEmpty == false
                            )
                                refresh(recorder)
                        }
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

    private fun owned(recorder: Any): Boolean =
        SecureCapturePolicy.ownsDisplay(
            recorder.required("mDisplayContent").required("mDisplayInfo").read("ownerPackageName")
        )

    private fun rotationOf(container: Any) =
        container.required("mDisplayContent").required("mDisplayInfo").required("rotation") as Int

    private fun available(window: Any): Boolean {
        val attrs = window.required("mAttrs") as WindowManager.LayoutParams
        return SecureCapturePolicy.canPin(
            attrs.flags,
            window.call("isAttached") == true,
            (window.call("getSurfaceControl") as? SurfaceControl)?.isValid == true,
        )
    }

    private fun transform(recorder: Any, tx: Transaction, bounds: Rect, output: Point) {
        val token = recorder.read("mContentRecordingSession") ?: return
        val type = token.call("getContentToRecord") as Int
        if (type !in 0..1) return
        val container = recorder.read("mRecordedWindowContainer") ?: return
        val rotation = rotationOf(container)
        val session =
            sessions[recorder]?.takeIf { it.token === token }
                ?: Session(token, rotation).also { sessions[recorder] = it }
        session.lastRotation = rotation
        val primary = recorder.read("mRecordedSurface") as? SurfaceControl ?: return
        val pin = type == 1 && runtime.value(Option.SINGLE_WINDOW)
        val rotate = runtime.value(Option.ROTATION)
        if (!pin && session.activity != null) {
            // 録画の途中で対象範囲が広がらないよう固定解除時は終了する。
            stop.invoke(recorder, 4)
            return
        }
        if (!pin && !rotate) return
        val source: Rect
        val surfaces: Set<SurfaceControl>
        if (pin) {
            val activity =
                session.activity
                    ?: checkNotNull(container.call("getTopMostActivity")).also {
                        session.activity = it
                    }
            val window = activity.call("findMainWindow", false)
            val frame = window?.required("mWindowFrames")?.read("mFrame") as? Rect
            if (
                window == null ||
                    frame == null ||
                    frame.isEmpty ||
                    !available(window) ||
                    output.x <= 0 ||
                    output.y <= 0
            ) {
                session.waiting = true
                allMirrors(recorder, primary).forEach { tx.setAlpha(it, 0f) }
                return
            }
            val target = window.call("getSurfaceControl") as SurfaceControl
            if (session.source !== target || session.mirror !== primary || !primary.isValid) {
                // 純正のトランザクションが適用される前に、タスクと追加レイヤーを一緒に外す。
                val next = mirrorSurface.invoke(null, target) as SurfaceControl
                check(next.isValid)
                val parent =
                    recorder.required("mDisplayContent").call("getSurfaceControl") as SurfaceControl
                val previous = allMirrors(recorder, primary)
                tx.reparent(next, parent)
                previous.forEach { if (it.isValid) tx.reparent(it, null) }
                recorder.write("mRecordedSurface", next)
                recorder.write("mMirroredSurfaces", arrayListOf(next))
                session.source = target
                session.mirror = next
            }
            session.waiting = false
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

    private fun allMirrors(recorder: Any, primary: SurfaceControl): Set<SurfaceControl> = buildSet {
        add(primary)
        val extra = runCatching { recorder.read("mMirroredSurfaces") }.getOrNull() as? List<*>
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
            val wm = recorder.required("mDisplayContent").required("mWmService")
            (wm.required("mH") as Handler).post {
                runCatching {
                        synchronized(wm.required("mGlobalLock")) {
                            val current = sessions[recorder] ?: return@synchronized
                            if (
                                !owned(recorder) ||
                                    recorder.read("mContentRecordingSession") !== current.token
                            )
                                return@synchronized
                            if (
                                current.activity != null &&
                                    (!runtime.active() || !runtime.value(Option.SINGLE_WINDOW))
                            ) {
                                stop.invoke(recorder, 4)
                            } else if (recorder.read("mRecordedSurface") != null) {
                                refresh(recorder)
                            }
                        }
                    }
                    .onFailure(runtime::warn)
            }
        }
    }

    private fun fail(recorder: Any, error: Throwable, tx: Transaction? = null) {
        runtime.warn(error)
        runCatching {
            if (
                !owned(recorder) ||
                    !runtime.value(Option.SINGLE_WINDOW) ||
                    recorder.read("mContentRecordingSession")?.call("getContentToRecord") != 1
            )
                return
            val surface = recorder.read("mRecordedSurface") as? SurfaceControl
            if (tx != null && surface != null)
                allMirrors(recorder, surface).forEach { runCatching { tx.setAlpha(it, 0f) } }
            stop.invoke(recorder, 4)
        }
    }
}
