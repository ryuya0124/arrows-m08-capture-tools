package net.ryuya_dev.arrowscapture

import net.ryuya_dev.arrowscapture.ui.ConfirmedSettings
import android.content.SharedPreferences
import dev.ryuya.xposedkit.CancelHandle
import dev.ryuya.xposedkit.UnlockGate
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import net.ryuya_dev.arrowscapture.guard.RuntimeHealthGuard
import net.ryuya_dev.arrowscapture.guard.VectorSafetyGate
import net.ryuya_dev.arrowscapture.hook.ArrowsCaptureModule
import net.ryuya_dev.arrowscapture.hook.HostRuntime
import net.ryuya_dev.arrowscapture.hook.snapshot
import org.junit.Assert.*
import org.junit.Test

class ModuleLifecycleTest {
    private fun reloadParam(calls: IntArray, readState: () -> Any?): HotReloadedParam {
        val handles = calls.indices.map { index ->
            testProxy<XposedInterface.HookHandle> { method, _ ->
                check(method == "unhook")
                calls[index]++
                null
            }
        }
        return testProxy { method, _ ->
            when (method) {
                "getOldHookHandles" -> handles
                "getSavedInstanceState" -> readState()
                else -> error("不正な状態で初期化に進みました: $method")
            }
        }
    }

    @Test
    fun invalidOrIncompleteSavedStateReleasesEveryOldHookOnce() {
        val module = ArrowsCaptureModule()
        val loader = javaClass.classLoader
        val states = listOf(
            null, "invalid", listOf(false, loader, "apk", "data"),
            listOf(false, "loader", "apk", "data", emptyList<String>()),
            listOf(false, loader, "apk", "data", listOf(42)),
            listOf(false, loader, "apk", "data", emptyList<String>(), 42),
        )
        for (state in states) {
            val calls = IntArray(3)
            module.onHotReloaded(reloadParam(calls) {
                assertArrayEquals(intArrayOf(0, 0, 0), calls)
                state
            })
            assertArrayEquals(intArrayOf(1, 1, 1), calls)
            module.onHotReloaded(reloadParam(IntArray(0)) { null })
            assertArrayEquals(intArrayOf(1, 1, 1), calls)
        }
    }

    @Test
    fun failedStateReadAlsoReleasesOldHooks() {
        val calls = IntArray(2)
        val param = reloadParam(calls) { error("保存状態を読み取れません") }
        assertThrows(IllegalStateException::class.java) { ArrowsCaptureModule().onHotReloaded(param) }
        assertArrayEquals(intArrayOf(1, 1), calls)
    }

    private fun loadedModule(process: String, isolated: Boolean): ArrowsCaptureModule {
        val module = ArrowsCaptureModule { isolated }
        module.onModuleLoaded(testProxy<ModuleLoadedParam> { method, _ ->
            check(method == "getProcessName")
            process
        })
        return module
    }

    @Test
    fun packageReadyRejectsOtherPackagesSecondaryAndIsolatedProcesses() {
        fun checkRejected(
            packageName: String = Settings.SYSTEM_UI,
            process: String = Settings.SYSTEM_UI,
            first: Boolean = true,
            isolated: Boolean = false,
        ) {
            val param = testProxy<PackageReadyParam> { method, _ ->
                when (method) {
                    "getPackageName" -> packageName
                    "isFirstPackage" -> first
                    else -> error("対象外のプロセスを初期化しました: $method")
                }
            }
            loadedModule(process, isolated).onPackageReady(param)
        }
        checkRejected(first = false)
        checkRejected(packageName = "other", process = "other")
        checkRejected(process = "${Settings.SYSTEM_UI}:secondary")
        checkRejected(isolated = true)
    }

    @Test
    fun systemServerRejectsIsolatedAndUnrelatedProcesses() {
        val param = testProxy<SystemServerStartingParam> { method, _ ->
            error("対象外のプロセスを初期化しました: $method")
        }
        loadedModule("system_server", isolated = true).onSystemServerStarting(param)
        loadedModule(Settings.SYSTEM_UI, isolated = false).onSystemServerStarting(param)
    }

    @Test
    fun snapshotFallsBackOnlyForMalformedPreferences() {
        val values = mutableMapOf<String, Any>(
            Settings.RESET to "invalid", VectorSafetyGate.KEY to 42,
            Option.ENABLED.key to "invalid", Option.ROTATION.key to false,
        )
        val prefs = testProxy<SharedPreferences> { method, _ ->
            check(method == "getAll")
            values
        }
        // 実機での Bundle への書き込みをマップで受け、キーと値の両方を検証する。
        fun read() = mutableMapOf<String, Any?>().also { result ->
            prefs.snapshot(result::set, result::set, result::set)
        }
        val fallback = read()
        assertEquals(0L, fallback[Settings.RESET])
        assertTrue(fallback.containsKey(VectorSafetyGate.KEY))
        assertNull(fallback[VectorSafetyGate.KEY])
        assertEquals(false, fallback[Option.ENABLED.key])
        assertEquals(false, fallback[Option.ROTATION.key])
        values[Settings.RESET] = 15L
        values[VectorSafetyGate.KEY] = "inspection"
        val valid = read()
        assertEquals(15L, valid[Settings.RESET])
        assertEquals("inspection", valid[VectorSafetyGate.KEY])
    }

    private class UnlockWait {
        val runtime = HostRuntime(HookTestHost().api, RuntimeHealthGuard()) { false }
        var unlocked = false
        var cancellations = 0
        var notifications = 0
        var calls = 0
        lateinit var signal: () -> Unit

        init {
            runtime.activate()
            val wait = UnlockGate.run(
                isUnlocked = { unlocked },
                subscribe = { check ->
                    signal = check
                    CancelHandle { cancellations++ }
                },
            ) {
                notifications++
                runtime.runIfCurrent { calls++ }
            }
            runtime.addRetireAction(wait)
        }
    }

    @Test
    fun retirementCancelsUnlockWaitBeforeLateNotification() {
        val wait = UnlockWait()
        assertTrue(wait.runtime.retireIfIdle { true })
        assertEquals(1, wait.cancellations)
        wait.unlocked = true
        wait.signal()
        assertEquals(0, wait.notifications)
        assertEquals(0, wait.calls)
        assertEquals(1, wait.cancellations)
    }

    @Test
    fun normalUnlockRunsAndUnsubscribesExactlyOnce() {
        val wait = UnlockWait()
        wait.signal()
        assertEquals(0, wait.calls)
        assertEquals(0, wait.cancellations)
        wait.unlocked = true
        repeat(2) { wait.signal() }
        assertEquals(1, wait.notifications)
        assertEquals(1, wait.calls)
        assertEquals(1, wait.cancellations)
        assertTrue(wait.runtime.retireIfIdle { true })
        assertEquals(1, wait.cancellations)
    }

    @Test
    fun malformedRemoteAndUiSettingsUseTheSameParser() {
        val values = Option.entries.associate { it.key to "不正" }
        val preferences = testProxy<SharedPreferences> { method, _ ->
            check(method == "getAll")
            values
        }
        val host = mutableMapOf<String, Boolean>()
        preferences.snapshot(host::set, { _, _ -> }, { _, _ -> })
        val ui = ConfirmedSettings().read(Any()) { values }
        for (option in Option.entries) assertEquals(ui[option], host[option.key])
        assertFalse(ui.getValue(Option.ENABLED))
        assertTrue(ui.getValue(Option.APP_AUDIO_ONLY))
    }
}
