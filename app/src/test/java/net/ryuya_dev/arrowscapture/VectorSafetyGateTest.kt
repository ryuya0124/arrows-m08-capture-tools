package net.ryuya_dev.arrowscapture

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import java.lang.reflect.Proxy
import net.ryuya_dev.arrowscapture.hook.ArrowsCaptureModule
import net.ryuya_dev.arrowscapture.hook.HostRuntime
import net.ryuya_dev.arrowscapture.guard.DaemonGeneration
import net.ryuya_dev.arrowscapture.guard.RuntimeHealthGuard
import net.ryuya_dev.arrowscapture.guard.ServerGeneration
import net.ryuya_dev.arrowscapture.guard.VectorInspection
import net.ryuya_dev.arrowscapture.guard.VectorSafetyGate
import net.ryuya_dev.arrowscapture.guard.VectorSafetyState.*
import net.ryuya_dev.arrowscapture.ui.VectorDiagnostics
import net.ryuya_dev.arrowscapture.ui.permitsReload
import org.junit.Assert.*
import org.junit.Test

class VectorSafetyGateTest {
    private val boot = "12345678-abcd-4321-a111-123456789abc"
    private val daemon = DaemonGeneration(boot, 84, 42)
    private val first = ServerGeneration(1, 500)
    private val second = ServerGeneration(2, 700)
    private val now = 1000L
    private val verified = VectorInspection(HEALTHY, daemon, first, now)
    private val dirty = verified.copy(state = CONTAMINATED)
    private val health = RuntimeHealthGuard()
    private val gate = VectorSafetyGate()

    @Test fun moduleRefusesBeforeReadingExtrasOrSavingState() {
        val param = Proxy.newProxyInstance(
            HotReloadingParam::class.java.classLoader, arrayOf(HotReloadingParam::class.java),
        ) { _, method, _ -> error("拒否前に呼び出されました: ${method.name}") } as HotReloadingParam
        for (contaminated in listOf(true, false)) {
            val module = ArrowsCaptureModule()
            fun field(name: String) = module.javaClass.getDeclaredField(name).apply {
                isAccessible = true
            }.get(module)
            if (contaminated) (field("safety") as VectorSafetyGate).observe(first, dirty)
            else (field("health") as RuntimeHealthGuard).emergencyStop()
            assertFalse(module.onHotReloading(param))
            assertEquals(false, field("retired"))
        }
    }

    @Test fun firstBootAndUnverifiedRestart() {
        assertFalse(gate.onHotReloading(null, health, now, null))
        assertTrue(gate.onHotReloading(first, health, now, null))
        assertFalse(gate.onHotReloading(second, health, now, null))
        assertEquals(RESTARTED, gate.result.state)
        assertFalse(gate.onHotReloading(second, health, now, verified.encode()))
        assertTrue(gate.onHotReloading(second, health, now, verified.copy(server = second).encode()))
        assertTrue(gate.permitsHostWork(health, now))
        assertFalse(gate.onHotReloading(second, health, now + 16_000, null))
    }

    @Test fun startupAfterRestartAndElapsedOnlyChangeRequireFreshInspection() {
        val cold = VectorSafetyGate()
        cold.observe(ServerGeneration(3, 700))
        assertEquals(RESTARTED, cold.result.state)
        gate.observe(first, verified)
        gate.observe(first.copy(elapsed = 501))
        assertEquals(RESTARTED, gate.result.state)
        assertFalse(gate.permitsHostWork(health, now))
        gate.observe(first, verified)
        gate.observe(first.copy(count = 2))
        assertEquals(RESTARTED, gate.result.state)
    }

    @Test fun contaminationSurvivesSoftRestartMissingDataAndHealthRecovery() {
        gate.observe(first, VectorInspection.decode(dirty.encode()))
        health.emergencyStop()
        val ok = RuntimeHealthGuard.Sample(2_000_000, descriptors = 20, limit = 1000, heapRatio = .2)
        health.observe(ok, now)
        health.observe(ok, now + 31_000)
        assertFalse(health.tripped)
        gate.observe(null, VectorInspection.unknown)
        gate.observe(second, verified.copy(server = second))
        assertEquals(CONTAMINATED, gate.result.state)
        assertEquals(second, gate.result.server)
        assertFalse(gate.onHotReloading(second, health, now, verified.copy(server = second).encode()))
        assertFalse(gate.permitsHostWork(health, Long.MAX_VALUE))
    }

