package com.kaorios.patcher

import android.app.Application
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.data.settings.EditorPrefs
import com.kaorios.patcher.editor.SmaliTextMate
import com.kaorios.patcher.mcp.McpServerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class KaoriosApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this
        LogSink.init(this)
        LogSink.i("App", "KaoriosPatcher starting…")
        try {
            SmaliTextMate.init(this)
        } catch (t: Throwable) {
            LogSink.e("App", "Failed to init SmaliTextMate", t)
        }
        appScope.launch {
            runCatching {
                val snap = EditorPrefs.flow(this@KaoriosApp).first()
                if (snap.mcpEnabled) {
                    McpServerController.start(this@KaoriosApp, snap.mcpPort, snap.mcpLanAccess, snap.mcpToken)
                }
            }
        }
    }

    companion object {
        lateinit var instance: KaoriosApp
            private set
    }
}
