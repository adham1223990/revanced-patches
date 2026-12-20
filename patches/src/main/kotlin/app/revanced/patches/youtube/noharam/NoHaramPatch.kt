package app.revanced.patches.youtube.noharam

import app.revanced.patcher.extensions.InstructionExtensions.addInstruction
import app.revanced.patcher.extensions.InstructionExtensions.replaceInstruction
import app.revanced.patcher.patch.bytecodePatch
import app.revanced.patcher.patch.resourcePatch
import app.revanced.patches.shared.mainactivity.onStartMethod
import app.revanced.patches.shared.mainactivity.onStopMethod
import app.revanced.patches.youtube.utils.compatibility.Constants.COMPATIBLE_PACKAGE
import app.revanced.patches.youtube.utils.extension.sharedExtensionPatch
import app.revanced.patches.youtube.utils.mainactivity.mainActivityResolvePatch
import app.revanced.patches.youtube.utils.settings.settingsPatch
import app.revanced.patches.youtube.video.information.videoInformationPatch
import app.revanced.patches.youtube.video.information.videoTimeHook
import app.revanced.patches.youtube.video.videoid.hookPlayerResponseVideoId
import app.revanced.patches.youtube.video.videoid.hookVideoId
import app.revanced.patches.youtube.video.videoid.videoIdPatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import org.w3c.dom.Element
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val NOHARAM_EXT = "Lapp/revanced/extension/youtube/patches/noharam/NoHaramEngine;"
private const val BG_SERVICE_NAME = "app.revanced.extension.youtube.patches.noharam.NoHaramBackgroundService"

private val noHaramResourcePatch = resourcePatch(
    description = "Bundles ONNX Runtime arm64-v8a libraries, AI vocal model, and background service manifest entries."
) {
    execute {
        val cl = object {}.javaClass.classLoader
        val arm64Dir = get("lib/arm64-v8a")
        if (arm64Dir.exists()) {
            listOf("libonnxruntime.so", "libonnxruntime4j_jni.so").forEach { so ->
                cl.getResourceAsStream("youtube/noharam/jniLibs/arm64-v8a/$so")?.use {
                    Files.copy(it, arm64Dir.resolve(so).toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
        val assetsDir = get("assets").apply { if (!exists()) mkdirs() }
        listOf("noharam_fe.onnx", "noharam_vocals.onnx", "noharam_model_config.txt").forEach { asset ->
            cl.getResourceAsStream("youtube/noharam/assets/$asset")?.use {
                Files.copy(it, assetsDir.resolve(asset).toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
        document("AndroidManifest.xml").use { doc ->
            val manifestEl = doc.getElementsByTagName("manifest").item(0) as Element
            val appEl = doc.getElementsByTagName("application").item(0) as Element
            val existingPerms = mutableSetOf<String>()
            val permNodes = doc.getElementsByTagName("uses-permission")
            for (i in 0 until permNodes.length) (permNodes.item(i) as? Element)?.getAttribute("android:name")?.let { existingPerms.add(it) }
            listOf("android.permission.FOREGROUND_SERVICE", "android.permission.FOREGROUND_SERVICE_DATA_SYNC").forEach { p ->
                if (!existingPerms.contains(p)) manifestEl.insertBefore(doc.createElement("uses-permission").apply { setAttribute("android:name", p) }, appEl)
            }
            var hasSvc = false
            val svcNodes = doc.getElementsByTagName("service")
            for (i in 0 until svcNodes.length) if ((svcNodes.item(i) as? Element)?.getAttribute("android:name") == BG_SERVICE_NAME) hasSvc = true
            if (!hasSvc) appEl.appendChild(doc.createElement("service").apply {
                setAttribute("android:name", BG_SERVICE_NAME)
                setAttribute("android:exported", "false")
                setAttribute("android:foregroundServiceType", "dataSync")
            })
        }
    }
}

@Suppress("unused")
val noHaramPatch = bytecodePatch(
    name = "NoHaram audio isolation",
    description = "Real ONNX AI vocal isolation, original-track protection, background pre-isolation, and onboarding.",
) {
    compatibleWith(COMPATIBLE_PACKAGE)
    dependsOn(sharedExtensionPatch, settingsPatch, mainActivityResolvePatch, videoIdPatch, videoInformationPatch, noHaramResourcePatch)
    execute {
        hookVideoId("$NOHARAM_EXT->onVideoIdChanged(Ljava/lang/String;)V")
        hookPlayerResponseVideoId("$NOHARAM_EXT->onPlayerResponseVideoId(Ljava/lang/String;Z)V")
        videoTimeHook(NOHARAM_EXT, "onVideoTime")
        onStartMethod.addInstruction(0, "invoke-static/range {p0 .. p0}, $NOHARAM_EXT->onMainActivityStart(Landroid/app/Activity;)V")
        onStopMethod.addInstruction(0, "invoke-static/range {p0 .. p0}, $NOHARAM_EXT->onMainActivityStop(Landroid/app/Activity;)V")
        val targets = mapOf(
            "play()V" to "hookPlay(Landroid/media/AudioTrack;)V",
            "pause()V" to "hookPause(Landroid/media/AudioTrack;)V",
            "stop()V" to "hookStop(Landroid/media/AudioTrack;)V",
            "release()V" to "hookRelease(Landroid/media/AudioTrack;)V",
            "setVolume(F)I" to "hookSetVolume(Landroid/media/AudioTrack;F)I",
            "setStereoVolume(FF)I" to "hookSetStereoVolume(Landroid/media/AudioTrack;FF)I",
        )
        classes.forEach { classDef ->
            if (classDef.type.startsWith("Lapp/revanced/extension/")) return@forEach
            val hasHit = classDef.methods.any { m -> m.implementation?.instructions?.any { ins ->
                (ins.opcode == Opcode.INVOKE_VIRTUAL || ins.opcode == Opcode.INVOKE_VIRTUAL_RANGE) &&
                    ((ins as? ReferenceInstruction)?.reference as? MethodReference)?.definingClass == "Landroid/media/AudioTrack;"
            } == true }
            if (!hasHit) return@forEach
            proxy(classDef).mutableClass.methods.forEach { method ->
                val insns = method.implementation?.instructions ?: return@forEach
                insns.forEachIndexed { idx, ins ->
                    if (ins.opcode != Opcode.INVOKE_VIRTUAL && ins.opcode != Opcode.INVOKE_VIRTUAL_RANGE) return@forEachIndexed
                    val ref = (ins as? ReferenceInstruction)?.reference as? MethodReference ?: return@forEachIndexed
                    if (ref.definingClass != "Landroid/media/AudioTrack;") return@forEachIndexed
                    val hook = targets["${ref.name}(${ref.parameterTypes.joinToString("")})${ref.returnType}"] ?: return@forEachIndexed
                    if (ins is FiveRegisterInstruction) {
                        val regs = listOf(ins.registerC, ins.registerD, ins.registerE, ins.registerF, ins.registerG).take(ins.registerCount).joinToString(", ") { "v$it" }
                        method.replaceInstruction(idx, "invoke-static {$regs}, $NOHARAM_EXT->$hook")
                    } else if (ins is RegisterRangeInstruction) {
                        method.replaceInstruction(idx, "invoke-static/range {v${ins.startRegister} .. v${ins.startRegister + ins.registerCount - 1}}, $NOHARAM_EXT->$hook")
                    }
                }
            }
        }
    }
}
