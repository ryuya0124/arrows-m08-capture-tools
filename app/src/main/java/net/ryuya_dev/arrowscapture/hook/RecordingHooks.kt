package net.ryuya_dev.arrowscapture.hook

import android.annotation.SuppressLint
import android.graphics.Point
import android.graphics.Rect
import android.os.Handler
import android.os.SystemClock
import android.view.SurfaceControl
import android.view.SurfaceControl.Transaction
import android.view.WindowManager
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import net.ryuya_dev.arrowscapture.Option
import net.ryuya_dev.arrowscapture.RecordingTransform
import net.ryuya_dev.arrowscapture.RotationPolicy
import net.ryuya_dev.arrowscapture.SecureCapturePolicy

/** 純正の録画用ディスプレイに対して、合成前のミラーだけを調整する。 */
class RecordingHooks(private val runtime: HostRuntime) : HostHooks {
    private inner class Session(val token: Any, val initial: Int, wm: Any) : WindowPinState() {
        val handler = wm.required("mH") as Handler
        val lock = wm.required("mGlobalLock")
        val ownedMirror = OwnedMirror<SurfaceControl> { surface ->
            releases.add(surface)
            handler.post(drain)
        }
        val mirror get() = ownedMirror.current
        var source: SurfaceControl? = null
        var requested: SurfaceControl? = null
        var stopQueued = false
        var lastRotation = initial
        val output = Point()
        val policy = RotationPolicy(initial, true, true)
    }

    // 弱いキーの自動削除で解放処理を飛ばさない。終了通知の欠落は定期照合で補う。
    private val sessions = ConcurrentHashMap<Any, Session>()
    internal var audioAccess: RecordingControllerAccess? = null
        private set
    @Volatile internal var targetBridge: TargetBridge? = null
    @Volatile internal var windowManager: Any? = null
        private set

    // 録画開始時に同一プロセスの参照だけを保存し、音声の問い合わせで外部サービスを探さない。
    private fun rememberManager(recorder: Any?) {
        if (windowManager == null && recorder != null) {
            runCatching { recorder.read("mDisplayContent")?.read("mWmService") }
                .getOrNull()?.let { windowManager = it }
        }
    }

    private val changes = AtomicLong()
    private val changeToken = Any()
    private val releases = ConcurrentLinkedQueue<SurfaceControl>()
    private val drain = Runnable {
        while (true) {
            val surface = releases.poll() ?: break
            // 純正の Transaction.remove で既に解放された場合は二度解放しない。
            runCatching { if (surface.isValid) surface.release() }.onFailure(runtime::warn)
        }
    }
    private lateinit var stop: Method
    private val control = SurfaceControl::class.java
    private val integer = Integer.TYPE
    private val decimal = java.lang.Float.TYPE
    private val crop =
        Transaction::class.java.getDeclaredMethod("setWindowCrop", control, integer, integer)
    private val matrix =
        Transaction::class.java.getDeclaredMethod("setMatrix", control, decimal, decimal, decimal, decimal)

    @SuppressLint("BlockedPrivateApi")
    private fun resolveMirror() = control.getDeclaredMethod("mirrorSurface", control)

    private val mirrorSurface by lazy { resolveMirror() }

    override fun idleForHotReload() = sessions.isEmpty()

    private fun remove(recorder: Any, session: Session) {
        if (sessions.remove(recorder, session)) {
            session.requested = null
            session.source = null
            session.ownedMirror.clear()
        }
    }

    private fun reconcile(recorder: Any, session: Session) {
        if (sessions[recorder] !== session) return
        if (recorder.read("mContentRecordingSession") !== session.token ||
            recorder.required("mDisplayContent").optional("mRemoved") == true) {
            remove(recorder, session)
            return
        }
        val recorded = recorder.read("mRecordedSurface") as? SurfaceControl
        if (recorded == null) session.requested = null
        session.ownedMirror.clearIfDetached(recorded)
        if (session.mirror == null) session.source = null
    }

    override fun dispose() {
        cancelChanges()
        sessions.forEach { (recorder, session) -> remove(recorder, session) }
        drain.run()
    }

