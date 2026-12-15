package net.ryuya_dev.arrowscapture.hook

import android.app.Application
import android.content.Context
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
private val fields = ConcurrentHashMap<Pair<Class<*>, String>, Any>()
private val methods = ConcurrentHashMap<Pair<Class<*>, String>, Method>()

private fun Class<*>.findMethod(name: String, vararg types: Class<*>): Method {
    for (owner in generateSequence<Class<*>>(this) { it.superclass }) {
        try {
            return owner.getDeclaredMethod(name, *types)
        } catch (_: NoSuchMethodException) {
            // 親クラスの宣言も調べる。
        }
    }
    throw NoSuchMethodException("${this.name}.$name${types.contentToString()}")
}

internal fun clearAccessCaches() {
    fields.clear()
    methods.clear()
}

internal fun cachedFieldCount() = fields.size

private fun Any.memberOrNull(name: String): Field? {
    val key = javaClass to name
    fields[key]?.let { return it as? Field }
    if (fields.size >= CACHE_LIMIT) fields.clear()
    return fields.computeIfAbsent(key) {
        for (owner in generateSequence<Class<*>>(javaClass) { it.superclass }) {
            try {
                return@computeIfAbsent owner.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                // 親クラスの宣言も調べる。
            }
        }
        MissingField
    } as? Field
}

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

/** ここで使う非公開メソッドの引数は、引数なし、整数、真偽値のいずれか。 */
fun Any.call(name: String, vararg args: Any): Any? {
    val types =
        args
            .map {
                when (it) {
                    is Int -> Integer.TYPE
                    is Boolean -> java.lang.Boolean.TYPE
                    else -> error("未対応の引数です")
                }
            }
            .toTypedArray()
    if (methods.size >= CACHE_LIMIT) methods.clear()
    val method =
        methods.computeIfAbsent(javaClass to (name + types.contentToString())) {
            javaClass.findMethod(name, *types).apply { isAccessible = true }
        }
    return method.invoke(this, *args)
}

fun currentContext(): Context? {
    val thread = Class.forName("android.app.ActivityThread")
    return thread.getDeclaredMethod("currentApplication").invoke(null) as? Application
        ?: thread.getDeclaredMethod("currentActivityThread").invoke(null)?.call("getSystemContext")
            as? Context
}
