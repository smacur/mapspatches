package org.ungoogled.patches.maps.ui.car

import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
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
 * from `<clinit>` by their string names (`car_satellite`, `satellite_on_at_startup`) so it works
 * across both Maps 26.44 and 26.47 obfuscation mappings.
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

        fun isControlBoundary(op: Opcode): Boolean {
            val n = op.name
            return n.startsWith("INVOKE") ||
                n.startsWith("IF_") ||
                n.startsWith("GOTO") ||
                n.startsWith("RETURN") ||
                n == "THROW" ||
                n.endsWith("_SWITCH")
        }

        /**
         * Replace the literal `false` passed as the default to Maps' boolean setting getter with a
         * live read of the Shapes switch, at every site. Returns how many sites changed.
         */
        fun readSwitchAtDefaultSites(targets: Set<Pair<String, String>>, shapesField: String): Int {
            var changed = 0
            classDefForEach { classDef ->
                if (classDef.type.startsWith("Lorg/ungoogled/")) return@classDefForEach
                for (method in classDef.methods) {
                    val code = method.implementation?.instructions?.toList() ?: continue
                    val sites = mutableListOf<Int>()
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
                        if (getter.parameterTypes.size != 2 || getter.parameterTypes[1].toString() != "Z") continue

                        val flagReg: Int
                        val boolReg: Int
                        when (call) {
                            is FiveRegisterInstruction -> {
                                if (call.registerCount != 3) continue
                                flagReg = call.registerD
                                boolReg = call.registerE
                            }
                            is RegisterRangeInstruction -> {
                                if (call.registerCount != 3) continue
                                flagReg = call.startRegister + 1
                                boolReg = call.startRegister + 2
                            }
                            else -> continue
                        }

                        var flagMatched = false
                        var boolIdx = -1
                        val start = maxOf(0, callIdx - 6)
                        for (j in callIdx - 1 downTo start) {
                            val prev = code[j]
                            val prevOp = prev.opcode
                            if (isControlBoundary(prevOp)) break
                            if (prevOp.setsRegister() && prev is OneRegisterInstruction) {
                                val reg = prev.registerA
                                if (!flagMatched && reg == flagReg) {
                                    if (prevOp == Opcode.SGET_OBJECT && prev is ReferenceInstruction) {
                                        val ref = prev.reference as? FieldReference
                                        if (ref != null && (ref.definingClass to ref.name) in targets) {
                                            flagMatched = true
                                        } else {
                                            break
                                        }
                                    } else {
                                        break
                                    }
                                }
                                if (boolIdx < 0 && reg == boolReg) {
                                    if (prevOp == Opcode.CONST_4 &&
                                        (prev as NarrowLiteralInstruction).narrowLiteral == 0 &&
                                        callIdx - j <= 4
                                    ) {
                                        boolIdx = j
                                    } else {
                                        break
                                    }
                                }
                            }
                            if (flagMatched && boolIdx >= 0) break
                        }
                        if (flagMatched && boolIdx >= 0) {
                            sites += boolIdx
                        }
                    }
                    if (sites.isEmpty()) continue

                    val mutable = mutableClassDefBy(classDef.type).methods.single {
                        it.name == method.name &&
                            it.returnType == method.returnType &&
                            it.parameterTypes.map(CharSequence::toString) == method.parameterTypes.map(CharSequence::toString)
                    }
                    for (index in sites.distinct().sortedDescending()) {
                        val register = (code[index] as OneRegisterInstruction).registerA
                        mutable.replaceInstruction(index, "sget-boolean v$register, $SHAPES->$shapesField:Z")
                        changed++
                    }
                }
            }
            return changed
        }

        val satelliteFields = findSettingFields("car_satellite", "Lbace;" to "fW")
        val satellite = readSwitchAtDefaultSites(satelliteFields, "CAR_SATELLITE")
        if (satellite == 0) {
            throw PatchException("car satellite setting has no read site any more (candidates=$satelliteFields)")
        }

        val startupFields = findSettingFields("satellite_on_at_startup", "Lbace;" to "N")
        val startup = readSwitchAtDefaultSites(startupFields, "SATELLITE_STARTUP")
        if (startup == 0) {
            throw PatchException("satellite-on-startup setting has no read site any more (candidates=$startupFields)")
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
