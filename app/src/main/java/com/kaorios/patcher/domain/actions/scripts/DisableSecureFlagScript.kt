package com.kaorios.patcher.domain.actions.scripts

import com.kaorios.patcher.domain.actions.ActionScript
import com.kaorios.patcher.domain.actions.ScriptOp
import com.kaorios.patcher.domain.actions.SmaliEngine
import com.kaorios.patcher.domain.actions.smali.SmaliOps

/**
 * Script "Disable SecureFlag" — chèn hook `Landroid/security/kaorios/KaoriosHook;->isSecureFlag()Z`
 * vào 4 method bên services để cho phép screen capture trên các cửa sổ secure.
 *
 * Yêu cầu: framework + services đã được vá dex KaoriosToolbox 2.0.6+ (chứa class `KaoriosHook`).
 *
 * - `DevicePolicyCacheImpl.isScreenCaptureAllowed`: trả về true khi isSecureFlag()=true.
 * - `WindowManagerService.captureDisplay`: sau check `notAllowCaptureDisplay()` (nếu có), override
 *   kết quả về 0 khi isSecureFlag()=true; ROM không có block đó → bỏ qua op này, script vẫn OK.
 * - `WindowState.isSecureLocked`: trả về false khi isSecureFlag()=true.
 * - `WindowState.setSecureLocked`: return sớm (void) khi isSecureFlag()=true, bỏ qua gán secure.
 */
object DisableSecureFlagScript : ActionScript {
    override val id = "disable_secure_flag"
    override val displayName = "Disable SecureFlag"
    override val workingDirName = "disable_secure_flag"

    override val operations: List<ScriptOp> = listOf(
        // Op 1: DevicePolicyCacheImpl.isScreenCaptureAllowed(I)Z — return true when isSecureFlag.
        ScriptOp(
            key = "services/DevicePolicyCacheImpl.isScreenCaptureAllowed",
            classDescriptor = "Lcom/android/server/devicepolicy/DevicePolicyCacheImpl;",
            methodSignature = "isScreenCaptureAllowed(I)Z",
            checkBannedWords = false
        ) { m ->
            if (m.body.any { "KaoriosHook;->isSecureFlag" in it }) return@ScriptOp
            val lbl = SmaliOps.uniqueLabel(":cond_kaorios_sec", m.body.joinToString("\n"))
            val block = """
                invoke-static {}, Landroid/security/kaorios/KaoriosHook;->isSecureFlag()Z

                move-result v0

                if-eqz v0, $lbl

                const/4 v0, 0x1

                return v0

                $lbl
            """.trimIndent()
            SmaliEngine.insertAfterRegisters(m, block)
        },

        // Op 2 (A14-A16): WindowManagerService.captureDisplay(ScreenCapture$...) — optional if ROM lacks anchor.
        ScriptOp(
            key = "services/WindowManagerService.captureDisplay",
            classDescriptor = "Lcom/android/server/wm/WindowManagerService;",
            methodSignature = "captureDisplay(ILandroid/window/ScreenCapture\$CaptureArgs;Landroid/window/ScreenCapture\$ScreenCaptureListener;)V",
            checkBannedWords = false,
            optional = true
        ) { m ->
            patchCaptureDisplayMethod(m)
        },

        // Op 2b (A17+): WindowManagerService.captureDisplay(ScreenCaptureInternal$...) — optional.
        ScriptOp(
            key = "services/WindowManagerService.captureDisplayInternal",
            classDescriptor = "Lcom/android/server/wm/WindowManagerService;",
            methodSignature = "captureDisplay(ILandroid/window/ScreenCaptureInternal\$CaptureArgs;Landroid/window/ScreenCaptureInternal\$ScreenCaptureListener;)V",
            checkBannedWords = false,
            optional = true
        ) { m ->
            patchCaptureDisplayMethod(m)
        },

        // Op 3: WindowState.isSecureLocked()Z — return false when isSecureFlag.
        ScriptOp(
            key = "services/WindowState.isSecureLocked",
            classDescriptor = "Lcom/android/server/wm/WindowState;",
            methodSignature = "isSecureLocked()Z",
            checkBannedWords = false
        ) { m ->
            if (m.body.any { "KaoriosHook;->isSecureFlag" in it }) return@ScriptOp
            val lbl = SmaliOps.uniqueLabel(":cond_kaorios_sec", m.body.joinToString("\n"))
            val block = """
                invoke-static {}, Landroid/security/kaorios/KaoriosHook;->isSecureFlag()Z

                move-result v0

                if-eqz v0, $lbl

                const/4 v0, 0x0

                return v0

                $lbl
            """.trimIndent()
            SmaliEngine.insertAfterRegisters(m, block)
        },

        // Op 4: WindowState.setSecureLocked(Z)V — return early when isSecureFlag.
        ScriptOp(
            key = "services/WindowState.setSecureLocked",
            classDescriptor = "Lcom/android/server/wm/WindowState;",
            methodSignature = "setSecureLocked(Z)V",
            checkBannedWords = false
        ) { m ->
            if (m.body.any { "KaoriosHook;->isSecureFlag" in it }) return@ScriptOp
            val lbl = SmaliOps.uniqueLabel(":cond_kaorios_sec", m.body.joinToString("\n"))
            val block = """
                invoke-static {}, Landroid/security/kaorios/KaoriosHook;->isSecureFlag()Z

                move-result v0

                if-eqz v0, $lbl

                return-void

                $lbl
            """.trimIndent()
            SmaliEngine.insertAfterRegisters(m, block)
        }
    )

