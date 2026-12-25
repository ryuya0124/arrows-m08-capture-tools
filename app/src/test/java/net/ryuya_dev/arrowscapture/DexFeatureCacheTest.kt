package net.ryuya_dev.arrowscapture

import net.ryuya_dev.arrowscapture.dex.DexFeatureCache
import org.junit.Assert.*
import net.ryuya_dev.arrowscapture.dex.FeatureResults
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DexFeatureCacheTest {
    private val framework = listOf("update", "clear", "mirror", "size", "stop")
    private val systemUi = listOf("start", "region", "audio", "request", "bind", "selected", "options")

    @Test
    fun everyHostRequiresItsOwnCompleteDescriptors() {
        for ((system, keys) in listOf(true to framework, false to systemUi)) {
            val bindings = keys.associateWith { "descriptor" }
            assertTrue(DexFeatureCache.validBindings(system, bindings))
            assertFalse(DexFeatureCache.validBindings(!system, bindings))
            for (key in keys) {
                assertFalse(DexFeatureCache.validBindings(system, bindings - key))
                assertFalse(DexFeatureCache.validBindings(system, bindings + (key to "")))
                assertFalse(DexFeatureCache.validBindings(system, bindings + (key to " ")))
            }
        }
    }

    @get:Rule val folder = TemporaryFolder()

    @Test
    fun rejectionSurvivesRestartAndRetriesWithBackoffUntilSuccess() {
        val file = folder.root.resolve("cache")
        var now = 123L
        fun cache(key: String = "rom") = FeatureResults(file, key) { now }
        assertNull(cache().read(true))
        cache().reject()
        assertEquals(emptyMap<String, String>(), cache().read(true))
        assertNull(cache("updated").read(true))
        now += 1_800_000
        assertNull(cache().read(true))
        cache().reject()
        now += 1_800_000
        assertEquals(emptyMap<String, String>(), cache().read(true))
        now += 1_800_000
        assertNull(cache().read(true))
        val result = framework.associateWith { "found" }
        cache().installCandidate(result, cached = false) { Unit }
        assertEquals(result, cache().read(true))
        assertNull(cache().read(false))
        cache().reject()
        now += 1_800_000
        assertNull(cache().read(true))
    }

    @Test
    fun resolvedDescriptorsDoNotClearFailureCountBeforeSuccessfulActivation() {
        var now = 100L
        val file = folder.root.resolve("systemui")
        val bindings = systemUi.associateWith { "descriptor" }
        fun cache() = FeatureResults(file, "rom") { now }
        for (stage in listOf("登録", "有効化")) {
            assertNull(cache().read(false))
            assertThrows(IllegalStateException::class.java) {
                cache().installCandidate(bindings, cached = false) {
                    assertNull(cache().read(false))
                    error("$stage に失敗")
                }
            }
            cache().installCandidate(emptyMap(), cached = false) { Unit }
            now += 1_800_000L
        }
        assertEquals(emptyMap<String, String>(), cache().read(false))
        now += 1_800_000L
        assertNull(cache().read(false))
        cache().installCandidate(bindings, cached = false) { assertNull(cache().read(false)) }
        assertEquals(bindings, cache().read(false))
        assertThrows(IllegalStateException::class.java) {
            cache().installCandidate(bindings, cached = true) { error("旧記述子の登録失敗") }
        }
        now += 1_800_000L
        assertNull(cache().read(false))
    }
}
