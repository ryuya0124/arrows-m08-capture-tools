package net.ryuya_dev.arrowscapture.hook

import android.app.Application
import android.content.Context
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import org.luckypray.dexkit.wrap.DexField
import org.luckypray.dexkit.wrap.DexMethod

/** 解決済みの型情報を優先し、解析できない環境では既知のシグネチャに限定する。 */
class Access(val loader: ClassLoader, private val bindings: Map<String, String>) {
    fun type(name: String): Class<*> = Class.forName(name, false, loader)

    fun method(key: String, owner: Class<*>, name: String, vararg types: Class<*>): Method =
        (bindings[key]?.let { DexMethod(it).getMethodInstance(loader) }
                ?: owner.findMethod(name, *types))
            .apply { isAccessible = true }

    fun owner(key: String, fallback: String) =
        type(bindings[key]?.let { DexMethod(it).className } ?: fallback)

    fun constructor(key: String, fallback: String) =
        (bindings[key]?.let { DexMethod(it).getConstructorInstance(loader) }
                ?: type(fallback).declaredConstructors.single { it.parameterCount == 4 })
            .apply { isAccessible = true }

    fun field(key: String, owner: Class<*>, name: String): Field =
        (bindings[key]?.let { DexField(it).getFieldInstance(loader) }
                ?: owner.getDeclaredField(name))
            .apply { isAccessible = true }
}

private const val CACHE_LIMIT = 256
private object MissingField
private class Members {
    val fields = ConcurrentHashMap<String, Any>()
    val noArgs = ConcurrentHashMap<String, MethodHandle>()
    val booleans = ConcurrentHashMap<String, MethodHandle>()
    val integers = ConcurrentHashMap<String, MethodHandle>()
}

private val members = ConcurrentHashMap<Class<*>, Members>()

private fun Class<*>.members(): Members {
    members[this]?.let { return it }
    if (members.size >= CACHE_LIMIT) members.clear()
    val created = Members()
    return members.putIfAbsent(this, created) ?: created
}

internal fun Class<*>.methodOrNull(name: String, vararg types: Class<*>): Method? {
    var owner: Class<*>? = this
    while (owner != null) {
        try {
            return owner.getDeclaredMethod(name, *types).apply { isAccessible = true }
        } catch (_: NoSuchMethodException) {
            owner = owner.superclass
        }
    }
    return null
}

private fun Class<*>.findMethod(name: String, vararg types: Class<*>): Method =
    methodOrNull(name, *types) ?: throw NoSuchMethodException("${this.name}.$name")

internal fun clearAccessCaches() = members.clear()

internal fun cachedFieldCount() = members.values.sumOf { it.fields.size }

internal fun Class<*>.fieldOrNull(name: String): Field? {
    val fields = members().fields
    fields[name]?.let { return it as? Field }
    if (fields.size >= CACHE_LIMIT) fields.clear()
    var owner: Class<*>? = this
    while (owner != null) {
        try {
            val field = owner.getDeclaredField(name).apply { isAccessible = true }
            fields[name] = field
            return field
        } catch (_: NoSuchFieldException) {
            owner = owner.superclass
        }
    }
    fields[name] = MissingField
    return null
}

private fun Any.memberOrNull(name: String) = javaClass.fieldOrNull(name)

private fun Any.member(name: String) =
    memberOrNull(name) ?: throw NoSuchFieldException("${javaClass.name}.$name")

internal fun Any.optional(name: String): Any? = memberOrNull(name)?.get(this)

fun Any.read(name: String): Any? = member(name).get(this)

fun Any.required(name: String) = checkNotNull(read(name)) { "フィールドが空です: $name" }

fun Any.write(name: String, value: Any) = member(name).set(this, value)

/** 機種によって存在しないミラー一覧は、更新できる型の場合だけ置き換える。 */
internal fun Any.replaceOptionalCollection(name: String, element: Any) {
    runCatching {
        val field = memberOrNull(name) ?: return
        if (!Collection::class.java.isAssignableFrom(field.type)) return
        val replacement = arrayListOf(element)
        if (!Modifier.isFinal(field.modifiers) && field.type.isInstance(replacement)) {
            field.set(this, replacement)
        } else {
            @Suppress("UNCHECKED_CAST")
            val current = field.get(this) as? MutableCollection<Any> ?: return
            current.clear()
            current.add(element)
        }
    }
}

/** 型別に解決し、キャッシュ命中時にはキーや反射用の引数配列を作らない。 */
private fun Class<*>.resolve(
    cache: ConcurrentHashMap<String, MethodHandle>, name: String, argument: Class<*>? = null,
): MethodHandle {
    val method = if (argument == null) findMethod(name) else findMethod(name, argument)
    val handle = MethodHandles.lookup().unreflect(method)
    if (cache.size >= CACHE_LIMIT) cache.clear()
    return cache.putIfAbsent(name, handle) ?: handle
}

fun Any.call(name: String): Any? {
    val cache = javaClass.members().noArgs
    val handle = cache[name] ?: javaClass.resolve(cache, name)
    return handle.invoke(this)
}

fun Any.call(name: String, value: Boolean): Any? {
    val cache = javaClass.members().booleans
    val handle = cache[name] ?: javaClass.resolve(cache, name, java.lang.Boolean.TYPE)
    return handle.invoke(this, value)
}

fun Any.call(name: String, value: Int): Any? {
    val cache = javaClass.members().integers
    val handle = cache[name] ?: javaClass.resolve(cache, name, Integer.TYPE)
    return handle.invoke(this, value)
}

fun currentContext(): Context? {
    val thread = Class.forName("android.app.ActivityThread")
    return thread.getDeclaredMethod("currentApplication").invoke(null) as? Application
        ?: thread.getDeclaredMethod("currentActivityThread").invoke(null)?.call("getSystemContext")
            as? Context
}
