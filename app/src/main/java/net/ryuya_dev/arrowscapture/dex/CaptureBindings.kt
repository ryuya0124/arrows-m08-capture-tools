package net.ryuya_dev.arrowscapture.dex

import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.MethodData

/** 文字列と型、呼び出し先の組み合わせから候補を一意に絞り込む。 */
object CaptureBindings {
    val FRAMEWORK_KEYS = setOf("update", "clear", "mirror", "size", "stop")
    val SYSTEM_UI_KEYS = setOf("start", "region", "audio", "request", "bind", "selected", "options")

    private fun DexKitBridge.uniqueClass(vararg anchors: String) =
        findClass { matcher { usingStrings(*anchors) } }.single()

    private fun MethodData.accepts(vararg names: String) = paramTypeNames == names.toList()

    fun framework(bridge: DexKitBridge): Map<String, String> {
        val recorder = bridge.uniqueClass("ContentRecorder", "Content Recording: display ")
        val methods = recorder.methods.filter { it.isMethod }
        val empty = methods.filter { it.paramCount == 0 && it.returnTypeName == "void" }
        val update =
            empty.single {
                val calls = it.invokes.map { call -> call.name }
                calls.containsAll(
                    listOf("isCurrentlyRecording", "pauseRecording", "startRecordingIfNeeded")
                )
            }
        val clear =
            empty.single {
                "ContentRecorder" in it.usingStrings &&
                    it.usingStrings.any { text -> "Content Recording: display " in text }
            }
        return mapOf(
            "update" to update.descriptor,
            "clear" to clear.descriptor,
            "mirror" to
                methods
                    .single {
                        it.accepts(
                            "android.view.SurfaceControl\$Transaction",
                            "android.graphics.Rect",
                            "android.graphics.Point",
                        )
                    }
                    .descriptor,
            "size" to
                methods
                    .single { it.paramCount == 0 && it.returnTypeName == "android.graphics.Point" }
                    .descriptor,
            "stop" to
                methods
                    .single {
                        it.accepts("int") &&
                            it.invokes.any { call -> call.name == "stopActiveProjection" }
                    }
                    .descriptor,
        )
    }

    fun systemUi(bridge: DexKitBridge): Map<String, String> {
        val recorder = bridge.uniqueClass("Recording Display", "ScreenMediaRecorder")
        val internal = bridge.uniqueClass("audio/mp4a-latm", "ScreenAudioRecorder")
        val dialog =
            bridge.uniqueClass(
                "record_audio_resource",
                "extra_captureTarget",
                "capture_region_result_receiver",
            )
        val request =
            dialog.methods.single {
                it.paramCount == 2 &&
                    it.paramTypeNames.last() == "int" &&
                    it.usingStrings.any { text -> text == "extra_captureTarget" }
            }
        val target = request.paramTypeNames.first()
        return mapOf(
            "start" to
                recorder.methods
                    .single { it.paramCount == 0 && "start recording" in it.usingStrings }
                    .descriptor,
            "region" to recorder.fields.single { it.typeName == target }.descriptor,
            "audio" to
                internal.methods.single { it.isConstructor && it.paramCount == 4 }.descriptor,
            "request" to request.descriptor,
            "bind" to
                dialog.methods
                    .single {
                        it.accepts("android.view.View") &&
                            it.returnTypeName == "void" &&
                            "record_audio_resource" in it.usingStrings
                    }
                    .descriptor,
            "selected" to
                generateSequence(dialog.superClass) { it.superClass }
                    .flatMap { it.methods.asSequence() }
                    .single {
                        it.name == "onItemSelected" &&
                            it.returnTypeName == "void" &&
                            it.accepts("android.widget.AdapterView", "android.view.View", "int", "long")
                    }
                    .descriptor,
            "options" to dialog.fields.single { it.typeName == "android.widget.Spinner" }.descriptor,
        )
    }
}
