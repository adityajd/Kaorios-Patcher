package com.kaorios.patcher.ui.navigation

import android.net.Uri
import androidx.navigation.NavController
import com.kaorios.patcher.domain.model.WorkMode

object Routes {
    const val MODE_SELECT = "modeSelect"
    const val JAR_PICKER = "jarPicker/{mode}"
    fun jarPicker(mode: WorkMode) = "jarPicker/${mode.name}"

    const val BROWSER = "browser/{workDir}"
    fun browser(workDir: String) = "browser/${encode(workDir)}"

    const val EDITOR = "editor/{workDir}/{filePath}"
    fun editor(workDir: String, filePath: String) =
        "editor/${encode(workDir)}/${encode(filePath)}"

    const val LOG = "log"
    const val SETTINGS = "settings"
    const val JAVA_VIEW = "javaView/{filePath}"
    fun javaView(filePath: String) = "javaView/${encode(filePath)}"

    fun encode(s: String): String = Uri.encode(s)
    // Navigation Compose already URL-decodes route arguments once.
    fun decode(s: String?): String = s.orEmpty()
}

fun NavController.safeNavigate(route: String) {
    try {
        navigate(route)
    } catch (_: Throwable) {
    }
}

fun String?.toUriOrNull(): Uri? = this?.let { runCatching { Uri.parse(it) }.getOrNull() }
