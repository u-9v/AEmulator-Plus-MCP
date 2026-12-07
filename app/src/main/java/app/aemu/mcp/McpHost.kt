/* Added for AEmulator-Plus-MCP, 2026-12-07: keeps the MCP server alive while the app is open (and after a reboot if
 * the user asked for it), and owns the one place the tools get their Context from. GPL-3.0; see NOTICE.md. */
package app.aemu.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import app.aemu.BuildConfig
import app.aemu.R
import app.aemu.core.EngineAssets
import org.json.JSONObject
import java.io.File

object McpHost {
    @Volatile private var appContext: Context? = null
    @Volatile private var server: McpServer? = null

    val ctx: Context get() = appContext ?: error("McpHost.init was not called")
    val port: Int get() = server?.port ?: 0
    val running: Boolean get() = server?.running == true

    fun init(c: Context) {
        if (appContext == null) {
            appContext = c.applicationContext
            EngineAssets.setOverlay(File(c.filesDir, "hotpatch/assets"))
        }
    }

    @Synchronized
    fun start(c: Context): Boolean {
        init(c)
        if (server?.running == true) return true
        val settings = McpConfig.load(ctx)
        if (!settings.enabled) return false
        val srv = McpServer(
            preferredPort = settings.port,
            loopbackOnly = !settings.lan,
            token = if (settings.auth) settings.token else "",
            serverName = "AEmulator-Plus-MCP",
            serverVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            instructions = INSTRUCTIONS,
            tools = { McpTools.build() },
            health = { health() },
        )
        if (!srv.start()) return false
        server = srv
        Log.i(McpServer.TAG, "mcp: ready on port ${srv.port}, token ${if (settings.auth) settings.token else "(not required)"}")
        return true
    }

    @Synchronized
    fun stop() {
        server?.stop()
        server = null
    }

    fun restart(c: Context) {
        stop()
        start(c)
    }

    fun health(): JSONObject = JSONObject()
        .put("name", "AEmulator-Plus-MCP")
        .put("version", BuildConfig.VERSION_NAME)
        .put("port", port)
        .put("running", running)
        .put("machines", McpConfig.states(ctx).size)
        .put("jobs", McpJobs.list().size)

    private const val INSTRUCTIONS = """
AEmulator Plus MCP drives the emulator on this phone. Typical loop:
1. vm_list to see the machines; vm_start with wait_seconds=120 to boot one.
2. device_screenshot to look at the screen, device_ui_dump for the element tree, then device_tap / device_swipe /
   device_text / device_key. Coordinates are guest pixels: (0,0) is the top-left of the screenshot.
3. device_shell runs commands inside the emulated Android (pm, am, settings, logcat...).
4. system_export writes the whole machine (system, settings and all apps with their data) to a .aessvm file;
   system_import brings it back as a new machine.
Long operations (firmware_import, system_export, system_import, vm_clone) answer at once with a job id; poll job_get.
"""

    fun note(ctx: Context, text: String): Notification {
        ensureChannel(ctx)
        val intent = Intent(ctx, app.aemu.ui.MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = android.app.PendingIntent.getActivity(ctx, 7, intent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(ctx, CHANNEL)
            .setContentTitle(ctx.getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_vm)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    fun ensureChannel(ctx: Context) {
        runCatching {
            ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "MCP server", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    const val CHANNEL = "mcp"
}

/** Foreground service so the server survives the app being in the background. */
class McpService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        McpHost.init(this)
        runCatching {
            val note = McpHost.note(this, "MCP on 127.0.0.1:${McpHost.port.coerceAtLeast(0)}")
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(9, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(9, note)
        }
        val ok = McpHost.start(this)
        if (!ok) runCatching { stopSelf() }
        return START_STICKY
    }
}

/** After a reboot: bring the server back if the user left it on. */
class McpBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val settings = McpConfig.load(context)
        if (!settings.enabled || !settings.autostart) return
        runCatching {
            context.startForegroundService(Intent(context, McpService::class.java))
        }.onFailure { Log.w(McpServer.TAG, "mcp: no boot start: ${it.message}") }
    }
}
