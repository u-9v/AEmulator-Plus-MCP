/* Modified for AEmulator-Plus-MCP, 2026-12-07: the MCP server starts with the app (it is what this build is for).
 * GPL-3.0; see NOTICE.md. */
package app.aemu

import android.app.Application
import android.content.Intent
import app.aemu.core.Keeper
import app.aemu.mcp.McpConfig
import app.aemu.mcp.McpHost
import app.aemu.mcp.McpService

class AemuApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Keeper.ensureChannel(this)
        McpHost.init(this)
        if (McpConfig.load(this).enabled) {
            runCatching { startForegroundService(Intent(this, McpService::class.java)) }
                .onFailure { android.util.Log.w("AEmulatorMCP", "mcp: no service start: ${it.message}") }
        }
    }
}
