package app.aemu.update

/** Sunset modification, 2026-10-02: never cross-install distribution variants.
 * Modified for AEmulator Plus, 2026-10-04: single package, app.aemu.plus; no clone.
 * Modified for AEmulator-Plus-MCP, 2026-12-07: this fork's own package, app.aemu.plus.mcp, and its own releases. GPL-3.0; see NOTICE.md. */
object UpdateAssetPolicy {
    const val PACKAGE = "app.aemu.plus.mcp"

    /** True for an APK of this build: `*-app.aemu.plus.mcp.apk`. A plain `*-app.aemu.plus.apk` must never be offered. */
    fun matches(name: String, applicationId: String): Boolean =
        applicationId == PACKAGE && name.endsWith("-$PACKAGE.apk", ignoreCase = true)
}
