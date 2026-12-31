package org.ungoogled.patches.maps.ui.car

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import org.ungoogled.patches.maps.ui.SHAPES
import org.ungoogled.patches.maps.ui.markPatched
import org.ungoogled.patches.maps.ui.sharedExtensionPatch
import org.ungoogled.patches.shared.Constants.COMPATIBILITY_MAPS

/**
 * Car-side features that Google ships switched off, exposed as an "Android Auto" page in the
 * extension's Customization screen and read **at runtime**.
 *
 * Every switch is a `Shapes` boolean that `Shapes.wrap` refreshes from preferences at each Activity
 * attach, the same rail `HIDE_ADS` uses. The patch resolves the preference key fields dynamically
 * from `<clinit>` by their string names (`car_satellite`, `satellite_on_at_startup`) and traces
 * hoisted default `false` registers so it works across both Maps 26.44 and 26.47.
 */
@Suppress("unused")
val androidAutoOptionsPatch = bytecodePatch(
    name = "Android Auto options",
    description = "Adds an Android Auto page to the Customization screen: satellite view in the car, " +
        "restoring satellite view on startup, and keeping your navatar on car screens. All three are read " +
        "live, so changing one takes effect without repatching, and Maps' own settings stay the fallback. " +
        "Nothing here changes Maps' entitlements or downloads extra content.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_MAPS)

    // The switches live in the extension and are read from its Shapes class.
    dependsOn(sharedExtensionPatch)

    execute {
        markPatched("carOptionsPatched")

        data class SwitchSite(
            val callIdx: Int,
            val boolIdx: Int,
            val boolReg: Int,
            val directReplace: Boolean,
        )

        fun zeroInsn(reg: Int): String =
            if (reg <= 15) "const/4 v$reg, 0x0" else "const/16 v$reg, 0x0"

        fun isReturnOrThrow(op: Opcode): Boolean =
            op == Opcode.RETURN ||
                op == Opcode.RETURN_VOID ||
                op == Opcode.RETURN_OBJECT ||
                op == Opcode.RETURN_WIDE ||
                op == Opcode.THROW

        fun isBranch(op: Opcode): Boolean {
            val n = op.name
            return n.startsWith("IF_") || n.startsWith("GOTO") || n.endsWith("_SWITCH")
        }

        /**
         * Find static fields initialized in `<clinit>` right after a `const-string` matching
         * [keyName] (e.g. `"car_satellite"` or `"satellite_on_at_startup"`).
         */
        fun findSettingFields(keyName: String, fallback: Pair<String, String>): Set<Pair<String, String>> {
            val found = linkedSetOf<Pair<String, String>>()
            classDefForEach { classDef ->
                if (classDef.type.startsWith("Lorg/ungoogled/")) return@classDefForEach
                val clinit = classDef.methods.firstOrNull { it.name == "<clinit>" } ?: return@classDefForEach
                val code = clinit.implementation?.instructions?.toList() ?: return@classDefForEach
                for (i in code.indices) {
                    val insn = code[i]
                    if (insn.opcode != Opcode.CONST_STRING && insn.opcode != Opcode.CONST_STRING_JUMBO) continue
                    val str = ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string ?: continue
                    if (str != keyName) continue
                    val limit = minOf(code.size, i + 15)
                    for (j in i + 1 until limit) {
                        val next = code[j]
                        if (next.opcode != Opcode.SPUT_OBJECT) continue
                        val field = (next as? ReferenceInstruction)?.reference as? FieldReference ?: continue
                        if (field.definingClass == classDef.type) {
                            found += field.definingClass to field.name
                            break
                        }
                    }
                }
            }
            if (found.isEmpty()) found += fallback
            return found
        }

        fun traceFlag(code: List<Instruction>, callIdx: Int, startReg: Int, targets: Set<Pair<String, String>>): Int {
            var curReg = startReg
            val minIdx = maxOf(0, callIdx - 24)
            for (j in callIdx - 1 downTo minIdx) {
                val insn = code[j]
                val op = insn.opcode
                if (isReturnOrThrow(op)) break
                if (op.setsRegister() && insn is OneRegisterInstruction && insn.registerA == curReg) {
                    if (op == Opcode.SGET_OBJECT && insn is ReferenceInstruction) {
                        val ref = insn.reference as? FieldReference
                        if (ref != null && (ref.definingClass to ref.name) in targets) {
                            return j
                        }
                        return -1
                    }
                    if ((op == Opcode.MOVE_OBJECT || op == Opcode.MOVE_OBJECT_FROM16 || op == Opcode.MOVE_OBJECT_16) &&
                        insn is TwoRegisterInstruction
                    ) {
                        curReg = insn.registerB
                        continue
                    }
                    return -1
                }
            }
            return -1
        }

        fun traceZeroBool(code: List<Instruction>, callIdx: Int, startReg: Int): Int {
            var curReg = startReg
            val minIdx = maxOf(0, callIdx - 48)
            for (j in callIdx - 1 downTo minIdx) {
                val insn = code[j]
                val op = insn.opcode
                if (isReturnOrThrow(op)) break
                if (op.setsRegister() && insn is OneRegisterInstruction && insn.registerA == curReg) {
                    if ((op == Opcode.CONST_4 || op == Opcode.CONST_16 || op == Opcode.CONST) &&
                        insn is NarrowLiteralInstruction &&
                        insn.narrowLiteral == 0
                    ) {
                        return j
                    }
                    if ((op == Opcode.MOVE || op == Opcode.MOVE_FROM16 || op == Opcode.MOVE_16) &&
                        insn is TwoRegisterInstruction
                    ) {
                        curReg = insn.registerB
                        continue
                    }
                    return -1
                }
            }
            return -1
        }

        fun describeFieldUses(targets: Set<Pair<String, String>>): String {
            val snippets = mutableListOf<String>()
            classDefForEach { classDef ->
                if (snippets.size >= 4 || classDef.type.startsWith("Lorg/ungoogled/")) return@classDefForEach
                for (method in classDef.methods) {
                    if (snippets.size >= 4) break
                    val code = method.implementation?.instructions?.toList() ?: continue
                    for (i in code.indices) {
                        val insn = code[i]
                        if (insn.opcode != Opcode.SGET_OBJECT || insn !is ReferenceInstruction) continue
                        val ref = insn.reference as? FieldReference ?: continue
                        if ((ref.definingClass to ref.name) !in targets) continue
                        val from = maxOf(0, i - 2)
                        val to = minOf(code.size, i + 6)
                        val window = (from until to).joinToString("; ") { k ->
                            val x = code[k]
                            val r = (x as? ReferenceInstruction)?.reference?.toString()?.let { " $it" } ?: ""
                            "${x.opcode.name}$r"
                        }
                        snippets += "${classDef.type}->${method.name}: [$window]"
                        if (snippets.size >= 4) break
                    }
                }
            }
            return if (snippets.isEmpty()) "none" else snippets.joinToString(" | ")
        }

        /**
         * Replace or override the literal `false` passed as the default to Maps' boolean setting
         * getter with a live read of the Shapes switch, at every site. Returns how many sites changed.
         */
        fun readSwitchAtDefaultSites(targets: Set<Pair<String, String>>, shapesField: String): Int {
            var changed = 0
            classDefForEach { classDef ->
                if (classDef.type.startsWith("Lorg/ungoogled/")) return@classDefForEach
                for (method in classDef.methods) {
                    val code = method.implementation?.instructions?.toList() ?: continue
                    val sites = mutableListOf<SwitchSite>()
                    for (callIdx in code.indices) {
                        val call = code[callIdx] as? ReferenceInstruction ?: continue
                        val op = call.opcode
                        if (op != Opcode.INVOKE_INTERFACE && op != Opcode.INVOKE_INTERFACE_RANGE &&
                            op != Opcode.INVOKE_VIRTUAL && op != Opcode.INVOKE_VIRTUAL_RANGE
                        ) {
                            continue
                        }
                        val getter = call.reference as? MethodReference ?: continue
                        if (getter.returnType != "Z") continue
                        val params = getter.parameterTypes.map(CharSequence::toString)
                        if (params.size !in 2..3 || params.last() != "Z") continue

                        val recReg: Int
                        val flagCandidates: List<Int>
                        val boolReg: Int
                        when (call) {
                            is FiveRegisterInstruction -> {
                                if (call.registerCount != params.size + 1) continue
                                recReg = call.registerC
                                if (params.size == 2) {
                                    flagCandidates = listOf(call.registerD)
                                    boolReg = call.registerE
                                } else {
                                    flagCandidates = listOf(call.registerD, call.registerE)
                                    boolReg = call.registerF
                                }
                            }
                            is RegisterRangeInstruction -> {
                                if (call.registerCount != params.size + 1) continue
                                recReg = call.startRegister
                                if (params.size == 2) {
                                    flagCandidates = listOf(call.startRegister + 1)
                                    boolReg = call.startRegister + 2
                                } else {
                                    flagCandidates = listOf(call.startRegister + 1, call.startRegister + 2)
                                    boolReg = call.startRegister + 3
                                }
                            }
                            else -> continue
                        }

                        if (boolReg == recReg) continue
                        val matchedFlagReg = flagCandidates.firstOrNull { candidate ->
                            candidate != boolReg && traceFlag(code, callIdx, candidate, targets) >= 0
                        } ?: continue

                        val boolIdx = traceZeroBool(code, callIdx, boolReg)
                        if (boolIdx < 0) continue

                        val direct = callIdx - boolIdx <= 2 &&
                            (code[boolIdx] as? OneRegisterInstruction)?.registerA == boolReg &&
                            (boolIdx + 1 until callIdx).none { isBranch(code[it].opcode) }
                        sites += SwitchSite(callIdx, boolIdx, boolReg, direct)
                    }
                    if (sites.isEmpty()) continue

                    val sharedBoolIndices = sites.groupingBy { it.boolIdx }.eachCount()
                    val mutable = mutableClassDefBy(classDef.type).methods.single {
                        it.name == method.name &&
                            it.returnType == method.returnType &&
                            it.parameterTypes.map(CharSequence::toString) == method.parameterTypes.map(CharSequence::toString)
                    }

                    for (site in sites.sortedByDescending { it.callIdx }) {
                        val useDirect = site.directReplace && (sharedBoolIndices[site.boolIdx] ?: 0) == 1
                        val nextInsn = code.getOrNull(site.callIdx + 1)
                        val hasMoveResult = nextInsn?.opcode == Opcode.MOVE_RESULT
                        val moveResultOverwritesBool = hasMoveResult &&
                            (nextInsn as? OneRegisterInstruction)?.registerA == site.boolReg

                        if (!moveResultOverwritesBool) {
                            val restoreIdx = if (hasMoveResult) site.callIdx + 2 else site.callIdx + 1
                            if (restoreIdx < code.size) {
                                mutable.addInstructions(restoreIdx, zeroInsn(site.boolReg))
                            }
                        }

                        if (useDirect) {
                            mutable.replaceInstruction(
                                site.boolIdx,
                                "sget-boolean v${site.boolReg}, $SHAPES->$shapesField:Z",
                            )
                        } else {
                            mutable.addInstructions(
                                site.callIdx,
                                "sget-boolean v${site.boolReg}, $SHAPES->$shapesField:Z",
                            )
                        }
                        changed++
                    }
                }
            }
            return changed
        }

        val satelliteFields = findSettingFields("car_satellite", "Lbace;" to "fW")
        val satellite = readSwitchAtDefaultSites(satelliteFields, "CAR_SATELLITE")
        if (satellite == 0) {
            val uses = describeFieldUses(satelliteFields)
            throw PatchException("car satellite setting has no read site any more (candidates=$satelliteFields, uses=$uses)")
        }

        val startupFields = findSettingFields("satellite_on_at_startup", "Lbace;" to "N")
        val startup = readSwitchAtDefaultSites(startupFields, "SATELLITE_STARTUP")
        if (startup == 0) {
            val uses = describeFieldUses(startupFields)
            throw PatchException("satellite-on-startup setting has no read site any more (candidates=$startupFields, uses=$uses)")
        }
        println("Android Auto options: runtime switches at $satellite car-satellite ($satelliteFields) and $startup startup ($startupFields) sites")

        // The navatar controller's private guard, 26.47 Lvot; / 26.44 Lvok;. The guard takes the mode,
        // so it always has a local register for the switch.
        val guard = listOf("Lvot;" to "Lckmg;", "Lvok;" to "Lckbl;").firstNotNullOfOrNull { (owner, mode) ->
            runCatching {
                mutableClassDefBy(owner).methods.single {
                    it.name == "u" &&
                        it.parameterTypes.map(CharSequence::toString) == listOf(mode) &&
                        it.returnType == "Z"
                }
            }.getOrNull()?.let { owner to it }
        } ?: throw PatchException("the Android Auto navatar guard has no known read site")

        val method = guard.second
        if (method.implementation!!.registerCount - method.parameterTypes.size - 1 < 1) {
            throw PatchException("${guard.first} navatar guard has no local register")
        }

        val original = method.getInstruction(0)
        method.addInstructionsWithLabels(
            0,
            """
                sget-boolean v0, $SHAPES->NAVATAR_KEEP:Z
                if-eqz v0, :keep_native
                const/4 v0, 0x0
                return v0
            """,
            ExternalLabel("keep_native", original),
        )
        println("Android Auto options: navatar switch at ${guard.first}")
    }
}
