package io.github.bakwudo.uyu.patches.twitch.appearance

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import io.github.bakwudo.uyu.patches.twitch.shared.Constants.COMPATIBILITY_TWITCH
import io.github.bakwudo.uyu.patches.twitch.shared.EXTENSION_PACKAGE
import io.github.bakwudo.uyu.patches.twitch.shared.sharedExtensionPatch
import io.github.bakwudo.uyu.patches.util.addInstructionsAtControlFlowLabel
import io.github.bakwudo.uyu.patches.util.thisRegister
import org.w3c.dom.Element

private const val OPTIONS_SUPPORT = "$EXTENSION_PACKAGE/appearance/PlayerOptionsMenuSupport;"
private const val BG_AUDIO_PLAYER = "$EXTENSION_PACKAGE/player/BackgroundAudioPlayer;"
private const val NATIVE_AUDIO_CTRL = "$EXTENSION_PACKAGE/player/NativeAudioModeController;"
private const val PIP_CONTROLS_BRIDGE = "$EXTENSION_PACKAGE/player/PipControlsBridge;"
private const val NET_QUALITY_MGR = "$EXTENSION_PACKAGE/player/NetworkQualityManager;"
private const val BLOCK_ADS_PATCH = "$EXTENSION_PACKAGE/ads/BlockAdsPatch;"
private const val BG_AUDIO_SERVICE_CLASS = "app.morphe.extension.player.BackgroundAudioService"

// Verified Twitch Android 31.3.1 (3103016) base.apk resource ID for @string/options_title.
private const val RES_STRING_OPTIONS_TITLE = 0x7f150f9aL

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
 * 1. Injects "チャット設定" and "弾幕の設定" into BOTH verified Twitch 31.3.1 player options menus:
 *    - Classic Theatre XML StreamSettingsViewDelegate (`Lgt10;` attached in `Las10;->v2`),
 *      inserting into `options_scrollview.getChildAt(0)` without touching `@id/quality_options`.
 *    - Vertical / Skyline Theatre Compose Options ModalBottomSheet (`Lpp60;->j`, with dismiss
 *      callbacks captured from `Lep70;->invoke` and `Lrnn;->invoke`), rendering native Twitch
 *      Compose section header (`Lv3k;->c`) and ActionSheet rows (`Ls4k;->b`).
 * 2. Intercepts `Activity.enterPictureInPictureMode` and `setPictureInPictureParams`
 *    so leaving the app during Audio-Only background playback never shrinks Twitch into PiP.
 */
internal val playerMenuAndAudioPatch = bytecodePatch {
    compatibleWith(COMPATIBILITY_TWITCH)
    dependsOn(sharedExtensionPatch, backgroundAudioManifestPatch)

    execute {
        hookClassicStreamSettingsAttach()
        hookComposeStreamSettingsSheet()
        hookSkaNativePlayerLifecycle()
        hookLmq70AutoQualityInterception()
        hookRnPlayerAutoQuality()
        hookTwitchQualityLabelSync()
        hookManualQualitySelection()
        hookNativeAudioFocusAndPortalPlayers()
        hookNativeAudioModeControllers()
        hookTheatrePipController()
        hookPipRemoteActions()
        hookPictureInPictureCalls()
    }
}

/**
 * Event-driven Twitch 31.3.1 native IVS wrapper (`Lska;`) & `Player.Listener`
 * (`Ltv/twitch/android/shared/player/core/a;`) hooks for instant auto-quality and deterministic
 * Audio-Only / PiP / playable metadata synchronization.
 */
private fun BytecodePatchContext.hookSkaNativePlayerLifecycle() {
    val skaClass = mutableClassDefBy("Lska;")

    // 1. Lska;->c0(Lvgs;Lsvt;)V (regs=10, ins=3, outs=3 -> v0 free at entry, p0=v7, p2=v9)
    skaClass.methods.singleOrNull {
        it.name == "c0" &&
            it.parameterTypes.size == 2 &&
            it.parameterTypes[0].toString() == "Lvgs;" &&
            it.parameterTypes[1].toString() == "Lsvt;" &&
            it.returnType == "V"
    }?.addInstructions(
        0,
        """
        iget-object v0, p0, Lska;->t:Lcom/amazonaws/ivs/player/MediaPlayer;
        invoke-static { p0, v0, p2 }, $NET_QUALITY_MGR->onSkaStreamLoad(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V
        """.trimIndent(),
    )

    // 2. Lska;->p(Lmnt;)V (regs=3, ins=2, outs=2 -> p0=v1, p1=v2)
    skaClass.methods.singleOrNull {
        it.name == "p" &&
            it.parameterTypes.size == 1 &&
            it.parameterTypes[0].toString() == "Lmnt;" &&
            it.returnType == "V"
    }?.addInstructions(
        0,
        "invoke-static { p0, p1 }, $NET_QUALITY_MGR->onSkaStateChanged(Ljava/lang/Object;Ljava/lang/Object;)V",
    )

    // 3. Ltv/twitch/android/shared/player/core/a;->onStateChanged(Player$State)V
    //    Verified at 0x005c: invoke-interface {v3}, Player;->play()V (v2=Lska, v3=MediaPlayer,
    //    target of 0x0057 if-eqz -> use addInstructionsAtControlFlowLabel).
    val listenerClass = mutableClassDefBy("Ltv/twitch/android/shared/player/core/a;")
    val onStateChanged = listenerClass.methods.singleOrNull {
        it.name == "onStateChanged" &&
            it.parameterTypes.size == 1 &&
            it.parameterTypes[0].toString() == "Lcom/amazonaws/ivs/player/Player\$State;" &&
            it.returnType == "V"
    }
    if (onStateChanged != null) {
        val playIdx = onStateChanged.instructions.indexOfFirst { insn ->
            if (insn.opcode != Opcode.INVOKE_INTERFACE) return@indexOfFirst false
            val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@indexOfFirst false
            ref.definingClass == "Lcom/amazonaws/ivs/player/Player;" && ref.name == "play" && ref.parameterTypes.isEmpty()
        }
        if (playIdx >= 0) {
            onStateChanged.addInstructionsAtControlFlowLabel(
                playIdx,
                "invoke-static { v2, v3 }, $NET_QUALITY_MGR->onSkaReady(Ljava/lang/Object;Ljava/lang/Object;)V",
            )
        }
    }

    // 3b. Ltv/twitch/android/shared/player/core/a;->onQualityChanged(Player$Quality)V
    //     Verified .registers 2 (ins=2, outs=1): p0=v0 (listener), p1=v1 (Quality).
    //     Upstream method is a no-op; hook entry so Lsl2.v and pending async quality expectations
    //     settle the instant IVS switches renditions.
    listenerClass.methods.singleOrNull {
        it.name == "onQualityChanged" &&
            it.parameterTypes.size == 1 &&
            it.parameterTypes[0].toString() == "Lcom/amazonaws/ivs/player/Quality;" &&
            it.returnType == "V"
    }?.addInstructions(
        0,
        "invoke-static { p0, p1 }, $NET_QUALITY_MGR->onCorePlayerListenerQualityChanged(Ljava/lang/Object;Ljava/lang/Object;)V",
    )

    // 4. Lska;->start()V: when READY arrived with Lska.A == false (transitioning to PAUSED),
    //    start() applies Lska.E and then invokes Player;->play()V at 0x003b. Hook right before
    //    that first Player;->play()V so quality is applied before playback starts.
    val startMethod = skaClass.methods.singleOrNull {
        it.name == "start" && it.parameterTypes.isEmpty() && it.returnType == "V"
    }
    if (startMethod != null) {
        val firstPlayIdx = startMethod.instructions.indexOfFirst { insn ->
            if (insn.opcode != Opcode.INVOKE_INTERFACE) return@indexOfFirst false
            val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@indexOfFirst false
            ref.definingClass == "Lcom/amazonaws/ivs/player/Player;" && ref.name == "play" && ref.parameterTypes.isEmpty()
        }
        if (firstPlayIdx >= 0) {
            val playerReg = (startMethod.instructions[firstPlayIdx] as FiveRegisterInstruction).registerC
            startMethod.addInstructionsAtControlFlowLabel(
                firstPlayIdx,
                "invoke-static { p0, v$playerReg }, $NET_QUALITY_MGR->onSkaReady(Ljava/lang/Object;Ljava/lang/Object;)V",
            )
        }
    }
}

