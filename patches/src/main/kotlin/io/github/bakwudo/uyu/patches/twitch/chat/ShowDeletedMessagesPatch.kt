package io.github.bakwudo.uyu.patches.twitch.chat

import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import io.github.bakwudo.uyu.patches.twitch.shared.Constants.COMPATIBILITY_TWITCH
import io.github.bakwudo.uyu.patches.util.addInstructionsAtControlFlowLabel
import io.github.bakwudo.uyu.patches.util.thisRegister

private const val SUPPORT = "Lapp/morphe/extension/twitch/chat/DeletedMessagesSupport;"
private const val SPANNED_STRING = "Landroid/text/SpannedString;"

internal val showDeletedMessagesPatch = bytecodePatch {
    compatibleWith(COMPATIBILITY_TWITCH)

    execute {
        // Restore Twitch's original formatted payload at the row factory call.
        val factory = DeletedMessageFormatterFingerprint.method
        val factoryOwner = DeletedMessageFormatterFingerprint.classDef.type
        val factoryParameters = factory.parameterTypes.map { it.toString() }
        fun isFactory(ref: MethodReference) = ref.definingClass == factoryOwner && ref.name == factory.name &&
            ref.parameterTypes.map { it.toString() } == factoryParameters && ref.returnType == factory.returnType
        fun signature(method: com.android.tools.smali.dexlib2.iface.Method) = method.name +
            "(" + method.parameterTypes.joinToString("") { it.toString() } + ")" + method.returnType
        val parents = mutableMapOf<String, String?>()
        val roots = mutableSetOf<String>()
        classDefForEach { def ->
            parents[def.type] = def.superclass
            val fields = def.fields.map { it.type }.toSet()
            if (def.superclass == "Ljava/lang/Object;" && "Landroid/view/View;" in fields && "Ljava/lang/ref/WeakReference;" in fields && "Landroidx/recyclerview/widget/RecyclerView;" in fields) roots += def.type
        }
        if (roots.size != 1) throw PatchException("Could not uniquely identify Twitch's RecyclerView holder base.")
        fun holder(type: String): Boolean {
            var current = type
            val seen = mutableSetOf<String>()
            while (seen.add(current)) { if (current in roots) return true; current = parents[current] ?: return false }
            return false
        }
        data class Site(val owner: String, val method: String, val index: Int)
        val sites = mutableListOf<Site>()
        classDefForEach { def ->
            if (!holder(def.type)) return@classDefForEach
            for (method in def.methods) {
                val insns = method.implementation?.instructions?.toList() ?: continue
                for ((index, insn) in insns.withIndex()) {
                    val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: continue
                    if (!isFactory(ref)) continue
                    val okShape = (insn is FiveRegisterInstruction && insn.registerCount == 5) ||
                        (insn is RegisterRangeInstruction && insn.registerCount == 5)
                    if (!okShape || insns.getOrNull(index + 1)?.opcode != Opcode.MOVE_RESULT_OBJECT) {
                        throw PatchException("Deleted factory call layout changed.")
                    }
                    sites += Site(def.type, signature(method), index)
                }
            }
        }
        if (sites.size != 1) throw PatchException("Expected one deleted-message row factory call, found " + sites.size + ".")
        val site = sites.single()
        val ownerClass = mutableClassDefBy(site.owner)
        val factoryParamSig = factoryParameters.joinToString("")
        val helperName = "kizuStyleOrFormatDeletedMessage"
        if (ownerClass.methods.none { it.name == helperName && it.parameterTypes.map { t -> t.toString() } == factoryParameters }) {
            // Dedicated static helper owns its own v0 local (6 registers total = 1 local + 5 params),
            // avoiding any scratch-register liveness hazard in the caller method.
            ownerClass.methods.add(
                ImmutableMethod(
                    ownerClass.type,
                    helperName,
                    factoryParameters.map { ImmutableMethodParameter(it, null, null) },
                    factory.returnType,
                    AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                    null,
                    null,
                    MutableMethodImplementation(6),
                ).toMutable().apply {
                    addInstructionsWithLabels(
                        0,
                        """
                            invoke-static { p1 }, $SUPPORT->styleDeletedMessageFromFactory(Landroid/text/Spanned;)Landroid/text/Spanned;
                            move-result-object v0
                            if-eqz v0, :kizu_native_deleted_factory
                            return-object v0
                            :kizu_native_deleted_factory
                            invoke-static { p0, p1, p2, p3, p4 }, $factoryOwner->${factory.name}($factoryParamSig)${factory.returnType}
                            move-result-object v0
                            return-object v0
                        """.trimIndent(),
                    )
                },
            )
        }
        val caller = ownerClass.methods.single { signature(it) == site.method }
        val targetRef = "${ownerClass.type}->$helperName($factoryParamSig)${factory.returnType}"
        when (val invokeInsn = caller.instructions[site.index]) {
            is FiveRegisterInstruction -> caller.replaceInstruction(
                site.index,
                "invoke-static { v${invokeInsn.registerC}, v${invokeInsn.registerD}, v${invokeInsn.registerE}, v${invokeInsn.registerF}, v${invokeInsn.registerG} }, $targetRef",
            )
            is RegisterRangeInstruction -> {
                val start = invokeInsn.startRegister
                caller.replaceInstruction(
                    site.index,
                    "invoke-static/range { v$start .. v${start + 4} }, $targetRef",
                )
            }
            else -> throw PatchException("Unexpected deleted factory call shape.")
        }

        val spanClass = mutableClassDefBy(DeletedMessageSpanCtorFingerprint.classDef)
        val accessField = spanClass.fields.singleOrNull { field -> field.type == "Z" }
            ?: throw PatchException("Twitch deleted messages: access flag field was not found uniquely.")

        spanClass.fields.singleOrNull { field -> field.type == SPANNED_STRING }
            ?: throw PatchException("Twitch deleted messages: original-message field was not found uniquely.")

        // Preserve the existing behaviour that lets non-moderators see deleted messages.
        val constructor = DeletedMessageSpanCtorFingerprint.method
        val iputIndices = constructor.instructions.indices.filter { idx ->
            val insn = constructor.instructions[idx]
            if (insn.opcode != Opcode.IPUT_BOOLEAN) return@filter false
            val ref = (insn as? ReferenceInstruction)?.reference as? FieldReference ?: return@filter false
            ref.definingClass == spanClass.type && ref.name == accessField.name && ref.type == "Z"
        }
        if (iputIndices.isNotEmpty()) {
            iputIndices.asReversed().forEach { idx ->
                val valueReg = (constructor.instructions[idx] as TwoRegisterInstruction).registerA
                constructor.addInstructionsAtControlFlowLabel(
                    idx,
                    """
                        invoke-static { v$valueReg }, $SUPPORT->resolveAccess(Z)Z
                        move-result v$valueReg
                    """.trimIndent(),
                )
            }
        } else {
            val returnIndices = constructor.instructions.indices.filter {
                constructor.instructions[it].opcode == Opcode.RETURN_VOID
            }
            if (returnIndices.isEmpty()) {
                throw PatchException("Twitch deleted messages: span constructor has no return-void.")
            }
            val thisReg = constructor.thisRegister
            val p3Reg = thisReg + 3
            val patchSmali = when {
                thisReg <= 15 && p3Reg <= 15 -> """
                    invoke-static/range { p3 .. p3 }, $SUPPORT->resolveAccess(Z)Z
                    move-result p3
                    iput-boolean p3, p0, $accessField
                """.trimIndent()
                thisReg >= 2 -> """
                    invoke-static/range { p3 .. p3 }, $SUPPORT->resolveAccess(Z)Z
                    move-result v0
                    move-object/from16 v1, p0
                    iput-boolean v0, v1, $accessField
                """.trimIndent()
                else -> throw PatchException(
                    "Twitch deleted messages: span constructor registers out of 4-bit range (p0=v$thisReg, p3=v$p3Reg).",
                )
            }
            returnIndices.asReversed().forEach { retIdx ->
                constructor.addInstructionsAtControlFlowLabel(retIdx, patchSmali)
            }
        }


    }
}
