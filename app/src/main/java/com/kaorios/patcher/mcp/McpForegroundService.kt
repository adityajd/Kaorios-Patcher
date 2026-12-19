package com.kaorios.patcher.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.kaorios.patcher.BuildConfig
import com.kaorios.patcher.MainActivity
import com.kaorios.patcher.R
import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.data.settings.EditorPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicLong

data class McpRuntimeState(
    val running: Boolean = false,
    val host: String = "127.0.0.1",
    val port: Int = 8765,
    val lanUrl: String? = null,
    val localUrl: String = "http://127.0.0.1:8765/mcp",
    val requestsHandled: Int = 0,
    val lastMethod: String? = null,
    val error: String? = null
)

object McpServerController {
    private val _state = MutableStateFlow(McpRuntimeState())
    val state: StateFlow<McpRuntimeState> = _state.asStateFlow()

    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serverLock = Any()
    private val startGeneration = AtomicLong(0L)
    @Volatile
    private var startJob: Job? = null
    @Volatile
    private var server: McpHttpServer? = null
    @Volatile
    internal var lastKnownEnabled: Boolean? = null

    fun start(ctx: Context, port: Int, lanAccess: Boolean, token: String) {
        val appCtx = ctx.applicationContext
        lastKnownEnabled = true
        val generation = startGeneration.incrementAndGet()
        synchronized(serverLock) {
            startJob?.cancel()
            stopServerOnlyLocked()
            startJob = controllerScope.launch {
                startInternal(appCtx, port, lanAccess, token, generation)
            }
        }
    }

    private suspend fun startInternal(
        appCtx: Context,
        port: Int,
        lanAccess: Boolean,
        token: String,
        generation: Long
    ) {
        val bindHost = if (lanAccess) "0.0.0.0" else "127.0.0.1"
        try {
            val effectiveToken = token.trim().ifEmpty {
                val stored = runCatching { EditorPrefs.flow(appCtx).first().mcpToken.trim() }.getOrDefault("")
                if (stored.isNotEmpty()) {
                    stored
                } else {
                    val generated = McpHttpServer.generateToken()
                    runCatching {
                        EditorPrefs.update(appCtx) {
                            if (mcpToken.isBlank()) copy(mcpToken = generated) else this
                        }
                        EditorPrefs.flow(appCtx).first().mcpToken.trim().ifEmpty { generated }
                    }.getOrDefault(generated)
                }
            }
            if (generation != startGeneration.get() || !currentCoroutineContext().isActive) return

            val backend = AndroidMcpBackend(appCtx)
            val handler = McpHandler(
                backend = backend,
                serverVersion = BuildConfig.VERSION_NAME,
                onStats = { method ->
                    _state.update { cur ->
                        cur.copy(
                            requestsHandled = cur.requestsHandled + 1,
                            lastMethod = method
                        )
                    }
                }
            )
            val http = McpHttpServer(
                handler = handler,
                host = bindHost,
                port = port,
                authToken = effectiveToken,
                onLog = { msg -> LogSink.i("MCP", msg) }
            )
            val boundPort = http.start()
            val registered = synchronized(serverLock) {
                if (generation != startGeneration.get()) {
                    false
                } else {
                    stopServerOnlyLocked()
                    server = http
                    true
                }
            }
            if (!registered) {
                runCatching { http.stop() }
                return
            }

            val lanIp = if (lanAccess) detectLanIp() else null
            if (generation != startGeneration.get()) {
                synchronized(serverLock) {
                    if (server === http) stopServerOnlyLocked()
                }
                return
            }
            _state.update { prev ->
                McpRuntimeState(
                    running = true,
                    host = bindHost,
                    port = boundPort,
                    lanUrl = lanIp?.let { "http://$it:$boundPort/mcp" },
                    localUrl = "http://127.0.0.1:$boundPort/mcp",
                    requestsHandled = prev.requestsHandled,
                    lastMethod = prev.lastMethod,
                    error = null
                )
            }
            startKeepAliveService(appCtx, boundPort, lanAccess)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            LogSink.e("MCP", "Failed to start MCP server", t)
            if (generation == startGeneration.get()) {
                _state.update { cur ->
                    cur.copy(
                        running = false,
                        error = t.message ?: t.javaClass.simpleName
                    )
                }
            }
        }
    }