/**
 * Intercepts Vertical / Compose Theatre's automatic quality restoration calls (`Lska;->g(String, Z)V`)
 * inside `Lcq70;->emit` (on `Lurt` READY event) and `Lmq70;-><init>` (on preloaded `Li150`), which
 * otherwise overwrite mobile auto-quality with Twitch's saved `Lv280` preference ("auto"/1080p)
 * immediately after `onSkaReady`.
 */
private fun BytecodePatchContext.hookLmq70AutoQualityInterception() {
    fun interceptSkaQualityCalls(classType: String, methodName: String) {
        val cls = classDefByOrNull(classType) ?: return
        val mutableCls = mutableClassDefBy(cls.type)
        mutableCls.methods.filter { it.name == methodName }.forEach { method ->
            val indices = method.instructions.indices.filter { idx ->
                val insn = method.instructions[idx]
                if (insn.opcode != Opcode.INVOKE_VIRTUAL) return@filter false
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@filter false
                ref.definingClass == "Lska;" &&
                    ref.name == "g" &&
                    ref.parameterTypes.size == 2 &&
                    ref.parameterTypes[0].toString() == "Ljava/lang/String;" &&
                    ref.parameterTypes[1].toString() == "Z" &&
                    ref.returnType == "V"
            }
            indices.asReversed().forEach { idx ->
                val insn = method.instructions[idx] as FiveRegisterInstruction
                method.replaceInstruction(
                    idx,
                    "invoke-static { v${insn.registerC}, v${insn.registerD}, v${insn.registerE} }, " +
                        "$NET_QUALITY_MGR->interceptLmq70AutoQuality(Ljava/lang/Object;Ljava/lang/String;Z)V",
                )
            }
        }
    }

    interceptSkaQualityCalls("Lcq70;", "emit")
    interceptSkaQualityCalls("Lmq70;", "<init>")
}

/**
 * Hooks React Native Theatre's IVS player (`Lcom/twitchrn/player/TwitchIVSPlayerView;`) for
 * pre-playback auto-quality, RN UI label sync (`playerController.emitQualities()`), and manual
 * quality selection preservation.
 */
