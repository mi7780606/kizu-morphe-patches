package io.github.bakwudo.uyu.patches.twitch.videostats

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import io.github.bakwudo.uyu.patches.twitch.shared.sharedExtensionPatch

/**
 * Retains the verified Twitch 31.3.1 player controller (`Lsl2;`) and injects a build-time-verified
 * direct helper method `Lsl2;->kizuCreateVideoStats(Landroid/view/View;)Ljava/lang/Object;` so
 * `VideoStatsRuntime` never needs `Class.forName` or obfuscated method-name reflection at runtime.
 */
internal val videoStatsPatch = bytecodePatch {
    dependsOn(sharedExtensionPatch)

    execute {
        val controller = mutableClassDefBy("Lsl2;")
        val expectedParameters = listOf(
            "Lqd;",
            "Lcs1;",
            "Lhhc;",
            "Lb3d;",
            "Loot;",
            "Last;",
            "Lu380;",
            "Landroid/content/Context;",
            "Ljava/lang/String;",
        )
        val constructors = controller.methods.filter { method ->
            method.name == "<init>" &&
                method.returnType == "V" &&
                method.parameterTypes.map { it.toString() } == expectedParameters
        }
        if (constructors.size != 1) {
            throw PatchException(
                "Video Stats: expected exactly one verified Lsl2 player-controller constructor; found ${constructors.size}.",
            )
        }

        // Build-time verification of all Twitch 31.3.1 VideoStats factory symbols.
        val hasX2 = controller.methods.any { it.name == "x2" && it.parameterTypes.isEmpty() && it.returnType == "Lz150;" }
        val hasR0 = controller.methods.any { it.name == "R0" && it.parameterTypes.isEmpty() && it.returnType == "Llvt;" }
        val hasS1 = controller.methods.any { it.name == "s1" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;" }
        if (!hasX2 || !hasR0 || !hasS1) {
            throw PatchException("Video Stats: verified Lsl2 getters (x2/R0/s1) missing in target APK.")
        }
        val factoryClass = classDefByOrNull("Lu480;")
            ?: throw PatchException("Video Stats: verified Lu480 factory class not found.")
        val hasFactory = factoryClass.methods.any {
            it.name == "a" &&
                it.parameterTypes.map(CharSequence::toString) == listOf("Lska;", "Llvt;", "Landroid/view/View;", "Ljava/lang/String;") &&
                it.returnType == "Ltv/twitch/android/shared/player/models/VideoStats;"
        }
        if (!hasFactory) {
            throw PatchException("Video Stats: verified Lu480;->a(Lska;Llvt;View;String)VideoStats not found.")
        }

        // Add direct non-reflective helper onto Lsl2; (.registers 6 -> v0..v3 locals, p0=v4 Lsl2, p1=v5 View).
        val bridgeMethod = ImmutableMethod(
            controller.type,
            "kizuCreateVideoStats",
            listOf(ImmutableMethodParameter("Landroid/view/View;", null, "displayView")),
            "Ljava/lang/Object;",
            AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
            null,
            null,
            MutableMethodImplementation(6),
        ).toMutable().apply {
            addInstructionsWithLabels(
                0,
                """
                invoke-virtual { p0 }, Lsl2;->x2()Lz150;
                move-result-object v0
                instance-of v1, v0, Lska;
                if-eqz v1, :kizu_vs_null
                check-cast v0, Lska;
                invoke-virtual { p0 }, Lsl2;->R0()Llvt;
                move-result-object v1
                if-eqz v1, :kizu_vs_null
                invoke-virtual { p0 }, Lsl2;->s1()Ljava/lang/String;
                move-result-object v2
                invoke-static { v0, v2 }, Lapp/morphe/extension/videostats/VideoStatsRuntime;->resolveQualityLabel(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;
                move-result-object v2
                if-nez v2, :kizu_vs_has_quality
                const-string v2, ""
                :kizu_vs_has_quality
                invoke-static { v0, v1, p1, v2 }, Lu480;->a(Lska;Llvt;Landroid/view/View;Ljava/lang/String;)Ltv/twitch/android/shared/player/models/VideoStats;
                move-result-object v0
                return-object v0
                :kizu_vs_null
                const/4 v0, 0x0
                return-object v0
                """.trimIndent(),
            )
        }
        controller.methods.add(bridgeMethod)

        constructors.single().apply {
            val exits = instructions.indices.filter { instructions[it].opcode == Opcode.RETURN_VOID }
            if (exits.isEmpty()) {
                throw PatchException("Video Stats: verified Lsl2 constructor has no return-void exit.")
            }
            exits.asReversed().forEach { index ->
                addInstructions(
                    index,
                    "invoke-static/range { p0 .. p0 }, " +
                        "Lapp/morphe/extension/videostats/VideoStatsRuntime;->bindPlayerContext(Ljava/lang/Object;)V",
                )
            }
        }
    }
}