    fun stop(ctx: Context) {
        lastKnownEnabled = false
        startGeneration.incrementAndGet()
        synchronized(serverLock) {
            startJob?.cancel()
            startJob = null
            stopServerOnlyLocked()
        }
        _state.update { it.copy(running = false, error = null) }
        runCatching { ctx.applicationContext.stopService(Intent(ctx.applicationContext, McpForegroundService::class.java)) }
    }

    private fun stopServerOnlyLocked() {
        runCatching { server?.stop() }
        server = null
    }

    private fun startKeepAliveService(ctx: Context, port: Int, lanAccess: Boolean) {
        val intent = Intent(ctx, McpForegroundService::class.java).apply {
            putExtra(McpForegroundService.EXTRA_PORT, port)
            putExtra(McpForegroundService.EXTRA_LAN, lanAccess)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }.onFailure { t ->
            LogSink.w("MCP", "Foreground keepalive not started: ${t.message}")
        }
    }

    fun detectLanIp(): String? = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (intf in interfaces) {
            if (!intf.isUp || intf.isLoopback) continue
            val addrs = intf.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                    return addr.hostAddress
                }
            }
        }
        null
    }.getOrNull()
}

class McpForegroundService : Service() {

    companion object {
        const val EXTRA_PORT = "port"
        const val EXTRA_LAN = "lan"
        private const val CHANNEL_ID = "kaorios_mcp_server"
        private const val NOTIFICATION_ID = 4107
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val port = (intent?.getIntExtra(EXTRA_PORT, 8765) ?: 8765).coerceIn(1024, 65535)
        val lan = intent?.getBooleanExtra(EXTRA_LAN, false) ?: false
        ensureChannel()
        val notif = buildNotification(port, lan)
        val startedFg = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            true
        } catch (t: Throwable) {
            LogSink.e("MCP", "startForeground failed", t)
            false
        }
        if (!startedFg) {
            releaseLocks()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (McpServerController.lastKnownEnabled == false) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            releaseLocks()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        acquireLocks()
        if (!McpServerController.state.value.running) {
            serviceScope.launch {
                val snap = try {
                    EditorPrefs.flow(this@McpForegroundService).first()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    LogSink.e("MCP", "Failed to read EditorPrefs in FGS", t)
                    null
                }
                if (snap == null || !snap.mcpEnabled) {
                    McpServerController.lastKnownEnabled = false
                    withContext(Dispatchers.Main) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        releaseLocks()
                        stopSelf(startId)
                    }
                } else if (!McpServerController.state.value.running) {
                    McpServerController.start(this@McpForegroundService, snap.mcpPort, snap.mcpLanAccess, snap.mcpToken)
                }
            }
        }
        return if (McpServerController.lastKnownEnabled == true) START_STICKY else START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        LogSink.w("MCP", "Foreground service timeout reached (fgsType=$fgsType, startId=$startId)")
        releaseLocks()
        stopSelf(startId)
    }

    override fun onDestroy() {
        releaseLocks()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun acquireLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KaoriosPatcher:McpServer")
                    .apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(6L * 60L * 60L * 1000L)
            }
        }
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(WifiManager::class.java)
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "KaoriosPatcher:McpWifi")
                    .apply { setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.mcp_notification_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
                mgr.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(port: Int, lan: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val endpoint = if (lan) "0.0.0.0:$port/mcp" else "127.0.0.1:$port/mcp"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.mcp_notification_title))
            .setContentText(getString(R.string.mcp_notification_body_fmt, endpoint))
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }
}