private fun BytecodePatchContext.hookRnPlayerAutoQuality() {
    val rnClassDef = classDefByOrNull("Lcom/twitchrn/player/TwitchIVSPlayerView;") ?: return
    val rnClass = mutableClassDefBy(rnClassDef.type)

    // 1. maybeLoad()V: notify after `iput-object v0, v4, TwitchIVSPlayerView;->loadedUrl:String`
    rnClass.methods.singleOrNull {
        it.name == "maybeLoad" && it.parameterTypes.isEmpty() && it.returnType == "V"
    }?.let { method ->
        val putIdx = method.instructions.indexOfFirst { insn ->
            if (insn.opcode != Opcode.IPUT_OBJECT) return@indexOfFirst false
            val ref = (insn as? ReferenceInstruction)?.reference as? FieldReference ?: return@indexOfFirst false
            ref.definingClass == "Lcom/twitchrn/player/TwitchIVSPlayerView;" && ref.name == "loadedUrl"
        }
        if (putIdx >= 0) {
            val putInsn = method.instructions[putIdx] as TwoRegisterInstruction
            method.addInstructions(
                putIdx + 1,
                "invoke-static { v${putInsn.registerB}, v${putInsn.registerA} }, " +
                    "$NET_QUALITY_MGR->onRnPlayerLoad(Ljava/lang/Object;Ljava/lang/String;)V",
            )
        }
    }

    // 2. handleStateChanged(Player$State)V: apply quality right before `playbackIntent.onReady(player)`
    //    on READY so it runs before playback starts and before `playerController.emitQualities()`.
    rnClass.methods.singleOrNull {
        it.name == "handleStateChanged" &&
            it.parameterTypes.size == 1 &&
            it.parameterTypes[0].toString() == "Lcom/amazonaws/ivs/player/Player\$State;" &&
            it.returnType == "V"
    }?.let { method ->
        val onReadyIdx = method.instructions.indexOfFirst { insn ->
            if (insn.opcode != Opcode.INVOKE_VIRTUAL) return@indexOfFirst false
            val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@indexOfFirst false
            ref.definingClass == "Lcom/twitchrn/player/PlaybackIntent;" && ref.name == "onReady"
        }
        if (onReadyIdx >= 0) {
            val playerReg = (method.instructions[onReadyIdx] as FiveRegisterInstruction).registerD
            method.addInstructions(
                onReadyIdx,
                "invoke-static { p0, v$playerReg }, $NET_QUALITY_MGR->onRnPlayerReady(Ljava/lang/Object;Ljava/lang/Object;)V",
            )
        }
    }

    // 3. setQuality(String)V & setAutoQuality()V: suppress JS startup default-quality restore
    //    within the brief startup guard window while preserving all genuine manual user picks.
    rnClass.methods.singleOrNull {
        it.name == "setQuality" &&
            it.parameterTypes.size == 1 &&
            it.parameterTypes[0].toString() == "Ljava/lang/String;" &&
            it.returnType == "V"
    }?.addInstructionsWithLabels(
        0,
        """
        invoke-static { p0, p1 }, $NET_QUALITY_MGR->shouldAllowRnQualityCommand(Ljava/lang/Object;Ljava/lang/String;)Z
        move-result v0
        if-nez v0, :kizu_rn_allow_q
        return-void
        :kizu_rn_allow_q
        nop
        """.trimIndent(),
    )

    rnClass.methods.singleOrNull {
        it.name == "setAutoQuality" && it.parameterTypes.isEmpty() && it.returnType == "V"
    }?.let { method ->
        if (method.thisRegister < 1 || method.thisRegister > 15) {
            throw PatchException("RN auto-quality hook: setAutoQuality has invalid local count (${method.thisRegister}).")
        }
        method.addInstructionsWithLabels(
            0,
            """
            const-string v0, "auto"
            invoke-static { p0, v0 }, $NET_QUALITY_MGR->shouldAllowRnQualityCommand(Ljava/lang/Object;Ljava/lang/String;)Z
            move-result v0
            if-nez v0, :kizu_rn_allow_auto
            return-void
            :kizu_rn_allow_auto
            nop
            """.trimIndent(),
        )
    }

    // 4. handleQualityChanged$lambda$0(TwitchIVSPlayerView)V (verified .registers 2, ins=1: p0=v1):
    //    reconcile pending async quality expectation and clear lastEmittedQualitiesKey before
    //    playerController.emitQualities() so RN JS always receives the settled rendition label.
    rnClass.methods.singleOrNull {
        it.name == "handleQualityChanged\$lambda\$0" &&
            it.parameterTypes.size == 1 &&
            it.parameterTypes[0].toString() == "Lcom/twitchrn/player/TwitchIVSPlayerView;" &&
            it.returnType == "V"
    }?.addInstructions(
        0,
        "invoke-static { p0 }, $NET_QUALITY_MGR->onRnQualityChanged(Ljava/lang/Object;)V",
    )

    // 5. TwitchRNTheatreInitialPropsBuilder.build(...):
    //    filter Lv280;->q("_live", "auto") so RN JS doesn't initialize its quality label or trigger
    //    a stale fixed-quality restore from Lv280 while auto network quality is active.
    classDefByOrNull(
        "Ltv/twitch/android/feature/discovery/feed/rn/theatre/TwitchRNTheatreInitialPropsBuilder;",
    )?.let { propsDef ->
        val propsClass = mutableClassDefBy(propsDef.type)
        val buildMethod = propsClass.methods.singleOrNull {
            it.name == "build" && it.returnType == "Landroid/os/Bundle;"
        }
        if (buildMethod != null) {
            val insns = buildMethod.instructions
            val qCallIdx = insns.indexOfFirst { insn ->
                if (insn.opcode != Opcode.INVOKE_VIRTUAL) return@indexOfFirst false
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@indexOfFirst false
                ref.definingClass == "Lv280;" &&
                    ref.name == "q" &&
                    ref.parameterTypes.size == 2 &&
                    ref.returnType == "Ljava/lang/String;"
            }
            if (qCallIdx >= 0 && qCallIdx + 1 < insns.size && insns[qCallIdx + 1].opcode == Opcode.MOVE_RESULT_OBJECT) {
                val destReg = (insns[qCallIdx + 1] as OneRegisterInstruction).registerA
                val invokeLine = if (destReg <= 15) {
                    "invoke-static { v$destReg }, $NET_QUALITY_MGR->resolveRnInitialQuality(Ljava/lang/String;)Ljava/lang/String;"
                } else {
                    "invoke-static/range { v$destReg .. v$destReg }, $NET_QUALITY_MGR->resolveRnInitialQuality(Ljava/lang/String;)Ljava/lang/String;"
                }
                buildMethod.addInstructions(
                    qCallIdx + 2,
                    """
                    $invokeLine
                    move-result-object v$destReg
                    """.trimIndent(),
                )
            }
        }
    }
}

/**
 * Synchronizes Twitch 31.3.1's native quality labels and gear-menu checkmarks across Classic Live,
 * Classic VOD, and Vertical/Compose Theatre with the live IVS rendition (including short async
 * switch lag absorption):
 * 1. `Lj0a;->f()Ljava/lang/String;` (Classic Live & VOD options model read by `Las10;->D2`):
 *    Classic Live populates `Lj0a.i` from `Lpot` (`Lv280` saved pref) rather than `Lsl2;->s1()`.
 *    Verified `.registers 1 (ins=1, outs=0)` -> `p0` = `v0`, so `invoke-static { p0 }` +
 *    `move-result-object v0` + `return-object v0` requires zero extra registers.
 * 2. `Lmq70;->c2()Ljava/lang/String;` (Vertical / Compose Theatre current quality key):
 *    Verified `.registers 4 (ins=1, outs=2)` -> `v0` is free at entry.
 * 3. `Lpp60;->l(List, String, Function1, Lux9, I)V` (Compose quality picker sheet):
 *    Updates its unkeyed `remember { mutableStateOf(selectedQuality) }` (`Lwoq`) whenever the
 *    incoming `selectedQuality` parameter changes (e.g. live Wi-Fi <-> Mobile handover).
 */