    override fun install(access: Access) {
        // 音声の取得経路がない端末でも映像側の登録は続ける。
        audioAccess = runCatching {
            RecordingControllerAccess(access.type("com.android.server.wm.WindowManagerService"))
        }.onFailure(runtime::warn).getOrNull()
        val owner = access.owner("mirror", "com.android.server.wm.ContentRecorder")
        val updateMirror = access.method(
            "mirror", owner, "updateMirroredSurface", Transaction::class.java,
            Rect::class.java, Point::class.java,
        )
        stop = access.method("stop", owner, "stopMediaProjection", integer)
        val clear = access.method("clear", owner, "clearContentRecordingSession")
        val update = access.method("update", owner, "updateRecording")
        // M08 は終了時に一時停止してからセッションを直接空にすることもある。
        val lifecycle = owner.declaredMethods.filter {
            when (it.name) {
                "setContentRecordingSession", "resetRecordingDisplay" -> it.parameterCount == 1
                "onRemoved", "pauseRecording", "stopRecording" -> it.parameterCount == 0
                else -> false
            }
        }
        for (method in (lifecycle + clear).distinct()) {
            val terminal = method == clear || method.name == "onRemoved"
            val changed = terminal || method.name == "setContentRecordingSession"
            val cleanup = XposedInterface.Hooker { chain ->
                val recorder = checkNotNull(chain.thisObject)
                if (changed) rememberManager(recorder)
                val session = sessions[recorder]
                var finished = false
                try {
                    chain.proceed().also { finished = true }
                } finally {
                    if (changed) targetBridge?.sessionChanged()
                    if (session != null) runCatching {
                        if (terminal && finished) remove(recorder, session)
                        else reconcile(recorder, session)
                    }.onFailure { error -> session.handler.post { runtime.warn(error) } }
                }
            }
            runtime.hook(method, onStop = cleanup, callback = cleanup)
        }
        val blackout = XposedInterface.Hooker { chain ->
            val result = chain.proceed()
            val recorder = checkNotNull(chain.thisObject)
            val session = sessions[recorder]
            if (session != null && session.restricted) {
                val tx = chain.getArg(0) as Transaction
                runCatching { protect(recorder, session, tx) }.onFailure { fail(recorder, it, tx) }
            }
            result
        }
        runtime.hook(updateMirror, onStop = blackout) { chain ->
            rememberManager(chain.thisObject)
            val result = chain.proceed()
            val recorder = checkNotNull(chain.thisObject)
            val tx = chain.getArg(0) as Transaction
            runCatching {
                val session = sessions[recorder]
                if (session != null && session.mustStop(pinEnabled()) && current(recorder, session)) {
                    protect(recorder, session, tx)
                } else if (runtime.active() && owned(recorder)) {
                    transform(recorder, tx, chain.getArg(1) as Rect, chain.getArg(2) as Point)
                }
            }.onFailure { fail(recorder, it, tx) }
            result
        }
        runtime.hook(update) { chain ->
            rememberManager(chain.thisObject)
            val result = chain.proceed()
            val recorder = checkNotNull(chain.thisObject)
            val session = sessions[recorder]
            if (session != null && !session.stopping) {
                runCatching {
                    if (!current(recorder, session)) return@runCatching
                    if (session.mustStop(pinEnabled())) {
                        requestStop(recorder, session)
                        return@runCatching
                    }
                    if (!runtime.active()) return@runCatching
                    val container = recorder.read("mRecordedWindowContainer") ?: return@runCatching
                    // 回転情報が一時的に欠けた場合も、固定先のフレームが空になれば映像を隠す。
                    val rotation = if (runtime.value(Option.ROTATION)) rotationOf(container) else null
                    if ((rotation != null && rotation != session.lastRotation) ||
                        needsWindowRefresh(session, container)) refresh(recorder, session)
                }.onFailure { fail(recorder, it) }
            }
            result
        }
    }

    private fun pinEnabled() = runtime.active() && runtime.value(Option.SINGLE_WINDOW)

    private fun owned(recorder: Any) =
        SecureCapturePolicy.ownsDisplay(
            recorder.read("mDisplayContent")?.read("mDisplayInfo")?.read("ownerPackageName")
        )

    private fun current(recorder: Any, session: Session) = sessions[recorder] === session &&
        recorder.read("mContentRecordingSession") === session.token && owned(recorder)

    private fun rotationOf(container: Any) =
        container.read("mDisplayContent")?.read("mDisplayInfo")?.read("rotation") as? Int

    private fun needsWindowRefresh(session: Session, container: Any): Boolean {
        if (!session.pinned) return session.waiting && container.call("getTopMostActivity") != null
        val window =
            session.activityRef?.get()?.call("findMainWindow", false) ?: return !session.waiting
        val surface = window.call("getSurfaceControl") as? SurfaceControl
        val frame = window.read("mWindowFrames")?.read("mFrame") as? Rect
        return session.needsRefresh(
            surface === session.source, available(window, surface), frame?.isEmpty != false,
        )
    }

    private fun available(window: Any, surface: SurfaceControl?): Boolean {
        val attrs = window.required("mAttrs") as WindowManager.LayoutParams
        return SecureCapturePolicy.canPin(
            attrs.flags, window.call("isAttached") == true, surface?.isValid == true,
        )
    }

