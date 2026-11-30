package io.github.bakwudo.uyu.patches.twitch.appearance

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import io.github.bakwudo.uyu.patches.twitch.shared.Constants.COMPATIBILITY_TWITCH
import io.github.bakwudo.uyu.patches.twitch.shared.EXTENSION_PACKAGE
import io.github.bakwudo.uyu.patches.twitch.shared.sharedExtensionPatch
import io.github.bakwudo.uyu.patches.util.addInstructionsAtControlFlowLabel
import org.w3c.dom.Element

private const val OPTIONS_SUPPORT = "$EXTENSION_PACKAGE/appearance/PlayerOptionsMenuSupport;"
private const val BG_AUDIO_PLAYER = "$EXTENSION_PACKAGE/player/BackgroundAudioPlayer;"
private const val BG_AUDIO_SERVICE_CLASS = "app.morphe.extension.player.BackgroundAudioService"

private val backgroundAudioManifestPatch = resourcePatch {
    execute {
        document("AndroidManifest.xml").use { manifest ->
            val root = manifest.documentElement ?: return@use

            fun ensurePermission(permName: String) {
                val existing = root.getElementsByTagName("uses-permission")
                for (i in 0 until existing.length) {
                    val el = existing.item(i) as? Element ?: continue
                    if (el.getAttribute("android:name") == permName) return
                }
                val perm = manifest.createElement("uses-permission")
                perm.setAttribute("android:name", permName)
                val appNode = root.getElementsByTagName("application").item(0)
                if (appNode != null) {
                    root.insertBefore(perm, appNode)
                } else {
                    root.appendChild(perm)
                }
            }

            ensurePermission("android.permission.FOREGROUND_SERVICE")
            ensurePermission("android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK")

            val appEl = root.getElementsByTagName("application").item(0) as? Element ?: return@use
            val services = appEl.getElementsByTagName("service")
            var alreadyDeclared = false
            for (i in 0 until services.length) {
                val el = services.item(i) as? Element ?: continue
                if (el.getAttribute("android:name") == BG_AUDIO_SERVICE_CLASS) {
                    alreadyDeclared = true
                    break
                }
            }
            if (!alreadyDeclared) {
                val serviceEl = manifest.createElement("service")
                serviceEl.setAttribute("android:name", BG_AUDIO_SERVICE_CLASS)
                serviceEl.setAttribute("android:exported", "false")
                serviceEl.setAttribute("android:foregroundServiceType", "mediaPlayback")
                appEl.appendChild(serviceEl)
            }
        }
    }
}

/**
 * 1. Registers all direct {@code android.app.Dialog} subclasses (including Material BottomSheetDialog
 *    and Jetpack Compose ModalBottomSheet DialogWrapper / ComponentDialog) so Kizu can reliably
 *    inject "チャット設定" and "弾幕の設定" into Twitch's player gear options sheet on Android 17.
 * 2. Intercepts {@code Activity.enterPictureInPictureMode} and {@code setPictureInPictureParams}
 *    so leaving the app during Audio-Only background playback never shrinks Twitch into PiP.
 */
internal val playerMenuAndAudioPatch = bytecodePatch {
    compatibleWith(COMPATIBILITY_TWITCH)
    dependsOn(sharedExtensionPatch, backgroundAudioManifestPatch)

    execute {
        hookDirectDialogSubclasses()
        hookComposePlayerSettingsControls()
        hookPictureInPictureCalls()
    }
}

private fun BytecodePatchContext.hookComposePlayerSettingsControls() {
    val targets = mutableListOf<Pair<String, String>>()
    classDefForEach { classDef ->
        if (classDef.type.startsWith("Lapp/morphe/extension/") ||
            classDef.type.startsWith("Lio/github/bakwudo/uyu/extension/")
        ) {
            return@classDefForEach
        }
        classDef.methods.forEach { method ->
            val impl = method.implementation ?: return@forEach
            val hasSettingStr = impl.instructions.any { insn ->
                val str = ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string
                str == "player_settings_button"
            }
            if (hasSettingStr) {
                val sig = "${method.name}(${method.parameterTypes.joinToString("")})${method.returnType}"
                targets += classDef.type to sig
            }
        }
    }

    targets.distinct().forEach { (classType, sig) ->
        val mutableClass = mutableClassDefBy(classType)
        val method = mutableClass.methods.singleOrNull {
            "${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" == sig
        } ?: return@forEach
        method.addInstruction(
            0,
            "invoke-static {}, $OPTIONS_SUPPORT->onComposeControlsEvent()V",
        )
    }
}