private fun BytecodePatchContext.hookTwitchQualityLabelSync() {
    // 1. Classic Live/VOD gear menu selected quality key: Lj0a;->f()Ljava/lang/String;
    classDefByOrNull("Lj0a;")?.let { j0aDef ->
        mutableClassDefBy(j0aDef.type).methods.singleOrNull {
            it.name == "f" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;"
        }?.addInstructions(
            0,
            """
            invoke-static { p0 }, $NET_QUALITY_MGR->resolveClassicLiveQualityKey(Ljava/lang/Object;)Ljava/lang/String;
            move-result-object v0
            return-object v0
            """.trimIndent(),
        )
    }

    // 2. Vertical / Compose Theatre current quality key: Lmq70;->c2()Ljava/lang/String;
    classDefByOrNull("Lmq70;")?.let { mq70Def ->
        mutableClassDefBy(mq70Def.type).methods.singleOrNull {
            it.name == "c2" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;"
        }?.addInstructionsWithLabels(
            0,
            """
            invoke-static { p0 }, $NET_QUALITY_MGR->resolveVerticalQualityKey(Ljava/lang/Object;)Ljava/lang/String;
            move-result-object v0
            if-eqz v0, :kizu_mq70_c2_orig
            return-object v0
            :kizu_mq70_c2_orig
            nop
            """.trimIndent(),
        )
    }

    // 3. Compose quality sheet unkeyed remember state sync: Lpp60;->l(List, String, Function1, Lux9, I)V
    classDefByOrNull("Lpp60;")?.let { pp60Def ->
        val pp60Class = mutableClassDefBy(pp60Def.type)
        val qualityListMethod = pp60Class.methods.singleOrNull {
            it.name == "l" &&
                it.parameterTypes.size == 5 &&
                it.parameterTypes[0].toString() == "Ljava/util/List;" &&
                it.parameterTypes[1].toString() == "Ljava/lang/String;" &&
                it.parameterTypes[2].toString() == "Lkotlin/jvm/functions/Function1;" &&
                it.parameterTypes[3].toString() == "Lux9;" &&
                it.parameterTypes[4].toString() == "I" &&
                it.returnType == "V"
        }
        if (qualityListMethod != null) {
            val insns = qualityListMethod.instructions
            val mutableStateInitIdx = insns.indexOfFirst { insn ->
                if (insn.opcode != Opcode.INVOKE_STATIC) return@indexOfFirst false
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@indexOfFirst false
                ref.definingClass == "Landroidx/compose/runtime/j;" &&
                    ref.name == "e" &&
                    ref.parameterTypes.size == 1 &&
                    ref.returnType == "Lwoq;"
            }
            if (mutableStateInitIdx >= 0) {
                val selectedReg = (insns[mutableStateInitIdx] as FiveRegisterInstruction).registerC
                val castIdx = (mutableStateInitIdx + 1 until minOf(mutableStateInitIdx + 6, insns.size)).firstOrNull { i ->
                    val insn = insns[i]
                    if (insn.opcode != Opcode.CHECK_CAST) return@firstOrNull false
                    val ref = (insn as? ReferenceInstruction)?.reference as? TypeReference ?: return@firstOrNull false
                    ref.type == "Lwoq;"
                }
                if (castIdx != null) {
                    val stateReg = (insns[castIdx] as OneRegisterInstruction).registerA
                    if (stateReg <= 15 && selectedReg <= 15) {
                        qualityListMethod.addInstructions(
                            castIdx + 1,
                            "invoke-static { v$stateReg, v$selectedReg }, $NET_QUALITY_MGR->syncComposeQualityState(Ljava/lang/Object;Ljava/lang/String;)V",
                        )
                    }
                }
            }
        }
    }
}

/**
 * Hooks Twitch 31.3.1's verified user-only manual quality selection entry points so manual choices
 * are preserved until the player closes or Mobile <-> Wi-Fi switches:
 * - Classic Live: `Lpot;->b(Ljava/lang/Object;)V` (receives `Lnot` emitted by `Lgr10` on gear click)
 * - Classic VOD & Clip: `Lypt;->w2(Lxst;Ljava/lang/String;)V` (regs=8, ins=3 -> p2=v7)
 * - Compose / Vertical Theatre: `Lmq70;->j2(Ljava/lang/String;)V` (regs=10, ins=2 -> p1=v9)
 */
private fun BytecodePatchContext.hookManualQualitySelection() {
    val potB = classDefByOrNull("Lpot;")?.let { cls ->
        mutableClassDefBy(cls.type).methods.singleOrNull {
            it.name == "b" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0].toString() == "Ljava/lang/Object;" &&
                it.returnType == "V"
        }
    } ?: throw PatchException("Manual quality hook: Lpot;->b(Ljava/lang/Object;)V not found")
    val qStringIdx = potB.instructions.indexOfFirst { insn ->
        if (insn.opcode != Opcode.IGET_OBJECT) return@indexOfFirst false
        val ref = (insn as? ReferenceInstruction)?.reference as? FieldReference ?: return@indexOfFirst false
        ref.definingClass == "Ls280;" && ref.name == "a" && ref.type == "Ljava/lang/String;"
    }
    if (qStringIdx < 0) {
        throw PatchException("Manual quality hook: Ls280;->a:Ljava/lang/String; read not found in Lpot;->b")
    }
    val qReg = (potB.instructions[qStringIdx] as TwoRegisterInstruction).registerA
    potB.addInstructions(
        qStringIdx + 1,
        "invoke-static { v$qReg }, $NET_QUALITY_MGR->onUserManualQualitySelected(Ljava/lang/String;)V",
    )

    val w2 = classDefByOrNull("Lypt;")?.let { cls ->
        mutableClassDefBy(cls.type).methods.singleOrNull {
            it.name == "w2" &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes[0].toString() == "Lxst;" &&
                it.parameterTypes[1].toString() == "Ljava/lang/String;" &&
                it.returnType == "V"
        }
    } ?: throw PatchException("Manual quality hook: Lypt;->w2(Lxst;Ljava/lang/String;)V not found")
    w2.addInstructions(
        0,
        "invoke-static { p2 }, $NET_QUALITY_MGR->onUserManualQualitySelected(Ljava/lang/String;)V",
    )

    val j2 = classDefByOrNull("Lmq70;")?.let { cls ->
        mutableClassDefBy(cls.type).methods.singleOrNull {
            it.name == "j2" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0].toString() == "Ljava/lang/String;" &&
                it.returnType == "V"
        }
    } ?: throw PatchException("Manual quality hook: Lmq70;->j2(Ljava/lang/String;)V not found")
    j2.addInstructions(
        0,
        "invoke-static { p1 }, $NET_QUALITY_MGR->onUserManualQualitySelected(Ljava/lang/String;)V",
    )
}

/**
 * Coordinates Twitch 31.3.1's shared AudioFocus requester (`Lcs1;->a()V`) and Vertical/Portal
 * native IVS manager (`Lqzq;` / `Lnzq;`) with Audio-Only and Multi-View suppression:
 * 1. Prevents suppressed native players from stealing AudioFocus from `BackgroundAudioService`
 *    or Mode B Multi-View via `Lcs1;->a()V`.
 * 2. Registers `Lqzq;` (`Lyqt` -> `Lxqt.b:MediaPlayer`) so Vertical/Portal feed streams are
 *    cleanly paused/muted during Audio-Only & Multi-View and resumed afterward.
 */