    /** 停止要求は同じ録画か再確認し、外部サービスを呼ぶ純正処理はロック外で実行する。 */
    private fun requestStop(recorder: Any, session: Session) {
        session.beginStop()
        session.requested = null
        if (session.stopQueued) return
        session.stopQueued = session.handler.post {
            runtime.runIfCurrent(cleanup = true) {
                runCatching {
                    val valid = synchronized(session.lock) { current(recorder, session) }
                    if (valid) stop.invoke(recorder, 4)
                }.onFailure {
                    synchronized(session.lock) { session.stopQueued = false }
                    runtime.warn(it)
                }
            }
        }
    }

    private fun protect(recorder: Any, session: Session, tx: Transaction) {
        if (!current(recorder, session)) return
        try {
            hide(recorder, tx, session)
        } finally {
            requestStop(recorder, session)
        }
    }

    private fun hide(recorder: Any, tx: Transaction, session: Session) {
        val primary = recorder.read("mRecordedSurface") as? SurfaceControl ?: session.mirror ?: return
        var failure: Throwable? = null
        allMirrors(recorder, primary, session.mirror).forEach {
            try {
                if (it.isValid) tx.setAlpha(it, 0f)
            } catch (error: Throwable) {
                failure = error
            }
        }
        failure?.let { throw it }
    }

    private fun transform(
        recorder: Any, tx: Transaction, bounds: Rect, output: Point,
        prepared: SurfaceControl? = null, adopt: (() -> Unit)? = null,
        resetTransform: Boolean = false,
    ) {
        val token = recorder.read("mContentRecordingSession") ?: return
        val type = token.call("getContentToRecord") as Int
        if (type !in 0..1) return
        val pin = type == 1 && pinEnabled()
        val container = recorder.read("mRecordedWindowContainer")
        val rotation = container?.let(::rotationOf)
        val old = sessions[recorder]
        if (old != null && old.token !== token) remove(recorder, old)
        val session = sessions[recorder] ?: Session(
            token, rotation ?: 0, recorder.required("mDisplayContent").required("mWmService")
        ).also { sessions[recorder] = it }
        if (pin) session.restrict()
        session.output.set(output.x, output.y)
        if (session.mustStop(pin)) {
            protect(recorder, session, tx)
            return
        }
        if (container == null || rotation == null) {
            if (pin) {
                session.waiting = true
                hide(recorder, tx, session)
            }
            return
        }
        session.lastRotation = rotation
        val primary = recorder.read("mRecordedSurface") as? SurfaceControl ?: return
        val rotate = runtime.active() && runtime.value(Option.ROTATION)
        if (!pin && !rotate && !resetTransform) return
        val source: Rect
        val surfaces: Set<SurfaceControl>
        if (pin) {
            val activity = session.activity { container.call("getTopMostActivity") }
            val window = activity?.call("findMainWindow", false)
            val frame = window?.read("mWindowFrames")?.read("mFrame") as? Rect
            val target = window?.call("getSurfaceControl") as? SurfaceControl
            if (window == null || frame == null || frame.isEmpty || target == null ||
                !available(window, target) || output.x <= 0 || output.y <= 0) {
                session.waiting = true
                hide(recorder, tx, session)
                return
            }
            if (session.source !== target || session.mirror !== primary || !primary.isValid) {
                hide(recorder, tx, session)
                if (prepared == null || session.requested !== target) {
                    prepareMirror(recorder, session, target)
                    return
                }
                val parent = recorder.required("mDisplayContent").call("getSurfaceControl") as SurfaceControl
                val previous = allMirrors(recorder, primary, session.mirror)
                tx.reparent(prepared, parent)
                tx.setAlpha(prepared, 0f)
                tx.setVisibility(prepared, true)
                previous.forEach {
                    if (it.isValid && it !== prepared) {
                        tx.setVisibility(it, false)
                        tx.reparent(it, null)
                    }
                }
                recorder.write("mRecordedSurface", prepared)
                checkNotNull(adopt).invoke()
                recorder.replaceOptionalCollection("mMirroredSurfaces", prepared)
                session.source = target
            }
            source = frame
            surfaces = setOf(checkNotNull(session.mirror))
        } else {
            source = bounds
            surfaces = allMirrors(recorder, primary)
        }
        if (source.isEmpty || output.x <= 0 || output.y <= 0) return
        val turns = when {
            !rotate -> 0
            runtime.value(Option.IGNORE_HALF_TURNS) -> session.policy.update(rotation)
            else -> Math.floorMod(rotation - session.initial, 4)
        }
        val transform = RecordingTransform.fit(source.width(), source.height(), output.x, output.y, turns)
        for (surface in surfaces) {
            if (!surface.isValid) continue
            crop.invoke(tx, surface, source.width(), source.height())
            matrix.invoke(tx, surface, transform.a, transform.b, transform.c, transform.d)
            tx.setPosition(surface, transform.x, transform.y)
            if (pin) tx.setAlpha(surface, 1f)
        }
    }