    @Test fun onlyANewKernelClearsContamination() {
        gate.observe(first, dirty)
        for (next in listOf(daemon.copy(pid = 9), daemon.copy(start = 33))) {
            gate.observe(first, daemon = next)
            gate.observe(first, verified.copy(daemon = next))
            assertEquals(CONTAMINATED, gate.result.state)
            assertFalse(gate.permitsHostWork(health, now))
        }
        val next = daemon.copy(boot = boot.replaceFirst("1", "3"))
        gate.observe(first, daemon = next)
        assertEquals(UNKNOWN, gate.result.state)
        assertFalse(gate.permitsHostWork(health, now))
        gate.observe(first, verified.copy(daemon = next, boot = next.boot))
        assertTrue(gate.permitsHostWork(health, now))
    }

    @Test fun m08NormalBootMigratesOldRecordAndAllowsNonRootActions() {
        val server = ServerGeneration(2, 131659)
        val time = 180_000L
        gate.restore(VectorInspection.decode("RESTARTED null null null 2 131659 0"), null, time)
        assertTrue(gate.onHotReloading(server, health, time, null))
        val normal = VectorInspection(NO_ROOT, server = server, checkedAt = time)
        gate.observe(server, normal)
        assertEquals(normal, VectorInspection.decode(gate.result.encode()))
        assertTrue(gate.result.allowsActions)
        assertTrue(permitsReload(true, gate.result, time))
        assertFalse(permitsReload(false, gate.result, time))
        assertTrue(gate.onHotReloading(server, health, time, normal.encode()))
        assertFalse(permitsReload(true, normal, time + 16_000))
        assertTrue(gate.permitsHostWork(health, time + 16_000))
        assertTrue(gate.onHotReloading(server, health, time + 16_000, null))
    }

    @Test fun firstObservationThresholdsAreInclusive() {
        for (server in listOf(ServerGeneration(2, 299999), ServerGeneration(3, 1),
            ServerGeneration(1, 300000), ServerGeneration(2, 300001))) {
            val current = VectorSafetyGate()
            val normal = VectorInspection(NO_ROOT, server = server, checkedAt = 310000)
            current.observe(server, normal)
            val allowed = server == ServerGeneration(2, 299999)
            assertEquals(if (allowed) NO_ROOT else RESTARTED, current.result.state)
            assertEquals(allowed, permitsReload(true, normal, 310000))
            assertEquals(allowed, current.onHotReloading(server, health, 310000, normal.encode()))
            assertEquals(allowed, current.permitsHostWork(health, 310000))
        }
    }

    @Test fun restoredBaselineDetectsEitherChangeAndKeepsRestartAfterRootLoss() {
        for (changed in listOf(first.copy(count = 2), first.copy(elapsed = 501))) {
            val baseline = VectorInspection(NO_ROOT, server = first, checkedAt = now)
            val current = VectorSafetyGate()
            current.restore(VectorInspection.decode(baseline.encode()), null, now)
            val nonRoot = baseline.copy(server = changed)
            current.observe(changed, nonRoot)
            assertEquals(RESTARTED, current.result.state)
            val cold = VectorSafetyGate()
            cold.restore(VectorInspection.decode(current.result.encode()), null, now)
            assertFalse(cold.onHotReloading(changed, health, now, nonRoot.encode()))
            assertFalse(cold.permitsHostWork(health, now))
            assertFalse(permitsReload(true, cold.result, now))
            cold.observe(changed, verified.copy(server = changed))
            assertTrue(cold.permitsHostWork(health, now))
            val lost = VectorSafetyGate()
            lost.restore(VectorInspection.decode(cold.result.encode()), null, now)
            lost.observe(changed, nonRoot)
            assertEquals(RESTARTED, lost.result.state)
        }
    }

    @Test fun savedContaminationBlocksNonRootEvenWithChangedServer() {
        val normal = VectorInspection(NO_ROOT, server = second, checkedAt = now)
        gate.restore(VectorInspection.decode(dirty.encode()), null, now)
        gate.observe(second, normal)
        assertEquals(CONTAMINATED, gate.result.state)
        assertFalse(gate.onHotReloading(second, health, now, normal.encode()))
        assertFalse(gate.permitsHostWork(health, now))
        assertFalse(permitsReload(true, gate.result, now))
        val cold = VectorSafetyGate()
        cold.restore(gate.result, boot.replaceFirst("1", "3"), now)
        cold.observe(second, normal)
        assertTrue(cold.permitsHostWork(health, now))
    }

