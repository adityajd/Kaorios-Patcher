package com.kaorios.patcher.domain.actions.scripts

import com.kaorios.patcher.domain.actions.ActionScript
import com.kaorios.patcher.domain.actions.ScriptOp
import com.kaorios.patcher.domain.actions.SmaliEngine
import com.kaorios.patcher.domain.actions.smali.NameValueCachePatch
import com.kaorios.patcher.domain.actions.smali.SmaliOps

/**
 * Script "HideDevOptions" — ẩn Developer Options bằng cách chèn hook check vào các method
 * Settings của framework.
 *
 * Hook gọi `Landroid/security/kaorios/KaoriosHook;->shouldHideDevStatus()` để kiểm tra
 * xem có nên ẩn developer options hay không.
 */
object HideDevOptionsScript : ActionScript {
    override val id = "hide_dev_options"
    override val displayName = "HideDevOptions"
    override val workingDirName = "hide_dev_options"

    override val operations: List<ScriptOp> = listOf(
        // === Settings$Config ===
        ScriptOp(
            key = "framework/Settings.Config.getString",
            classDescriptor = "Landroid/provider/Settings\$Config;",
            methodSignature = "getString(Ljava/lang/String;)Ljava/lang/String;",
            checkBannedWords = false
        ) { m ->
            insertConfigStringHookIfMissing(m)
        },

        // === Settings$Global ===
        ScriptOp(
            key = "framework/Settings.Global.getInt_ContentResolver_String",
            classDescriptor = "Landroid/provider/Settings\$Global;",
            methodSignature = "getInt(Landroid/content/ContentResolver;Ljava/lang/String;)I",
            checkBannedWords = false
        ) { m ->
            insertIntHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.Global.getInt_ContentResolver_String_Int",
            classDescriptor = "Landroid/provider/Settings\$Global;",
            methodSignature = "getInt(Landroid/content/ContentResolver;Ljava/lang/String;I)I",
            checkBannedWords = false
        ) { m ->
            insertIntHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.Global.getString_ContentResolver_String",
            classDescriptor = "Landroid/provider/Settings\$Global;",
            methodSignature = "getString(Landroid/content/ContentResolver;Ljava/lang/String;)Ljava/lang/String;",
            checkBannedWords = false
        ) { m ->
            insertStringHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.Global.getStringForUser",
            classDescriptor = "Landroid/provider/Settings\$Global;",
            methodSignature = "getStringForUser(Landroid/content/ContentResolver;Ljava/lang/String;I)Ljava/lang/String;",
            checkBannedWords = false
        ) { m ->
            insertStringHookIfMissing(m)
        },

        // === Settings$NameValueCache ===
        ScriptOp(
            key = "framework/Settings.NameValueCache.getStringForUser",
            classDescriptor = "Landroid/provider/Settings\$NameValueCache;",
            methodSignature = "",
            checkBannedWords = false,
            fileTransform = { content ->
                if ("KaoriosHook;->shouldHideDevStatus" in content) content
                else NameValueCachePatch.patch(content).first
            }
        ),

        // === Settings$Secure ===
        ScriptOp(
            key = "framework/Settings.Secure.getInt_ContentResolver_String",
            classDescriptor = "Landroid/provider/Settings\$Secure;",
            methodSignature = "getInt(Landroid/content/ContentResolver;Ljava/lang/String;)I",
            checkBannedWords = false
        ) { m ->
            insertIntHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.Secure.getInt_ContentResolver_String_Int",
            classDescriptor = "Landroid/provider/Settings\$Secure;",
            methodSignature = "getInt(Landroid/content/ContentResolver;Ljava/lang/String;I)I",
            checkBannedWords = false
        ) { m ->
            insertIntHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.Secure.getIntForUser_ContentResolver_String_Int",
            classDescriptor = "Landroid/provider/Settings\$Secure;",
            methodSignature = "getIntForUser(Landroid/content/ContentResolver;Ljava/lang/String;I)I",
            checkBannedWords = false
        ) { m ->
            insertIntHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.Secure.getIntForUser_ContentResolver_String_Int_Int",
            classDescriptor = "Landroid/provider/Settings\$Secure;",
            methodSignature = "getIntForUser(Landroid/content/ContentResolver;Ljava/lang/String;II)I",
            checkBannedWords = false
        ) { m ->
            insertIntHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.Secure.getString_ContentResolver_String",
            classDescriptor = "Landroid/provider/Settings\$Secure;",
            methodSignature = "getString(Landroid/content/ContentResolver;Ljava/lang/String;)Ljava/lang/String;",
            checkBannedWords = false
        ) { m ->
            insertStringHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.Secure.getStringForUser",
            classDescriptor = "Landroid/provider/Settings\$Secure;",
            methodSignature = "getStringForUser(Landroid/content/ContentResolver;Ljava/lang/String;I)Ljava/lang/String;",
            checkBannedWords = false
        ) { m ->
            insertStringHookIfMissing(m)
        },

        // === Settings$System ===
        ScriptOp(
            key = "framework/Settings.System.getInt_ContentResolver_String",
            classDescriptor = "Landroid/provider/Settings\$System;",
            methodSignature = "getInt(Landroid/content/ContentResolver;Ljava/lang/String;)I",
            checkBannedWords = false
        ) { m ->
            insertIntHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.System.getInt_ContentResolver_String_Int",
            classDescriptor = "Landroid/provider/Settings\$System;",
            methodSignature = "getInt(Landroid/content/ContentResolver;Ljava/lang/String;I)I",
            checkBannedWords = false
        ) { m ->
            insertIntHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.System.getIntForUser_ContentResolver_String_Int",
            classDescriptor = "Landroid/provider/Settings\$System;",
            methodSignature = "getIntForUser(Landroid/content/ContentResolver;Ljava/lang/String;I)I",
            checkBannedWords = false
        ) { m ->
            insertIntHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.System.getIntForUser_ContentResolver_String_Int_Int",
            classDescriptor = "Landroid/provider/Settings\$System;",
            methodSignature = "getIntForUser(Landroid/content/ContentResolver;Ljava/lang/String;II)I",
            checkBannedWords = false
        ) { m ->
            insertIntHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.System.getString_ContentResolver_String",
            classDescriptor = "Landroid/provider/Settings\$System;",
            methodSignature = "getString(Landroid/content/ContentResolver;Ljava/lang/String;)Ljava/lang/String;",
            checkBannedWords = false
        ) { m ->
            insertStringHookIfMissing(m)
        },

        ScriptOp(
            key = "framework/Settings.System.getStringForUser",
            classDescriptor = "Landroid/provider/Settings\$System;",
            methodSignature = "getStringForUser(Landroid/content/ContentResolver;Ljava/lang/String;I)Ljava/lang/String;",
            checkBannedWords = false
        ) { m ->
            insertStringHookIfMissing(m)
        }
    )

