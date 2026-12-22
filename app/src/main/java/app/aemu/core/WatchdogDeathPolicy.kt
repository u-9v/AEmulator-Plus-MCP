package app.aemu.core

/**
 * Added for AEmulator Plus (2026-12-17). system_server that Android's own Watchdog kills.
 *
 * A guest whose system_server is too slow to answer the Watchdog is killed by it, and the zygote, which sees the
 * system server gone, kills itself: the host only sees "zygote exited (code 137)" and reports it as a SIGKILL of
 * unknown cause. The guest log says who did it:
 *
 *   W Watchdog: *** WATCHDOG KILLING SYSTEM PROCESS: Blocked in handler on main thread (main) for 65s
 *   W Watchdog: main annotated stack trace:
 *   W Watchdog:     at android.os.HwBinder.getService(Native Method)
 *   W Watchdog:     at android.hardware.health.V2_0.IHealth.getService(IHealth.java:60)
 *   W Watchdog:     at com.android.server.BatteryService.onStart(BatteryService.java:509)
 *   W Watchdog: *** GOODBYE!
 *
 * This is a different cause from the native crash of [NativeCrashPolicy] (nothing crashes here, the process is
 * killed while it waits) and from the dump of the ANR handler ([DumpDeathPolicy], which ends with status 1).
 * The line of the Watchdog names the place the main thread was stuck in, which is the thing worth telling.
 *
 * The wording of the line differs between the versions: Android 13 writes "Blocked in handler on main thread (main)"
 * without the time, Android 15 and later write it with "for 65s" behind it, and some versions write "null" when the
 * Watchdog could not name the place. All of them are accepted.
 */
object WatchdogDeathPolicy {
    /**
     * The beginning of the line the Watchdog writes before it kills the system. It is the same mark
     * [WatchdogPatch] looks for in the dex of the Watchdog; it is written out here so that this policy does
     * not depend on the patch that rewrites it.
     */
    const val KILL_MARK = "*** WATCHDOG KILLING SYSTEM PROCESS"

    /** The line the Watchdog writes when it gives up on the system. */
    const val GOODBYE = "*** GOODBYE!"

    /**
     * A frame of the annotated stack trace of the main thread. The line of the guest log carries the tag of the
     * Watchdog in front of it ("W Watchdog:     at android.os.HwBinder.getService(Native Method)"), so the frame
     * is looked for behind it and not at the beginning of the line.
     */
    private val FRAME = Regex("""(?:^|\s)at ([A-Za-z0-9_.$<>]+\([^)]*\))\s*$""")

    private val KILL_LINE = Regex(
        """\*\*\* WATCHDOG KILLING SYSTEM PROCESS: ?(.*)""",
    )

    /** How far into the log the stack trace of the main thread is looked for. */
    private const val WINDOW = 4_000

    /** What the Watchdog said when it killed the system, or null when the log does not show that. */
    fun reason(log: String): String? {
        val m = KILL_LINE.findAll(log).lastOrNull() ?: return null
        val said = m.groupValues[1].trim()
        // some versions write "null" behind the mark when they could not name the place
        if (said.isEmpty() || said == "null") return null
        return said
    }

    /** Whether the log shows the Watchdog killing the system. */
    fun killed(log: String): Boolean = KILL_LINE.containsMatchIn(log)

    /** Where the last kill of the Watchdog stands in the log, or -1 when the log has none. */
    fun killAt(log: String): Int = KILL_LINE.findAll(log).lastOrNull()?.range?.first ?: -1

    /**
     * The frames of the annotated stack trace of the main thread, the topmost first (the place it was stuck in).
     * The list is empty when the log has no trace.
     */
    fun mainThreadFrames(log: String): List<String> {
        // the trace of the last kill: a log of several runs holds the trace of every one of them
        val kill = killAt(log)
        val at = if (kill < 0) log.indexOf("main annotated stack trace")
        else log.indexOf("main annotated stack trace", kill)
        if (at < 0) return emptyList()
        val end = log.indexOf(GOODBYE, at).let { if (it < 0) log.length else it }
        val block = log.substring(at, minOf(end, at + WINDOW))
        val out = ArrayList<String>()
        for (line in block.lines()) {
            val m = FRAME.find(line.trim()) ?: continue
            out.add(m.groupValues[1])
            if (out.size >= 8) break
        }
        return out
    }

    /**
     * The text for a zygote that exited with 137 because the Watchdog killed system_server, or null when the log
     * does not show that. The message names the place the main thread was stuck in, because that is what the
     * guest has to answer faster.
     */
    fun message(log: String): String? {
        if (!killed(log)) return null
        val said = reason(log)
        val frames = mainThreadFrames(log)
        val where = if (frames.isEmpty()) "" else
            ". The main thread was stuck in ${frames.first().substringBefore('(')}" +
                (if (frames.size > 1) ", called from ${frames[1].substringBefore('(')}" else "")
        val text = StringBuilder()
        text.append("Android's own Watchdog killed system_server")
        if (said != null) text.append(" ($said)")
        text.append(", so the zygote killed itself afterwards and the exit code 137 is the end of that chain ")
        text.append("and not the cause")
        text.append(where)
        text.append(". The guest was too slow to answer the Watchdog; see the \"Watchdog\" lines of the guest log")
        if (!frames.isEmpty()) {
            text.append(". The setting that stops the Watchdog from killing the system (\"disable watchdog\") is in ")
            text.append("the machine's settings, and it applies to the Android 14 and later firmwares")
        }
        return text.toString()
    }
}