private fun BytecodePatchContext.hookNativeAudioFocusAndPortalPlayers() {
    // 1. Lcs1;->a()V (verified regs=3, ins=1, outs=3 -> v0 free at entry, p0=v2)
    classDefByOrNull("Lcs1;")?.let { cs1Def ->
        mutableClassDefBy(cs1Def.type).methods.singleOrNull {
            it.name == "a" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }?.addInstructionsWithLabels(
            0,
            """
            invoke-static {}, $BG_AUDIO_PLAYER->shouldSuppressNativeAudioFocus()Z
            move-result v0
            if-eqz v0, :kizu_allow_native_focus
            return-void
            :kizu_allow_native_focus
            nop
            """.trimIndent(),
        )
    }

    // 2. Lqzq;-><init>(Lyqt;Lsyq;Lcj8;Lcs1;)V (verified regs=5, ins=5 -> p0=v0 at return-void)
    classDefByOrNull("Lqzq;")?.let { qzqDef ->
        val ctor = mutableClassDefBy(qzqDef.type).methods.singleOrNull {
            it.name == "<init>" && it.parameterTypes.size == 4 && it.returnType == "V"
        }
        if (ctor != null) {
            val retIdx = ctor.instructions.indexOfLast { it.opcode == Opcode.RETURN_VOID }
            if (retIdx >= 0) {
                ctor.addInstructionsAtControlFlowLabel(
                    retIdx,
                    "invoke-static { p0 }, $BLOCK_ADS_PATCH->registerPortalPlayerManager(Ljava/lang/Object;)V",
                )
            }
        }
    }

    // 3. Lnzq;->onStateChanged(Player$State)V (verified regs=6, ins=2 -> p0=v4, p1=v5)
    classDefByOrNull("Lnzq;")?.let { nzqDef ->
        mutableClassDefBy(nzqDef.type).methods.singleOrNull {
            it.name == "onStateChanged" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0].toString() == "Lcom/amazonaws/ivs/player/Player\$State;" &&
                it.returnType == "V"
        }?.addInstructions(
            0,
            """
            invoke-static { p0, p1 }, $BLOCK_ADS_PATCH->onPortalPlayerStateChanged(Ljava/lang/Object;Ljava/lang/Object;)V
            invoke-static { p0, p1 }, $NET_QUALITY_MGR->onPortalPlayerStateChanged(Ljava/lang/Object;Ljava/lang/Object;)V
            """.trimIndent(),
        )
    }
}

/**
 * Direct guard on Twitch 31.3.1's `TheatrePipController` (`tryEnterPip`, `enterNow`,
 * `enterOnUserLeave`) so RN/Vertical Theatre PiP is suppressed at source while Audio-Only
 * or dedicated Mode B Multi-View is active.
 */
private fun BytecodePatchContext.hookTheatrePipController() {
    val pipClass = classDefByOrNull(
        "Ltv/twitch/android/feature/discovery/feed/rn/theatre/TheatrePipController;",
    ) ?: return
    val mutablePip = mutableClassDefBy(pipClass.type)
    val targetNames = setOf("tryEnterPip", "enterNow", "enterOnUserLeave")
    mutablePip.methods.filter { it.name in targetNames && it.returnType == "Z" }.forEach { method ->
        method.addInstructionsWithLabels(
            0,
            """
            invoke-static {}, $BG_AUDIO_PLAYER->shouldSuppressSystemPip()Z
            move-result v0
            if-eqz v0, :kizu_pip_allow
            const/4 v0, 0x0
            return v0
            :kizu_pip_allow
            nop
            """.trimIndent(),
        )
    }
}

/**
 * Augments Twitch 31.3.1's PiP `RemoteAction` lists with Kizu's Audio-Only mode switch button
 * and Ad-Bypass Play/Pause controls:
 * 1. `Ldyq;->e(ZZ)V` (Classic & Vertical Theatre): right before `Builder.setActions(List)`.
 *    Verified `.registers 12 (ins=3, outs=5)`: `p0=v9 (Ldyq)`, `v0=ArrayList`, `v1` is dead at `setActions`.
 * 2. `Ls4k;->N(ThemedReactContext,Z,Luq1)ArrayList` (RN video PiP): right before `return-object`.
 */
private fun BytecodePatchContext.hookPipRemoteActions() {
    classDefByOrNull("Ldyq;")?.let { dyqDef ->
        val mutableDyq = mutableClassDefBy(dyqDef.type)
        val updateActions = mutableDyq.methods.singleOrNull {
            it.name == "e" &&
                it.parameterTypes.map { p -> p.toString() } == listOf("Z", "Z") &&
                it.returnType == "V"
        }
        val actField = mutableDyq.fields.firstOrNull { it.name == "a" }
        if (updateActions != null && actField != null) {
            val setActionsIdx = updateActions.instructions.indexOfFirst { insn ->
                if (insn.opcode != Opcode.INVOKE_VIRTUAL) return@indexOfFirst false
                val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@indexOfFirst false
                ref.definingClass == "Landroid/app/PictureInPictureParams\$Builder;" &&
                    ref.name == "setActions"
            }
            if (setActionsIdx >= 0) {
                val setActionsInsn = updateActions.instructions[setActionsIdx] as FiveRegisterInstruction
                val builderReg = setActionsInsn.registerC
                val listReg = setActionsInsn.registerD
                val locals = updateActions.thisRegister
                if (locals > 15) {
                    throw PatchException("PiP actions hook: Ldyq;->e p0 register ($locals) exceeds 4-bit limit.")
                }
                val usedAfter = mutableSetOf<Int>()
                for (i in (setActionsIdx + 1) until updateActions.instructions.size) {
                    when (val insn = updateActions.instructions[i]) {
                        is RegisterRangeInstruction ->
                            (insn.startRegister until insn.startRegister + insn.registerCount).forEach(usedAfter::add)
                        is FiveRegisterInstruction ->
                            listOf(insn.registerC, insn.registerD, insn.registerE, insn.registerF, insn.registerG)
                                .take(insn.registerCount)
                                .forEach(usedAfter::add)
                        is ThreeRegisterInstruction -> {
                            usedAfter.add(insn.registerA)
                            usedAfter.add(insn.registerB)
                            usedAfter.add(insn.registerC)
                        }
                        is TwoRegisterInstruction -> {
                            usedAfter.add(insn.registerA)
                            usedAfter.add(insn.registerB)
                        }
                        is OneRegisterInstruction -> usedAfter.add(insn.registerA)
                    }
                }
                val scratchReg = (1 until minOf(locals, 16)).firstOrNull {
                    it != builderReg && it != listReg && it !in usedAfter
                } ?: (0 until minOf(locals, 16)).firstOrNull {
                    it != builderReg && it != listReg && it !in usedAfter
                } ?: (1 until minOf(locals, 16)).firstOrNull {
                    it != builderReg && it != listReg
                } ?: (0 until minOf(locals, 16)).firstOrNull {
                    it != builderReg && it != listReg
                } ?: throw PatchException("PiP actions hook: no safe scratch register in Ldyq;->e.")
                updateActions.addInstructionsAtControlFlowLabel(
                    setActionsIdx,
                    """
                    iget-object v$scratchReg, p0, Ldyq;->a:${actField.type}
                    invoke-static { v$scratchReg, v$listReg }, $PIP_CONTROLS_BRIDGE->augmentClassicPipActions(Landroid/app/Activity;Ljava/util/ArrayList;)V
                    """.trimIndent(),
                )
            }
        }
    }

    classDefByOrNull("Ls4k;")?.let { s4kDef ->
        val mutableS4k = mutableClassDefBy(s4kDef.type)
        val rnActions = mutableS4k.methods.singleOrNull {
            it.name == "N" &&
                it.parameterTypes.size == 3 &&
                it.parameterTypes[0].toString() == "Lcom/facebook/react/uimanager/ThemedReactContext;" &&
                it.parameterTypes[1].toString() == "Z" &&
                it.returnType == "Ljava/util/ArrayList;"
        }
        if (rnActions != null) {
            val retIndices = rnActions.instructions.indices.filter {
                rnActions.instructions[it].opcode == Opcode.RETURN_OBJECT
            }
            retIndices.asReversed().forEach { retIdx ->
                val retReg = (rnActions.instructions[retIdx] as OneRegisterInstruction).registerA
                rnActions.addInstructionsAtControlFlowLabel(
                    retIdx,
                    "invoke-static/range { v$retReg .. v$retReg }, $PIP_CONTROLS_BRIDGE->augmentRnPipActions(Ljava/util/ArrayList;)V",
                )
            }
        }
    }
}