    private fun insertIntHookIfMissing(m: SmaliEngine.MutableMethod) {
        if (m.body.any { "KaoriosHook;->shouldHideDevStatus" in it }) return
        val stockLbl = SmaliOps.uniqueLabel(":cond_kaorios", m.body.joinToString("\n"))
        val block = """
            if-eqz p0, $stockLbl

            invoke-virtual {p0}, Landroid/content/ContentResolver;->getPackageName()Ljava/lang/String;

            move-result-object v0

            invoke-static {p0, v0, p1}, Landroid/security/kaorios/KaoriosHook;->shouldHideDevStatus(Landroid/content/ContentResolver;Ljava/lang/String;Ljava/lang/String;)Z

            move-result v0

            if-eqz v0, $stockLbl

            const/4 p0, 0x0

            return p0

            $stockLbl
        """.trimIndent()
        SmaliEngine.insertAfterEndAnnotation(m, block)
    }

    private fun insertStringHookIfMissing(m: SmaliEngine.MutableMethod) {
        if (m.body.any { "KaoriosHook;->shouldHideDevStatus" in it }) return
        val bodyText = m.body.joinToString("\n")
        val stockLbl = SmaliOps.uniqueLabel(":cond_kaorios", bodyText)
        val nonA11yLbl = SmaliOps.uniqueLabel(":cond_kaorios_not_a11y", "$bodyText\n$stockLbl")
        val block = """
            if-eqz p0, $stockLbl

            invoke-virtual {p0}, Landroid/content/ContentResolver;->getPackageName()Ljava/lang/String;

            move-result-object v0

            invoke-static {p0, v0, p1}, Landroid/security/kaorios/KaoriosHook;->shouldHideDevStatus(Landroid/content/ContentResolver;Ljava/lang/String;Ljava/lang/String;)Z

            move-result v0

            if-eqz v0, $stockLbl

            const-string v0, "enabled_accessibility_services"

            invoke-virtual {v0, p1}, Ljava/lang/String;->equals(Ljava/lang/Object;)Z

            move-result v0

            if-eqz v0, $nonA11yLbl

            const-string p0, ""

            return-object p0

            $nonA11yLbl

            const-string p0, "0"

            return-object p0

            $stockLbl
        """.trimIndent()
        SmaliEngine.insertAfterEndAnnotation(m, block)
    }

    private fun insertConfigStringHookIfMissing(m: SmaliEngine.MutableMethod) {
        if (m.body.any { "KaoriosHook;->shouldHideDevStatus" in it }) return
        val bodyText = m.body.joinToString("\n")
        val stockLbl = SmaliOps.uniqueLabel(":cond_kaorios", bodyText)
        val nonA11yLbl = SmaliOps.uniqueLabel(":cond_kaorios_not_a11y", "$bodyText\n$stockLbl")
        val block = """
            invoke-static {}, Landroid/provider/Settings${'$'}Config;->getContentResolver()Landroid/content/ContentResolver;

            move-result-object v0

            if-eqz v0, $stockLbl

            invoke-virtual {v0}, Landroid/content/ContentResolver;->getPackageName()Ljava/lang/String;

            move-result-object v1

            invoke-static {v0, v1, p0}, Landroid/security/kaorios/KaoriosHook;->shouldHideDevStatus(Landroid/content/ContentResolver;Ljava/lang/String;Ljava/lang/String;)Z

            move-result v1

            if-eqz v1, $stockLbl

            const-string v0, "enabled_accessibility_services"

            invoke-virtual {v0, p0}, Ljava/lang/String;->equals(Ljava/lang/Object;)Z

            move-result v0

            if-eqz v0, $nonA11yLbl

            const-string p0, ""

            return-object p0

            $nonA11yLbl

            const-string p0, "0"

            return-object p0

            $stockLbl
        """.trimIndent()
        SmaliEngine.insertAfterEndAnnotation(m, block)
    }
}