private fun BytecodePatchContext.hookDirectDialogSubclasses() {
    val dialogBaseTypes = mutableSetOf<String>()
    classDefForEach { classDef ->
        if ((classDef.superclass == "Landroid/app/Dialog;" || classDef.superclass == "Landroid/app/AlertDialog;") &&
            !classDef.type.startsWith("Lapp/morphe/extension/") &&
            !classDef.type.startsWith("Lio/github/bakwudo/uyu/extension/")
        ) {
            dialogBaseTypes += classDef.type
        }
    }

    dialogBaseTypes.forEach { dialogType ->
        val mutableClass = mutableClassDefBy(dialogType)
        mutableClass.methods.filter {
            it.name == "<init>" && !AccessFlags.STATIC.isSet(it.accessFlags) && it.implementation != null
        }.forEach { ctor ->
            val returns = ctor.instructions.indices.filter { ctor.instructions[it].opcode == Opcode.RETURN_VOID }
            returns.asReversed().forEach { idx ->
                ctor.addInstructionsAtControlFlowLabel(
                    idx,
                    "invoke-static/range { p0 .. p0 }, $OPTIONS_SUPPORT->onDialogCreated(Landroid/app/Dialog;)V",
                )
            }
        }
    }
}

private fun BytecodePatchContext.hookPictureInPictureCalls() {
    val activityCache = HashMap<String, Boolean>()
    fun isActivityType(type: String): Boolean {
        activityCache[type]?.let { return it }
        var cur: String? = type
        var depth = 0
        var result = false
        while (cur != null && depth < 16) {
            if (cur == "Landroid/app/Activity;" || cur == "Landroidx/activity/ComponentActivity;" ||
                cur == "Landroidx/fragment/app/FragmentActivity;" || cur == "Landroidx/appcompat/app/AppCompatActivity;"
            ) {
                result = true
                break
            }
            if (cur == "Ljava/lang/Object;") break
            val def = classDefByOrNull(cur) ?: break
            cur = def.superclass
            depth++
        }
        activityCache[type] = result
        return result
    }

    data class PipCallSite(val classType: String, val methodName: String, val paramSig: String, val returnType: String)

    val matchedMethods = linkedSetOf<PipCallSite>()
    classDefForEach { classDef ->
        if (classDef.type.startsWith("Lapp/morphe/extension/") ||
            classDef.type.startsWith("Lio/github/bakwudo/uyu/extension/")
        ) {
            return@classDefForEach
        }
        classDef.methods.forEach { method ->
            val impl = method.implementation ?: return@forEach
            val hasPip = impl.instructions.any { insn ->
                if (insn.opcode != Opcode.INVOKE_VIRTUAL && insn.opcode != Opcode.INVOKE_VIRTUAL_RANGE) return@any false
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@any false
                isPipTarget(ref, ::isActivityType)
            }
            if (hasPip) {
                matchedMethods += PipCallSite(
                    classDef.type,
                    method.name,
                    method.parameterTypes.joinToString(""),
                    method.returnType,
                )
            }
        }
    }

    matchedMethods.forEach { site ->
        val mutableClass = mutableClassDefBy(site.classType)
        val method = mutableClass.methods.singleOrNull {
            it.name == site.methodName &&
                it.parameterTypes.joinToString("") == site.paramSig &&
                it.returnType == site.returnType
        } ?: return@forEach

        val indices = method.instructions.indices.filter { idx ->
            val insn = method.instructions[idx]
            if (insn.opcode != Opcode.INVOKE_VIRTUAL && insn.opcode != Opcode.INVOKE_VIRTUAL_RANGE) return@filter false
            val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@filter false
            isPipTarget(ref, ::isActivityType)
        }

        indices.asReversed().forEach { idx ->
            val insn = method.instructions[idx]
            val ref = (insn as ReferenceInstruction).reference as MethodReference
            val target = when {
                ref.name == "enterPictureInPictureMode" && ref.parameterTypes.size == 1 ->
                    "$BG_AUDIO_PLAYER->enterPictureInPictureMode(Landroid/app/Activity;Landroid/app/PictureInPictureParams;)Z"
                ref.name == "enterPictureInPictureMode" && ref.parameterTypes.isEmpty() ->
                    "$BG_AUDIO_PLAYER->enterPictureInPictureMode(Landroid/app/Activity;)V"
                else ->
                    "$BG_AUDIO_PLAYER->setPictureInPictureParams(Landroid/app/Activity;Landroid/app/PictureInPictureParams;)V"
            }

            when (insn) {
                is FiveRegisterInstruction -> {
                    val regs = when (insn.registerCount) {
                        1 -> "v${insn.registerC}"
                        2 -> "v${insn.registerC}, v${insn.registerD}"
                        else -> return@forEach
                    }
                    method.replaceInstruction(idx, "invoke-static { $regs }, $target")
                }
                is RegisterRangeInstruction -> {
                    val start = insn.startRegister
                    val end = start + insn.registerCount - 1
                    method.replaceInstruction(idx, "invoke-static/range { v$start .. v$end }, $target")
                }
            }
        }
    }
}

private fun isPipTarget(ref: MethodReference, isActivityType: (String) -> Boolean): Boolean {
    if (!isActivityType(ref.definingClass)) return false
    val params = ref.parameterTypes.map { it.toString() }
    return (ref.name == "enterPictureInPictureMode" &&
        ((params == listOf("Landroid/app/PictureInPictureParams;") && ref.returnType == "Z") ||
            (params.isEmpty() && ref.returnType == "V"))) ||
        (ref.name == "setPictureInPictureParams" &&
            params == listOf("Landroid/app/PictureInPictureParams;") &&
            ref.returnType == "V")
}