/**
 * Hooks Twitch 31.3.1's native Audio-Only controllers so both the in-player Audio-Only button and
 * the Android PiP "音声のみ" button switch directly into Twitch's official native Audio-Only mode
 * (`Lxst.AUDIO_AND_CHAT` + `TwitchPlaybackService`) and reopen directly onto the listening stream.
 *
 * All register layouts verified against Twitch 31.3.1 `base.apk`:
 * - `Lbtt;-><init>(Bundle, Lu280, Lolc, Lmn4, Lo57, Z)V`: regs=7, ins=7 (`p0=v0`, intact at RETURN_VOID)
 * - `Lbtt;->e(Lxst;)V`: regs=7, ins=2 (`p0=v5, p1=v6`, intact at index 0)
 * - `Lqs30;->S0()V`: regs=3, ins=1 (`p0=v2`, intact at index 0)
 * - `Lqs30;->onDestroy()V`: regs=3, ins=1 (`p0=v2`, intact at index 0)
 * - `Lypt;->S0()V`: regs=7, ins=1 (`p0=v6`, intact at index 0)
 * - `VerticalTheatreFragment;->onViewCreated(View, Bundle)V`: regs=20, ins=3 (`p0=v17`, range at index 0)
 * - `Ll7o;->x()Z`: regs=3, ins=1 (`v0` free at index 0)
 */
