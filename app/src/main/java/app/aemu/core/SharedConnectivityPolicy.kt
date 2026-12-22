/* Added for AEmulator Plus (2026-12-19). GPL-3.0; see LICENSE. */
package app.aemu.core

/**
 * Android 14+ with Google Play services: SystemUI binds the shared-connectivity service (Instant Hotspot / Instant Tether)
 * and calls ISharedConnectivityService.registerCallback on it from its main looper. Play services has no Chimera module
 * config on a first boot here, so its ChimeraSrvcProxy answers the bind with a NullBinder and the call comes back as
 * IllegalStateException("Service without Chimera impl"). SharedConnectivityManager catches nothing, so com.android.systemui
 * dies and restarts every few seconds.
 *
 * The action the service answers is not always the platform's own one. On a Samsung One UI 7 (Android 15) image the log
 * says:
 *
 *     ChimeraSrvcProxy: com.google.android.gms.magictether.service.TetherService returning NullBinder
 *         for action com.google.android.gms.magictether.BIND
 *
 * so [ACTIONS] lists both. Without a service that answers the action the manager just stays unconnected.
 */
object SharedConnectivityPolicy {
    const val PACKAGE = "com.google.android.gms"

    /** the platform's own action, and the one Play services' config makes SystemUI bind */
    const val ACTION_PLATFORM = "android.service.sharedconnectivity.SharedConnectivityService"
    const val ACTION_MAGICTETHER = "com.google.android.gms.magictether.BIND"
    val ACTIONS = listOf(ACTION_PLATFORM, ACTION_MAGICTETHER)

    /** the class Play services' own log line names for [ACTION_MAGICTETHER]; used when that line is not in the log window */
    const val FALLBACK_COMPONENT = "com.google.android.gms.magictether.service.TetherService"

    const val CRASH_MARK = "Service without Chimera impl"
    const val CRASH_FRAME = "SharedConnectivityManager.registerCallbackInternal"

    /** SystemUI's crash: the exception text and the frame that registered the callback are in the same stack */
    fun crashed(log: String): Boolean = log.contains(CRASH_MARK) && log.contains(CRASH_FRAME)

    /**
     * Every class Play services' ChimeraSrvcProxy reported as answering one of [ACTIONS] with a NullBinder. In the raw log
     * device the tag and the message are separated by a NUL byte, in logcat text by ": ".
     */
    fun components(log: String): List<String> =
        Regex("ChimeraSrvcProxy[:\\u0000 ]+([\\w.$]+) returning NullBinder for action (${ACTIONS.joinToString("|") { Regex.escape(it) }})")
            .findAll(log).map { it.groupValues[1] }.distinct().toList()

    /** what to switch off: the classes the log names, or [FALLBACK_COMPONENT] when it names none */
    fun targets(log: String): List<String> = components(log).ifEmpty { listOf(FALLBACK_COMPONENT) }

    private val COMPONENT = Regex("[\\w.$]+")

    /**
     * The components `dumpsys package <pkg>` lists under "disabledComponents:" for user 0. This is read from the running
     * system on purpose: Android 12+ keeps package-restrictions.xml as binary XML, which the host cannot read.
     */
    fun disabledForUser0(dump: String): Set<String> {
        val out = LinkedHashSet<String>()
        var user0 = false
        var inList = false
        for (raw in dump.lines()) {
            val l = raw.trim()
            if (l.startsWith("User ")) { user0 = l.startsWith("User 0:"); inList = false; continue }
            if (!user0) continue
            if (l == "disabledComponents:") { inList = true; continue }
            if (inList) { if (l.contains('.') && COMPONENT.matches(l)) out += l else inList = false }
        }
        return out
    }

    /** the classes a marker file recorded; a marker of the first versions holds just "1", then the known class is meant */
    fun recorded(marker: String): List<String> =
        marker.lines().map { it.trim() }.filter { it.contains('.') && COMPONENT.matches(it) }.ifEmpty { targets("") }

    /**
     * Is the work a marker stands for still in place? The marker lives in /data next to the user's data, but the switch
     * itself is in the package restrictions, which a data reset wipes; a marker left behind would then keep the fix from
     * running again and SystemUI would die on every start.
     */
    fun stillSwitchedOff(marker: String, packageDump: String): Boolean =
        disabledForUser0(packageDump).containsAll(recorded(marker))
}
