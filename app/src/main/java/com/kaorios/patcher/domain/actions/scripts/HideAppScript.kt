package com.kaorios.patcher.domain.actions.scripts

import com.kaorios.patcher.domain.actions.ActionScript
import com.kaorios.patcher.domain.actions.ScriptOp
import com.kaorios.patcher.domain.actions.smali.AppsFilterBasePatch
import com.kaorios.patcher.domain.actions.smali.ComputerEnginePatch

/**
 * Script "Hide App" — chèn hook vào `ComputerEngine.shouldFilterApplication` và
 * `AppsFilterBase.shouldFilterApplication` (khi có mặt trên Android 15-17).
 */
object HideAppScript : ActionScript {
    override val id = "hide_app"
    override val displayName = "Hide App"
    override val workingDirName = "hide_app"

    override val operations: List<ScriptOp> = listOf(
        ScriptOp(
            key = "services/ComputerEngine.shouldFilterApplication",
            classDescriptor = "Lcom/android/server/pm/ComputerEngine;",
            methodSignature = "",
            checkBannedWords = false,
            fileTransform = { content ->
                ComputerEnginePatch.patchVisibilityOnly(content).first
            }
        ),
        ScriptOp(
            key = "services/AppsFilterBase.shouldFilterApplication",
            classDescriptor = "Lcom/android/server/pm/AppsFilterBase;",
            methodSignature = "",
            checkBannedWords = false,
            optional = true,
            fileTransform = { content ->
                AppsFilterBasePatch.patch(content).first
            }
        )
    )
}
