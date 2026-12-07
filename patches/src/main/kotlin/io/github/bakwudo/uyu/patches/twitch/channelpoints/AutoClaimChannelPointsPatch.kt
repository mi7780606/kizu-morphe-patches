package io.github.bakwudo.uyu.patches.twitch.channelpoints

import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import io.github.bakwudo.uyu.patches.twitch.settings.setPatchIncluded
import io.github.bakwudo.uyu.patches.twitch.settings.settingsPatch
import io.github.bakwudo.uyu.patches.twitch.shared.Constants.COMPATIBILITY_TWITCH
import io.github.bakwudo.uyu.patches.twitch.shared.sharedExtensionPatch
import io.github.bakwudo.uyu.patches.util.addInstructionsAtControlFlowLabel

private const val CHANNEL_CLASS =
    "Ltv/twitch/android/shared/chat/pub/messages/data/ChannelChatConnectionKey;"
private const val CHANNEL_POINTS =
    "Lapp/morphe/extension/channelpoints/ChannelPoints;"

internal val autoClaimChannelPointsPatch = bytecodePatch {
    compatibleWith(COMPATIBILITY_TWITCH)
    dependsOn(sharedExtensionPatch, settingsPatch)

    execute {
        setPatchIncluded("autoClaimChannelPoints")
        val classDef = classDefByOrNull(CHANNEL_CLASS)
            ?: throw PatchException("Kizu Channel Points: ChannelChatConnectionKey was not found.")
        val channelClass = mutableClassDefBy(classDef)
        val constructor = channelClass.methods.singleOrNull { method ->
            method.name == "<init>" &&
                method.returnType == "V" &&
                method.parameterTypes.map { it.toString() } ==
                    listOf("Ljava/lang/String;", "Ljava/lang/String;")
        } ?: throw PatchException(
            "Kizu Channel Points: expected one ChannelChatConnectionKey(String,String) constructor.",
        )

        val returnIndices = constructor.instructions.indices.filter {
            constructor.instructions[it].opcode == Opcode.RETURN_VOID
        }
        if (returnIndices.isEmpty()) {
            throw PatchException("Kizu Channel Points: channel constructor has no return-void.")
        }

        // This hook is owned by the Channel Points patch so auto-claim remains functional even
        // if the third-party-emotes patch changes independently.
        returnIndices.asReversed().forEach { returnIndex ->
            constructor.addInstructionsAtControlFlowLabel(
                returnIndex,
                "invoke-static/range { p1 .. p2 }, $CHANNEL_POINTS->onChannelChanged(Ljava/lang/String;Ljava/lang/String;)V",
            )
        }
    }
}