    /** ミラー生成中は元の映像を隠し、生成後に同じ録画とウィンドウであることを再確認する。 */
    private fun prepareMirror(recorder: Any, session: Session, target: SurfaceControl) {
        if (session.requested === target) return
        session.requested = target
        val posted = session.handler.post {
            runtime.runIfCurrent(cleanup = true) {
                fun valid() = session.requested === target && !session.stopping &&
                    current(recorder, session) && pinEnabled()
                try {
                    if (!synchronized(session.lock) { valid() }) return@runIfCurrent
                    session.ownedMirror.prepare({
                        val created = mirrorSurface.invoke(null, target) as SurfaceControl
                        check(created !== target)
                        created
                    }) { next, adopt ->
                        check(next.isValid)
                        synchronized(session.lock) {
                            if (valid()) refresh(recorder, session, next, adopt)
                        }
                    }
                } catch (error: Throwable) {
                    synchronized(session.lock) {
                        if (sessions[recorder] === session && session.requested === target)
                            requestStop(recorder, session)
                    }
                    runtime.warn(error)
                } finally {
                    synchronized(session.lock) {
                        if (session.requested === target) session.requested = null
                    }
                }
            }
        }
        if (!posted) {
            session.requested = null
            throw IllegalStateException("録画ミラーの生成を予約できませんでした")
        }
    }

    private fun allMirrors(
        recorder: Any,
        primary: SurfaceControl,
        previous: SurfaceControl? = null,
    ): Set<SurfaceControl> = buildSet {
        add(primary)
        if (previous != null) add(previous)
        val extra = runCatching { recorder.optional("mMirroredSurfaces") }.getOrNull() as? Collection<*>
        extra?.filterIsInstanceTo(this)
    }

    private fun refresh(
        recorder: Any, session: Session,
        prepared: SurfaceControl? = null, adopt: (() -> Unit)? = null,
    ) {
        val container = recorder.read("mRecordedWindowContainer") ?: return
        if (recorder.read("mRecordedSurface") == null) return
        val tx = container.call("getSyncTransaction") as Transaction
        try {
            transform(recorder, tx, container.call("getBounds") as Rect, session.output,
                prepared, adopt, resetTransform = true)
        } catch (error: Throwable) {
            if (prepared != null && session.mirror !== prepared) {
                runCatching { tx.reparent(prepared, null) }
            }
            fail(recorder, error, tx)
        } finally {
            container.call("scheduleAnimation")
        }
    }

    private fun cancelChanges(): Long {
        val generation = changes.incrementAndGet()
        sessions.values.forEach { it.handler.removeCallbacksAndMessages(changeToken) }
        return generation
    }

    override fun settingsChanged(changed: Int) {
        if (!videoOptionsChanged(changed)) return
        val generation = cancelChanges()
        sessions.forEach { (recorder, session) ->
            session.handler.postAtTime({
                runtime.runIfCurrent {
                    runCatching {
                        synchronized(session.lock) {
                            if (generation != changes.get() || !runtime.available() ||
                                !current(recorder, session) || session.stopping) return@synchronized
                            if (session.mustStop(pinEnabled())) requestStop(recorder, session)
                            else refresh(recorder, session)
                        }
                    }.onFailure(runtime::warn)
                }
            }, changeToken, SystemClock.uptimeMillis())
        }
    }

    override fun suspendHooks() {
        cancelChanges()
        checkSessions(stopping = true)
    }

    override fun maintain() = checkSessions(stopping = !runtime.available())

    private fun checkSessions(stopping: Boolean) {
        drain.run()
        sessions.forEach { (recorder, session) ->
            session.handler.post {
                runtime.runIfCurrent(cleanup = true) {
                    runCatching {
                        synchronized(session.lock) {
                            if (sessions[recorder] !== session) return@synchronized
                            reconcile(recorder, session)
                            if (sessions[recorder] !== session) return@synchronized
                            if (session.mustStop(!stopping && pinEnabled())) {
                                requestStop(recorder, session)
                            } else if (stopping && !session.restricted) remove(recorder, session)
                        }
                    }.onFailure(runtime::warn)
                }
            }
        }
    }

    private fun fail(recorder: Any, error: Throwable, tx: Transaction? = null) {
        val session = sessions[recorder] ?: return
        session.handler.post { runtime.warn(error) }
        if (!session.restricted) return
        runCatching {
            if (tx != null) protect(recorder, session, tx) else requestStop(recorder, session)
        }.onFailure { failure -> session.handler.post { runtime.warn(failure) } }
    }
}

private val videoMask = Option.ENABLED.mask or Option.ROTATION.mask or
    Option.IGNORE_HALF_TURNS.mask or Option.SINGLE_WINDOW.mask

internal fun videoOptionsChanged(changed: Int) = changed and videoMask != 0
