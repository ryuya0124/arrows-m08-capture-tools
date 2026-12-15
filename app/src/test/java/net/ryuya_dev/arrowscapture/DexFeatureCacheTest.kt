package net.ryuya_dev.arrowscapture

import net.ryuya_dev.arrowscapture.dex.DexFeatureCache
import org.junit.Assert.*
import org.junit.Test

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
}
