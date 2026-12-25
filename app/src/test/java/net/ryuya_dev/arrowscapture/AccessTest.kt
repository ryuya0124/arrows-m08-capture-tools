package net.ryuya_dev.arrowscapture

import net.ryuya_dev.arrowscapture.hook.Access
import net.ryuya_dev.arrowscapture.hook.call
import net.ryuya_dev.arrowscapture.hook.read
import net.ryuya_dev.arrowscapture.hook.replaceOptionalCollection
import net.ryuya_dev.arrowscapture.hook.optional
import net.ryuya_dev.arrowscapture.hook.cachedFieldCount
import net.ryuya_dev.arrowscapture.hook.clearAccessCaches
import org.junit.Assert.*
import org.junit.Test

class AccessTest {
    private class Recorder private constructor(
        val first: Int,
        val second: Int,
        val third: Int,
        val fourth: Int,
    )

    private open class Base {
        private fun selected(value: Int) = value + 1
    }

    private open class Middle : Base()

    private class Child : Middle() {
        val mirrors = arrayListOf("previous")
        var mutableMirrors: ArrayList<String>? = null
        val extra = linkedSetOf("old")
        val other = "text"
    }

    @Test
    fun reflectionSearchesAllParents() {
        val access = Access(javaClass.classLoader!!, emptyMap())
        val method = access.method("selected", Child::class.java, "selected", Integer.TYPE)
        assertEquals(2, method.invoke(Child(), 1))
        assertEquals(3, Child().call("selected", 2))
    }

    @Test
    fun reflectionCanInvokeANonPublicConstructor() {
        val access = Access(javaClass.classLoader!!, emptyMap())
        val constructor = access.constructor("audio", Recorder::class.java.name)
        val recorder = constructor.newInstance(1, 2, 3, 4) as Recorder
        assertEquals(4, recorder.fourth)
    }

    @Test
    fun missingMembersIncludeClassAndMemberNames() {
        val child = Child()
        val field = assertThrows(NoSuchFieldException::class.java) { child.read("missingField") }
        val method = assertThrows(NoSuchMethodException::class.java) { child.call("missingMethod") }
        assertTrue(field.message!!.contains("${child.javaClass.name}.missingField"))
        assertTrue(method.message!!.contains("${child.javaClass.name}.missingMethod"))
    }

    @Test
    fun optionalMirrorsSupportMissingAndVaryingFieldTypes() {
        val child = Child()
        for (field in listOf("missing", "mirrors", "mutableMirrors", "extra", "other")) {
            child.replaceOptionalCollection(field, "next")
        }
        assertEquals(listOf("next"), child.mirrors)
        assertEquals(listOf("next"), child.mutableMirrors)
        assertEquals(setOf("next"), child.extra)
        assertEquals("text", child.other)
    }

    @Test
    fun optionalMissesAreCachedBoundedAndCleared() {
        clearAccessCaches()
        val child = Child()
        repeat(3) { assertNull(child.optional("missing")) }
        assertEquals(1, cachedFieldCount())
        assertThrows(NoSuchFieldException::class.java) { child.read("missing") }
        repeat(600) { assertNull(child.optional("missing$it")) }
        assertTrue(cachedFieldCount() in 1..256)
        clearAccessCaches()
        assertEquals(0, cachedFieldCount())
    }

    private class Overloads {
        private fun value() = 1
        private fun value(flag: Boolean) = if (flag) 2 else 3
        private fun value(number: Int) = number + 4
    }

    @Test
    fun hotPathCachesAreSeparatedBySignature() {
        val owner = Overloads()
        repeat(10) {
            assertEquals(1, owner.call("value"))
            assertEquals(2, owner.call("value", true))
            assertEquals(3, owner.call("value", false))
            assertEquals(11, owner.call("value", 7))
        }
    }
}