    private fun physicalRegister(m: SmaliEngine.MutableMethod, reg: String): Int {
        val num = reg.drop(1).toIntOrNull()
            ?: error("DisableSecureFlag: invalid register token '$reg'")
        if (!reg.startsWith("p")) return num
        val dirLine = m.body.firstOrNull {
            val t = it.trimStart()
            t.startsWith(".registers ") || t.startsWith(".locals ")
        } ?: error("DisableSecureFlag: missing register directive in ${SmaliEngine.methodName(m)}")
        val match = Regex("""^\s*\.(registers|locals)\s+(\d+)\s*$""").matchEntire(dirLine)
            ?: error("DisableSecureFlag: malformed register directive '$dirLine'")
        val count = match.groupValues[2].toInt()
        val locals = if (match.groupValues[1] == "locals") {
            count
        } else {
            count - SmaliEngine.paramRegisterCount(m.header, SmaliEngine.methodSignature(m.header))
        }
        require(locals >= 0) { "DisableSecureFlag: invalid parameter layout in ${SmaliEngine.methodName(m)}" }
        return locals + num
    }

    internal fun patchCaptureDisplayMethod(m: SmaliEngine.MutableMethod): Boolean {
        if (m.body.any { "KaoriosHook;->isSecureFlag" in it }) return false
        return SmaliEngine.tryInsertAfterMoveResultFollowingLine(
            m,
            anchorContains = "Lcom/android/server/wm/WindowManagerServiceStub;->notAllowCaptureDisplay(Lcom/android/server/wm/RootWindowContainer;I)Z"
        ) { movedReg, newReg ->
            val movedPhys = physicalRegister(m, movedReg)
            val newPhys = physicalRegister(m, newReg)
            require(movedPhys in 0..255 && newPhys in 0..255) {
                "DisableSecureFlag: register exceeds 8-bit encoding limit ($movedReg=v$movedPhys, $newReg=v$newPhys)"
            }
            val clearOp = if (movedPhys > 15) {
                "const/16 $movedReg, 0x0"
            } else {
                "const/4 $movedReg, 0x0"
            }
            val lbl = SmaliOps.uniqueLabel(":cond_kaorios_sec", m.body.joinToString("\n"))
            """
            invoke-static {}, Landroid/security/kaorios/KaoriosHook;->isSecureFlag()Z

            move-result $newReg

            if-eqz $newReg, $lbl

            $clearOp

            $lbl
            """.trimIndent()
        }
    }
}
