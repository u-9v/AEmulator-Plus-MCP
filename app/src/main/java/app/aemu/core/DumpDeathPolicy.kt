package app.aemu.core

/**
 * Added for AEmulator Plus (2026-12-14). system_server that ends with exit code 1 while the ANR handler is dumping it.
 *
 * An Android 8.1 Samsung firmware (SM-G610M, native arm64 engine, 32-bit firmware under qemu-arm) logged, in this order:
 *   libdebuggerd_client: started dumping process <pid>         (system_server dumping itself: ANR / watchdog)
 *   libbacktrace: ... Timed out waiting for signal handler to get ucontext data
 *   libc: attempted to use currently-in-use fallback allocator
 *   libc: recursed signal handler call, exiting
 *   Zygote: Process <pid> exited cleanly (1)
 * and zygote killed itself with SIGKILL, so the host only saw "zygote exited (code 137)". The process ended by itself
 * (status 1), not by a signal from outside, which rules out the watchdog's kill and the phone's own killers.
 * The reading of the mechanism (a second debuggerd request re-enters bionic's signal handler while the first one is still
 * waiting out libbacktrace's timeouts) comes from the log only; libaemuxattr.so now fails libbacktrace's thread signal at
 * once, which is what keeps those timeouts from piling up.
 */
object DumpDeathPolicy {
    const val RECURSED = "recursed signal handler call, exiting"
    private val DUMPING = Regex("""started dumping process (\d+)""")
    private val EXITED = Regex("""Process (\d+) exited cleanly \((\d+)\)""")

    /** The pid that was being dumped and then ended with status 1, or null when the log does not show that chain. */
    fun pid(log: String): Int? {
        if (!log.contains(RECURSED)) return null
        val dumped = DUMPING.findAll(log).mapNotNull { it.groupValues[1].toIntOrNull() }.toSet()
        if (dumped.isEmpty()) return null
        return EXITED.findAll(log).mapNotNull { m ->
            val p = m.groupValues[1].toIntOrNull()
            if (p != null && m.groupValues[2] == "1" && p in dumped) p else null
        }.lastOrNull()
    }

    fun died(log: String): Boolean = pid(log) != null

    fun message(pid: Int): String =
        "system_server (pid $pid) ended itself with exit code 1 while the ANR handler was dumping it (\"$RECURSED\"); " +
            "zygote exited with 137 as a result. The guest was too slow to answer: system_server's main thread was blocked " +
            "(see \"ANR in system\" in the guest log) and the thread dump of the process timed out. " +
            "The stack-trace signal of libbacktrace is failed at once by libaemuxattr.so since 2026-12-14; if this comes back, " +
            "see what the main thread of system_server waits for"
}
