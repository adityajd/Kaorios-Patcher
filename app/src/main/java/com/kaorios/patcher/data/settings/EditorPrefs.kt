package com.kaorios.patcher.data.settings

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.kaorios.patcher.data.log.LogSink
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.editorDataStore by preferencesDataStore(
    name = "editor_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler {
        LogSink.w("EditorPrefs", "Corrupted preferences DataStore; resetting to defaults")
        emptyPreferences()
    }
)

/**
 * Tùy chọn người dùng cho smali editor (port từ SettingsActivity + preferences.xml của KaoriosManager).
 */
object EditorPrefs {
    private val KEY_FONT_SIZE = floatPreferencesKey("font_size")
    private val KEY_WORD_WRAP = booleanPreferencesKey("word_wrap")
    private val KEY_LINE_NUMBER = booleanPreferencesKey("line_number")
    private val KEY_AUTO_SAVE = booleanPreferencesKey("auto_save")
    private val KEY_THEME_OVERRIDE = stringPreferencesKey("theme_override")
    private val KEY_TAB_INDENT = booleanPreferencesKey("tab_indent")
    private val KEY_MCP_ENABLED = booleanPreferencesKey("mcp_enabled")
    private val KEY_MCP_PORT = intPreferencesKey("mcp_port")
    private val KEY_MCP_LAN = booleanPreferencesKey("mcp_lan")
    private val KEY_MCP_TOKEN = stringPreferencesKey("mcp_token")
    private val KEY_LOG_PASTE_PROVIDER = stringPreferencesKey("log_paste_provider")
    private val KEY_INCLUDE_TOOLBOX_APK = booleanPreferencesKey("include_toolbox_apk")

    data class Snapshot(
        val fontSize: Float = 14f,
        val wordWrap: Boolean = false,
        val lineNumber: Boolean = true,
        val autoSave: Boolean = false,
        val themeOverride: String = "system", // "system" | "dark" | "light"
        val tabIndent: Boolean = false,
        val mcpEnabled: Boolean = false,
        val mcpPort: Int = 8765,
        val mcpLanAccess: Boolean = false,
        val mcpToken: String = "",
        val logPasteProvider: String = "auto", // "auto" | "nullpaste" | "pasteguru"
        val includeToolboxApk: Boolean = true
    )

    fun flow(ctx: Context): Flow<Snapshot> = ctx.editorDataStore.data.map { p ->
        Snapshot(
            fontSize = p[KEY_FONT_SIZE] ?: 14f,
            wordWrap = p[KEY_WORD_WRAP] ?: false,
            lineNumber = p[KEY_LINE_NUMBER] ?: true,
            autoSave = p[KEY_AUTO_SAVE] ?: false,
            themeOverride = p[KEY_THEME_OVERRIDE] ?: "system",
            tabIndent = p[KEY_TAB_INDENT] ?: false,
            mcpEnabled = p[KEY_MCP_ENABLED] ?: false,
            mcpPort = (p[KEY_MCP_PORT] ?: 8765).coerceIn(1024, 65535),
            mcpLanAccess = p[KEY_MCP_LAN] ?: false,
            mcpToken = p[KEY_MCP_TOKEN] ?: "",
            logPasteProvider = p[KEY_LOG_PASTE_PROVIDER] ?: "auto",
            includeToolboxApk = p[KEY_INCLUDE_TOOLBOX_APK] ?: true
        )
    }

    suspend fun update(ctx: Context, mutator: Snapshot.() -> Snapshot) {
        ctx.editorDataStore.edit { p ->
            val current = Snapshot(
                fontSize = p[KEY_FONT_SIZE] ?: 14f,
                wordWrap = p[KEY_WORD_WRAP] ?: false,
                lineNumber = p[KEY_LINE_NUMBER] ?: true,
                autoSave = p[KEY_AUTO_SAVE] ?: false,
                themeOverride = p[KEY_THEME_OVERRIDE] ?: "system",
                tabIndent = p[KEY_TAB_INDENT] ?: false,
                mcpEnabled = p[KEY_MCP_ENABLED] ?: false,
                mcpPort = (p[KEY_MCP_PORT] ?: 8765).coerceIn(1024, 65535),
                mcpLanAccess = p[KEY_MCP_LAN] ?: false,
                mcpToken = p[KEY_MCP_TOKEN] ?: "",
                logPasteProvider = p[KEY_LOG_PASTE_PROVIDER] ?: "auto",
                includeToolboxApk = p[KEY_INCLUDE_TOOLBOX_APK] ?: true
            )
            val next = current.mutator()
            p[KEY_FONT_SIZE] = next.fontSize
            p[KEY_WORD_WRAP] = next.wordWrap
            p[KEY_LINE_NUMBER] = next.lineNumber
            p[KEY_AUTO_SAVE] = next.autoSave
            p[KEY_THEME_OVERRIDE] = next.themeOverride
            p[KEY_TAB_INDENT] = next.tabIndent
            p[KEY_MCP_ENABLED] = next.mcpEnabled
            p[KEY_MCP_PORT] = next.mcpPort.coerceIn(1024, 65535)
            p[KEY_MCP_LAN] = next.mcpLanAccess
            p[KEY_MCP_TOKEN] = next.mcpToken
            p[KEY_LOG_PASTE_PROVIDER] = next.logPasteProvider
            p[KEY_INCLUDE_TOOLBOX_APK] = next.includeToolboxApk
        }
    }
}