private fun BytecodePatchContext.hookNativeAudioModeControllers() {
    classDefByOrNull("Lbtt;")?.let { bttDef ->
        val mutableBtt = mutableClassDefBy(bttDef.type)

        mutableBtt.methods.singleOrNull {
            it.name == "<init>" && it.parameterTypes.size == 6 && it.returnType == "V"
        }?.let { ctor ->
            val retIndices = ctor.instructions.indices.filter {
                ctor.instructions[it].opcode == Opcode.RETURN_VOID
            }
            retIndices.asReversed().forEach { retIdx ->
                ctor.addInstructions(
                    retIdx,
                    "invoke-static { p0 }, $NATIVE_AUDIO_CTRL->registerModeController(Ljava/lang/Object;)V",
                )
            }
        }

        mutableBtt.methods.singleOrNull {
            it.name == "e" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0].toString() == "Lxst;" &&
                it.returnType == "V"
        }?.addInstructions(
            0,
            "invoke-static { p0, p1 }, $NATIVE_AUDIO_CTRL->onModeChanged(Ljava/lang/Object;Ljava/lang/Object;)V",
        )
    }

    classDefByOrNull("Lqs30;")?.let { qs30Def ->
        val mutableQs30 = mutableClassDefBy(qs30Def.type)

        mutableQs30.methods.singleOrNull {
            it.name == "S0" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }?.addInstructions(
            0,
            "invoke-static { p0 }, $NATIVE_AUDIO_CTRL->registerTheatrePresenter(Ljava/lang/Object;)V",
        )

        mutableQs30.methods.singleOrNull {
            it.name == "onDestroy" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }?.addInstructions(
            0,
            "invoke-static { p0 }, $NATIVE_AUDIO_CTRL->unregisterTheatrePresenter(Ljava/lang/Object;)V",
        )
    }

    classDefByOrNull("Lypt;")?.let { yptDef ->
        val mutableYpt = mutableClassDefBy(yptDef.type)
        mutableYpt.methods.singleOrNull {
            it.name == "S0" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }?.addInstructions(
            0,
            "invoke-static { p0 }, $NATIVE_AUDIO_CTRL->registerLegacyPresenter(Ljava/lang/Object;)V",
        )
    }

    classDefByOrNull("Ltv/twitch/android/feature/theatre/vertical/VerticalTheatreFragment;")?.let { vtDef ->
        val mutableVt = mutableClassDefBy(vtDef.type)
        mutableVt.methods.singleOrNull {
            it.name == "onViewCreated" &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes[0].toString() == "Landroid/view/View;" &&
                it.parameterTypes[1].toString() == "Landroid/os/Bundle;" &&
                it.returnType == "V"
        }?.addInstructions(
            0,
            "invoke-static/range { p0 .. p0 }, $NATIVE_AUDIO_CTRL->registerVerticalFragment(Ljava/lang/Object;)V",
        )

        mutableVt.methods.singleOrNull {
            it.name == "onDestroyView" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }?.addInstructions(
            0,
            "invoke-static {}, $NET_QUALITY_MGR->onPlayerClosed()V",
        )
    }

    classDefByOrNull("Ll7o;")?.let { l7oDef ->
        val mutableL7o = mutableClassDefBy(l7oDef.type)
        mutableL7o.methods.singleOrNull {
            it.name == "x" && it.parameterTypes.isEmpty() && it.returnType == "Z"
        }?.addInstructionsWithLabels(
            0,
            """
            invoke-static {}, $NATIVE_AUDIO_CTRL->shouldForceNativeBackgroundAudio()Z
            move-result v0
            if-eqz v0, :kizu_l7o_orig
            const/4 v0, 0x1
            return v0
            :kizu_l7o_orig
            nop
            """.trimIndent(),
        )
    }

    // Verified Twitch 31.3.1 `Lrpx;->c1(Z)V` (`RxNativePipPresenter.onPictureInPictureModeChanged`):
    // On PiP exit (`p1 == 0`), Twitch unconditionally emits `Lxst.VIDEO_AND_CHAT` to `Lbtt`,
    // overwriting `AUDIO_AND_CHAT` during our PiP -> Audio-Only handoff and resetting our reopen guard
    // before `ViewerLandingActivity.onPictureInPictureModeChanged` finishes (leaving `Q2 = true`).
    // - Lrpx;->c1(Z)V: regs=4, ins=2, outs=2 (`p0=v2`, `p1=v3`, `v0` free at entry)
    classDefByOrNull("Lrpx;")?.let { rpxDef ->
        val mutableRpx = mutableClassDefBy(rpxDef.type)
        mutableRpx.methods.singleOrNull {
            it.name == "c1" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0].toString() == "Z" &&
                it.returnType == "V"
        }?.addInstructionsWithLabels(
            0,
            """
            invoke-static { p1 }, $NATIVE_AUDIO_CTRL->shouldSuppressPipExitVideoModeReset(Z)Z
            move-result v0
            if-eqz v0, :kizu_rpx_orig
            return-void
            :kizu_rpx_orig
            nop
            """.trimIndent(),
        )
    }

    // Verified Twitch 31.3.1 `ViewerLandingActivity`:
    // When PiP closes via moveTaskToBack(true), onStop() sets P2=true before
    // onPictureInPictureModeChanged(false) runs, causing Twitch to set Q2=true and remove
    // TheatreModeFragment inside onStart(). Hook both to clear Q2/P2 when keeping the stream open.
    // - onStart()V: regs=13, ins=1 (`p0=v12`, intact at index 0 and at `iget-boolean ..., Q2:Z`)
    // - onPictureInPictureModeChanged(Z, Configuration)V: regs=7, ins=3 (`p0=v4`, `p1=v5`, intact at RETURN_VOID)
    classDefByOrNull("Ltv/twitch/android/feature/viewer/landing/ViewerLandingActivity;")?.let { vlaDef ->
        val mutableVla = mutableClassDefBy(vlaDef.type)

        mutableVla.methods.singleOrNull {
            it.name == "onStart" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }?.let { onStart ->
            val q2ReadIdx = onStart.instructions.indexOfFirst { insn ->
                if (insn.opcode != Opcode.IGET_BOOLEAN) return@indexOfFirst false
                val ref = (insn as? ReferenceInstruction)?.reference as? FieldReference ?: return@indexOfFirst false
                ref.definingClass == "Ltv/twitch/android/feature/viewer/landing/ViewerLandingActivity;" &&
                    ref.name == "Q2" &&
                    ref.type == "Z"
            }
            if (q2ReadIdx >= 0) {
                onStart.addInstructionsAtControlFlowLabel(
                    q2ReadIdx,
                    "invoke-static { p0 }, $NATIVE_AUDIO_CTRL->onLandingActivityStart(Landroid/app/Activity;)V",
                )
            }
            onStart.addInstructions(
                0,
                "invoke-static { p0 }, $NATIVE_AUDIO_CTRL->onLandingActivityStart(Landroid/app/Activity;)V",
            )
        }

        mutableVla.methods.singleOrNull {
            it.name == "onPictureInPictureModeChanged" &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes[0].toString() == "Z" &&
                it.parameterTypes[1].toString() == "Landroid/content/res/Configuration;" &&
                it.returnType == "V"
        }?.let { pipChanged ->
            val retIndices = pipChanged.instructions.indices.filter {
                pipChanged.instructions[it].opcode == Opcode.RETURN_VOID
            }
            retIndices.asReversed().forEach { retIdx ->
                pipChanged.addInstructionsAtControlFlowLabel(
                    retIdx,
                    "invoke-static { p0, p1 }, $NATIVE_AUDIO_CTRL->onLandingPipModeChanged(Landroid/app/Activity;Z)V",
                )
            }
        }
    }
}

/**
 * Verified against Twitch 31.3.1 `classes.dex` (`Las10;->v2(BaseViewDelegate)V`):
 *   0x000c: iput-object v9, v8, Las10;->M:Lgt10;
 *   0x000e: iget-object v2, v8, Las10;->n:Lwe9;
 *
 * Right after `iput-object v9, v8, Las10;->M:Lgt10;`, registers `v2` and `v3` are dead,
 * `v8` is `Las10` (with field `D:Lht10;` extending `ViewDelegateFactory`), and `v9` is
 * `Lgt10` (extending `BaseViewDelegate` with field `b:Landroid/view/View;`).
 */
private fun BytecodePatchContext.hookClassicStreamSettingsAttach() {
    val presenterClass = mutableClassDefBy("Las10;")
    val attachMethod = presenterClass.methods.singleOrNull {
        it.name == "v2" &&
            it.parameterTypes.size == 1 &&
            it.parameterTypes[0].toString() == "Ltv/twitch/android/core/mvp/viewdelegate/BaseViewDelegate;" &&
            it.returnType == "V"
    } ?: throw IllegalStateException("Las10;->v2(BaseViewDelegate)V not found in Twitch 31.3.1")

    val insns = attachMethod.instructions
    val putIdx = insns.indexOfFirst { insn ->
        if (insn.opcode != Opcode.IPUT_OBJECT) return@indexOfFirst false
        val ref = (insn as? ReferenceInstruction)?.reference as? FieldReference ?: return@indexOfFirst false
        ref.definingClass == "Las10;" && ref.name == "M" && ref.type == "Lgt10;"
    }
    if (putIdx < 0) {
        throw IllegalStateException("Las10;->M:Lgt10; iput-object not found in Las10;->v2")
    }

    val putInsn = insns[putIdx] as TwoRegisterInstruction
    val delegateReg = putInsn.registerA // v9 (Lgt10)
    val presenterReg = putInsn.registerB // v8 (Las10)

    attachMethod.addInstructions(
        putIdx + 1,
        """
        iget-object v2, v$delegateReg, Ltv/twitch/android/core/mvp/viewdelegate/BaseViewDelegate;->b:Landroid/view/View;
        iget-object v3, v$presenterReg, Las10;->D:Lht10;
        invoke-static { v2, v3 }, $OPTIONS_SUPPORT->onStreamSettingsAttached(Landroid/view/View;Ljava/lang/Object;)V
        """.trimIndent(),
    )
}