    @Test fun rootDenialDiffersFromInconclusiveFdInspection() {
        assertEquals(NO_ROOT, VectorDiagnostics.parseProbe("", 1, now).state)
        assertEquals(NO_ROOT, VectorDiagnostics.parseProbe("PROBE_START\nUNKNOWN root", 1, now).state)
        assertEquals(UNKNOWN, VectorDiagnostics.parseProbe("PROBE_START\nUNKNOWN descriptors", 1, now).state)
        assertEquals(UNKNOWN, VectorDiagnostics.parseProbe("PROBE_START\n", 0, now).state)
        assertEquals(dirty, VectorDiagnostics.parseProbe(
            "PROBE_START\nCONTAMINATED $boot 84 42 1 500 latched", 2, now))
        gate.observe(null, VectorInspection(NO_ROOT))
        assertFalse(gate.permitsHostWork(health, now))
    }

    @Test(timeout = 10000) fun readsLargeOutputBeforeWaitingForExit() {
        val (exit, output) = VectorDiagnostics.runShell("/bin/sh",
            "head -c 1048576 /dev/zero", 5)
        assertEquals(0, exit)
        assertEquals(1048576, output.length)
    }

    @Test(timeout = 5000, expected = java.util.concurrent.TimeoutException::class)
    fun shellReaderTimeoutStillApplies() {
        VectorDiagnostics.runShell("/bin/sh", "exec sleep 15", 1)
    }

    @Test fun missingGenerationCannotReuseOldPermitOrForgetBaseline() {
        gate.observe(first)
        assertFalse(gate.onHotReloading(null, health, now, null))
        assertTrue(gate.onHotReloading(first, health, now, null))
        assertFalse(gate.onHotReloading(second, health, now, null))
        assertEquals(RESTARTED, gate.result.state)
    }

    @Test fun hostDeoptimizesOnlyDuringNormalNonRootBoot() {
        var calls = 0
        val api = Proxy.newProxyInstance(
            XposedInterface::class.java.classLoader, arrayOf(XposedInterface::class.java),
        ) { _, method, _ ->
            check(method.name == "deoptimize")
            calls++
            true
        } as XposedInterface
        val runtime = HostRuntime(api, health) { gate.permitsHostWork(health, now) }
        val target = String::class.java.getMethod("length")
        gate.observe(first, VectorInspection(NO_ROOT, server = first, checkedAt = now))
        runtime.deoptimizeIfSafe(target)
        assertEquals(1, calls)
        gate.observe(second, VectorInspection(NO_ROOT, server = second, checkedAt = now))
        runtime.deoptimizeIfSafe(target)
        gate.observe(second, dirty.copy(server = second))
        runtime.deoptimizeIfSafe(target)
        assertEquals(1, calls)
    }

    @Test fun hostRefusesFailedChecksPressureAndEmergencyBeforeRetirement() {
        gate.observe(first, VectorInspection.unknown)
        assertFalse(gate.onHotReloading(first, health, now, null))
        health.observe(RuntimeHealthGuard.Sample(availableKiB = 400_000), now)
        assertTrue(health.pressure)
        assertFalse(health.tripped)
        assertFalse(gate.onHotReloading(first, health, now, verified.encode()))
        health.emergencyStop()
        assertFalse(gate.onHotReloading(first, health, now, verified.encode()))
    }

    @Test fun forceCannotOverrideMissingUnhealthyOrExpiredInspection() {
        for (bad in listOf(dirty, VectorInspection.unknown, verified.copy(state = RESTARTED),
            verified.copy(server = null), verified.copy(daemon = null),
            verified.copy(checkedAt = now + 1))) {
            assertFalse(permitsReload(true, bad, now))
        }
        assertFalse(permitsReload(true, verified, now + 16_000))
        assertFalse(permitsReload(false, verified, now))
        assertTrue(permitsReload(true, verified, now))
    }

    @Test fun parseOnlyCompleteAndConsistentRootRecords() {
        val record = "HEALTHY $boot 84 42 1 500 93 363 65084:1453385:56944 " + "a".repeat(64)
        assertEquals(verified, VectorInspection.fromProbe(record, 0, now))
        assertEquals(dirty, VectorInspection.fromProbe("CONTAMINATED $boot 84 42 1 500 latched", 2, now))
        assertEquals(UNKNOWN, VectorInspection.fromProbe(record, 1, now).state)
        for (bad in listOf("UNKNOWN root", record.dropLast(1), record.replace("363", "-1"),
            record.replace(" 84 ", " 0 "), "$record\n$record")) {
            assertEquals(UNKNOWN, VectorInspection.fromProbe(bad, 0, now).state)
        }
    }
}
