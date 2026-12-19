package app.revanced.patches.youtube.noharam

import app.revanced.patcher.extensions.InstructionExtensions.replaceInstruction
import app.revanced.patcher.patch.bytecodePatch
import app.revanced.patches.youtube.utils.compatibility.Constants.COMPATIBLE_PACKAGE
import app.revanced.patches.youtube.utils.extension.sharedExtensionPatch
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

private const val NOHARAM_EXT =
    "Lapp/revanced/extension/youtube/patches/noharam/NoHaramEngine;"

@Suppress("unused")
val noHaramPatch = bytecodePatch(
    name = "NoHaram audio isolation",
    description = "Forces YouTube AudioTrack mute and plays locally isolated audio with Zero-Wait Shorts preloading.",
) {
    compatibleWith(COMPATIBLE_PACKAGE)

    dependsOn(
        sharedExtensionPatch,
        settingsPatch,
        videoIdPatch,
        videoInformationPatch,
    )

    execute {
        hookVideoId("$NOHARAM_EXT->onVideoIdChanged(Ljava/lang/String;)V")
        hookPlayerResponseVideoId("$NOHARAM_EXT->onPlayerResponseVideoId(Ljava/lang/String;Z)V")
        videoTimeHook(NOHARAM_EXT, "onVideoTime")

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
            val hasHit = classDef.methods.any { m ->
                m.implementation?.instructions?.any { ins ->
                    (ins.opcode == Opcode.INVOKE_VIRTUAL || ins.opcode == Opcode.INVOKE_VIRTUAL_RANGE) &&
                        ((ins as? ReferenceInstruction)?.reference as? MethodReference)?.definingClass == "Landroid/media/AudioTrack;"
                } == true
            }
            if (!hasHit) return@forEach

            proxy(classDef).mutableClass.methods.forEach { method ->
                val insns = method.implementation?.instructions ?: return@forEach
                insns.forEachIndexed { idx, ins ->
                    if (ins.opcode != Opcode.INVOKE_VIRTUAL && ins.opcode != Opcode.INVOKE_VIRTUAL_RANGE) return@forEachIndexed
                    val ref = (ins as? ReferenceInstruction)?.reference as? MethodReference ?: return@forEachIndexed
                    if (ref.definingClass != "Landroid/media/AudioTrack;") return@forEachIndexed
                    val sig = "${ref.name}(${ref.parameterTypes.joinToString("")})${ref.returnType}"
                    val hook = targets[sig] ?: return@forEachIndexed

                    if (ins is FiveRegisterInstruction) {
                        val regs = listOf(ins.registerC, ins.registerD, ins.registerE, ins.registerF, ins.registerG)
                            .take(ins.registerCount).joinToString(", ") { "v$it" }
                        method.replaceInstruction(idx, "invoke-static {$regs}, $NOHARAM_EXT->$hook")
                    } else if (ins is RegisterRangeInstruction) {
                        val end = ins.startRegister + ins.registerCount - 1
                        method.replaceInstruction(idx, "invoke-static/range {v${ins.startRegister} .. v$end}, $NOHARAM_EXT->$hook")
                    }
                }
            }
        }
    }
}