/**
 * Verified against Twitch 31.3.1 `classes5.dex` (`Lpp60;->j(Lux9;I)V`), `classes.dex`
 * (`Lep70;->invoke`), and `classes5.dex` (`Lrnn;->invoke`):
 * - `Lpp60;->j` renders `@string/options_title` (0x7f150f9a) at the top of the Compose options
 *   sheet column (`v7` = `Lux9` Composer, `v0..v6, v8, v9` dead after `Lr2s;->e`).
 * - We emit Twitch's own Compose section header (`Lv3k;->c`) and two native rows (`Ls4k;->b`)
 *   immediately after `Lr2s;->e`.
 * - `Lep70;->invoke` (live stream) and `Lrnn;->invoke` (VOD) pass their `onDismissRequest`
 *   (`Lsii`) into `Lw04;->i` (`ModalBottomSheet`); we register that exact callback so tapping
 *   either Kizu row closes the Compose sheet cleanly before opening Chat/Danmaku settings.
 */
private fun BytecodePatchContext.hookComposeStreamSettingsSheet() {
    // 1. Native Compose rows in Lpp60;->j(Lux9;I)V
    val pp60Class = mutableClassDefBy("Lpp60;")
    val headerMethod = pp60Class.methods.singleOrNull {
        it.name == "j" &&
            it.parameterTypes.size == 2 &&
            it.parameterTypes[0].toString() == "Lux9;" &&
            it.parameterTypes[1].toString() == "I" &&
            it.returnType == "V"
    } ?: throw IllegalStateException("Lpp60;->j(Lux9;I)V not found in Twitch 31.3.1")

    val hasOptionsTitle = headerMethod.instructions.any { insn ->
        (insn as? WideLiteralInstruction)?.wideLiteral == RES_STRING_OPTIONS_TITLE
    }
    if (!hasOptionsTitle) {
        throw IllegalStateException("Lpp60;->j does not reference @string/options_title (0x7f150f9a)")
    }

    val titleCallIdx = headerMethod.instructions.indexOfFirst { insn ->
        if (insn.opcode != Opcode.INVOKE_STATIC_RANGE) return@indexOfFirst false
        val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: return@indexOfFirst false
        ref.definingClass == "Lr2s;" && ref.name == "e"
    }
    if (titleCallIdx < 0) {
        throw IllegalStateException("Lr2s;->e call not found in Lpp60;->j")
    }
    val rangeInsn = headerMethod.instructions[titleCallIdx] as RegisterRangeInstruction
    if (rangeInsn.startRegister != 0 || rangeInsn.registerCount != 10) {
        throw IllegalStateException(
            "Unexpected Lr2s;->e register range in Lpp60;->j: v${rangeInsn.startRegister} count=${rangeInsn.registerCount}",
        )
    }

    headerMethod.addInstructions(
        titleCallIdx + 1,
        """
        const/4 v0, 0x0
        const/4 v1, 0x1
        const/4 v2, 0x0
        sget-object v3, $OPTIONS_SUPPORT->LABEL_SECTION_HEADER:Ljava/lang/String;
        invoke-static { v0, v1, v7, v2, v3 }, Lv3k;->c(IILux9;Lleq;Ljava/lang/String;)V

        sget-object v0, $OPTIONS_SUPPORT->LABEL_CHAT_SETTINGS:Ljava/lang/String;
        const/4 v1, 0x0
        const/4 v2, 0x0
        const/4 v3, 0x0
        const-class v4, Lsii;
        sget-object v5, Ltl50;->a:Ltl50;
        invoke-static { v4, v5 }, $OPTIONS_SUPPORT->composeChatSettingsCallback(Ljava/lang/Class;Ljava/lang/Object;)Ljava/lang/Object;
        move-result-object v4
        check-cast v4, Lsii;
        const/4 v5, 0x0
        const/4 v6, 0x0
        const/4 v8, 0x0
        const/16 v9, 0x6e
        invoke-static/range { v0 .. v9 }, Ls4k;->b(Ljava/lang/String;Lleq;Ljava/lang/String;ZLsii;Lkotlin/jvm/functions/Function2;Lkotlin/jvm/functions/Function2;Lux9;II)V

        sget-object v0, $OPTIONS_SUPPORT->LABEL_DANMAKU_SETTINGS:Ljava/lang/String;
        const/4 v1, 0x0
        const/4 v2, 0x0
        const/4 v3, 0x0
        const-class v4, Lsii;
        sget-object v5, Ltl50;->a:Ltl50;
        invoke-static { v4, v5 }, $OPTIONS_SUPPORT->composeDanmakuSettingsCallback(Ljava/lang/Class;Ljava/lang/Object;)Ljava/lang/Object;
        move-result-object v4
        check-cast v4, Lsii;
        const/4 v5, 0x0
        const/4 v6, 0x0
        const/4 v8, 0x0
        const/16 v9, 0x6e
        invoke-static/range { v0 .. v9 }, Ls4k;->b(Ljava/lang/String;Lleq;Ljava/lang/String;ZLsii;Lkotlin/jvm/functions/Function2;Lkotlin/jvm/functions/Function2;Lux9;II)V
        """.trimIndent(),
    )

    // 2. Capture exact onDismissRequest (Lsii) in Lep70;->invoke (live) and Lrnn;->invoke (VOD)
    hookComposeDismissCallback("Lep70;")
    hookComposeDismissCallback("Lrnn;")
}

private fun BytecodePatchContext.hookComposeDismissCallback(hostClassType: String) {
    val hostClass = mutableClassDefBy(hostClassType)
    val invokeMethod = hostClass.methods.singleOrNull {
        it.name == "invoke" &&
            it.parameterTypes.size == 2 &&
            it.parameterTypes[0].toString() == "Ljava/lang/Object;" &&
            it.parameterTypes[1].toString() == "Ljava/lang/Object;"
    } ?: return

    val insns = invokeMethod.instructions
    val castIdx = insns.indexOfFirst { insn ->
        if (insn.opcode != Opcode.CHECK_CAST) return@indexOfFirst false
        val ref = (insn as? ReferenceInstruction)?.reference as? TypeReference ?: return@indexOfFirst false
        ref.type == "Lsii;"
    }
    if (castIdx < 0) return

    val reg = (insns[castIdx] as OneRegisterInstruction).registerA
    val invokeStmt = if (reg <= 15) {
        "invoke-static { v$reg }, $OPTIONS_SUPPORT->registerComposeDismissCallback(Ljava/lang/Object;)V"
    } else {
        "invoke-static/range { v$reg .. v$reg }, $OPTIONS_SUPPORT->registerComposeDismissCallback(Ljava/lang/Object;)V"
    }
    invokeMethod.addInstructions(castIdx + 1, invokeStmt)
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
