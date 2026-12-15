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
        cache().save(result)
        assertEquals(result, cache().read(true))
        assertNull(cache().read(false))
        cache().reject()
        now += 1_800_000
        assertNull(cache().read(true))
    }
}
