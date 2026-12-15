package net.ryuya_dev.arrowscapture.hook

import android.app.Application
import android.content.Context
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import org.luckypray.dexkit.wrap.DexField
import org.luckypray.dexkit.wrap.DexMethod

/** 解決済みの型情報を優先し、解析できない環境では既知のシグネチャに限定する。 */
class Access(val loader: ClassLoader, private val bindings: Map<String, String>) {
    fun type(name: String): Class<*> = Class.forName(name, false, loader)

    fun method(key: String, owner: Class<*>, name: String, vararg types: Class<*>): Method =
        (bindings[key]?.let { DexMethod(it).getMethodInstance(loader) }
                ?: owner.getDeclaredMethod(name, *types))
            .apply { isAccessible = true }

    fun owner(key: String, fallback: String) =
        type(bindings[key]?.let { DexMethod(it).className } ?: fallback)

    fun constructor(key: String, fallback: String) =
        bindings[key]?.let { DexMethod(it).getConstructorInstance(loader) }
            ?: type(fallback).declaredConstructors.single { it.parameterCount == 4 }

    fun field(key: String, owner: Class<*>, name: String): Field =
        (bindings[key]?.let { DexField(it).getFieldInstance(loader) }
                ?: owner.getDeclaredField(name))
            .apply { isAccessible = true }
}

private val fields = ConcurrentHashMap<Pair<Class<*>, String>, Field>()
private val methods = ConcurrentHashMap<Pair<Class<*>, String>, Method>()

private fun Any.member(name: String): Field =
    fields.computeIfAbsent(javaClass to name) {
        generateSequence<Class<*>>(javaClass) { it.superclass }
            .firstNotNullOf { type -> runCatching { type.getDeclaredField(name) }.getOrNull() }
            .apply { isAccessible = true }
    }

fun Any.read(name: String): Any? = member(name).get(this)

fun Any.required(name: String) = checkNotNull(read(name)) { "フィールドが空です: $name" }

fun Any.write(name: String, value: Any) = member(name).set(this, value)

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
    val method =
        methods.computeIfAbsent(javaClass to (name + types.contentToString())) {
            generateSequence<Class<*>>(javaClass) { it.superclass }
                .firstNotNullOf { type ->
                    runCatching { type.getDeclaredMethod(name, *types) }.getOrNull()
                }
                .apply { isAccessible = true }
        }
    return method.invoke(this, *args)
}

fun currentContext(): Context? {
    val thread = Class.forName("android.app.ActivityThread")
    return thread.getDeclaredMethod("currentApplication").invoke(null) as? Application
        ?: thread.getDeclaredMethod("currentActivityThread").invoke(null)?.call("getSystemContext")
            as? Context
}
