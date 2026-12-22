package app.aemu.core

/**
 * Added for AEmulator Plus (2026-12-17). A native crash of a guest process that ends the boot.
 *
 * The guest's zygote kills itself with SIGKILL as soon as system_server is gone, so the exit code 137 that the
 * host sees is only the end of a chain. The host used to report it as "SIGKILL (cause not established)", which
 * hides the real cause. The guest log says much more:
 *
 *   F aemu_crash: *** SIGSEGV pid 8079 tid 8079 addr 0x00000000
 *   F aemu_crash: thread system_server
 *   F aemu_crash: pc 0x46e3b022 /system/lib/libnativecheck-jni.so+0x00001022
 *   I Zygote: Process 8079 exited due to signal (11)
 *   I Zygote: Exit zygote because system server (8079) has terminated
 *
 * That is a native crash of the guest's own code (a fault address, a thread and a library), not an out-of-memory
 * kill, and the policy turns it into that text. It is used for the zygote's exit code 137 (see [GuestVm]).
 *
 * The log is read in the form the guest writes it: one record per line, the tag in front of the message
 * ("F aemu_crash: ..." in the exported log, the same bytes in dev/log/main). The parser does not depend on the
 * framing, only on the text of the records.
 */
object NativeCrashPolicy {
    /** One crash record of the guest's crash report. */
    data class Crash(
        /** "SIGSEGV", "SIGABRT", ... */
        val signal: String,
        val pid: Int,
        val tid: Int,
        /** the address the process faulted at */
        val addr: Long,
        /** the name of the thread that crashed ("system_server") */
        val thread: String,
        /** the program counter ("0x46e3b022") */
        val pc: String,
        /** the module and the offset in it ("/system/lib/libnativecheck-jni.so+0x00001022") */
        val module: String,
        /** where the record stands in the log, so that the runs of a log with several of them can be told apart */
        val at: Int = 0,
    ) {
        /** the file the crash happened in ("libnativecheck-jni.so") */
        val moduleName: String get() = module.substringBefore('+').substringAfterLast('/')

        /** the offset in the module ("0x00001022") */
        val offset: String get() = module.substringAfter('+', "")
    }

    private val HEADER = Regex("""\*\*\* (SIG[A-Z]+) pid (\d+) tid (\d+) addr (0x[0-9a-fA-F]+)""")
    private val THREAD = Regex("""\bthread ([A-Za-z0-9_]+)""")
    private val PC = Regex("""\bpc (0x[0-9a-fA-F]+) (\S+)""")

    /**
     * The line the zygote writes when a process of it dies of a signal. The wording changed with the versions:
     * Android 6.0 writes "Process 8079 exited due to signal (11)", Android 14 and later
     * "Process 16554 exited due to signal 9 (Killed)" (the number without the brackets, the name of the signal
     * behind it). Both are accepted.
     */
    private val ZYGOTE_SIGNAL =
        Regex("""Process (\d+) exited due to signal \((\d+)\)|Process (\d+) exited due to signal (\d+)""")

    /**
     * The line the zygote writes when system_server is gone. Android 6.0 writes
     * "Exit zygote because system server (8079) has terminated", Android 14 and later
     * "Exit zygote because system server (pid 16554) has terminated".
     */
    private val ZYGOTE_SYSTEM_SERVER =
        Regex("""Exit zygote because system server \((?:pid )?(\d+)\) has terminated""")

    /** How far into the crash report the thread and the program counter are looked for. */
    private const val WINDOW = 600

    /** Every native crash the log shows, in the order the records stand. */
    fun crashes(log: String): List<Crash> {
        val out = ArrayList<Crash>()
        val all = HEADER.findAll(log).toList()
        for ((i, m) in all.withIndex()) {
            val end = if (i + 1 < all.size) all[i + 1].range.first else log.length
            val block = log.substring(m.range.last + 1, minOf(end, m.range.last + 1 + WINDOW))
            val thread = THREAD.find(block)?.groupValues?.get(1).orEmpty()
            val pc = PC.find(block)
            out.add(
                Crash(
                    signal = m.groupValues[1],
                    pid = m.groupValues[2].toIntOrNull() ?: 0,
                    tid = m.groupValues[3].toIntOrNull() ?: 0,
                    addr = m.groupValues[4].removePrefix("0x").toLongOrNull(16) ?: 0L,
                    thread = thread,
                    pc = pc?.groupValues?.get(1).orEmpty(),
                    module = pc?.groupValues?.get(2).orEmpty(),
                    at = m.range.first,
                )
            )
        }
        return out
    }

    /**
     * The process whose death Zygote reported and the signal it died of, or null when the log does not say.
     *
     * The zygote writes a line for every process of it that dies of a signal, so the line of the signal is
     * looked for with the pid of the system server: otherwise the signal of an app that crashed earlier would
     * be taken for the signal of the system server.
     *
     * The last of the lines is taken: a log of several runs of the machine holds the line of every run of it,
     * and the one the host reports is the last one.
     */
    fun zygoteVictim(log: String): Pair<Int, Int>? {
        val pid = ZYGOTE_SYSTEM_SERVER.findAll(log).lastOrNull()?.groupValues?.get(1)?.toIntOrNull() ?: return null
        var found: Pair<Int, Int>? = null
        for (m in ZYGOTE_SIGNAL.findAll(log)) {
            val p = m.groupValues[1].toIntOrNull() ?: m.groupValues[3].toIntOrNull() ?: continue
            if (p != pid) continue
            // the two wordings of the line have their number in a different group
            val sig = m.groupValues[2].toIntOrNull() ?: m.groupValues[4].toIntOrNull() ?: continue
            found = pid to sig
        }
        return found
    }

    /**
     * The native crash that killed system_server, or null when the log shows no crash of it. The pid Zygote
     * reported is used when the log has it; otherwise a crash of the thread "system_server" is taken.
     *
     * A crash of another process is not taken for the one of the system server, so that the crash of an app
     * that died earlier is not reported as the cause of the system server's death.
     */
    fun systemServerCrash(log: String): Crash? {
        val all = crashes(log)
        val victim = zygoteVictim(log)?.first
        if (victim != null) {
            // the last crash of that process is the one of the run that ended: a log of several runs holds the
            // crashes of all of them, and the runs of the same process have different pids
            all.lastOrNull { it.pid == victim }?.let { return it }
            // the process died without a crash record of its own: then no crash is the cause of its death
            return null
        }
        return all.lastOrNull { it.thread == "system_server" }
    }

    /**
     * The text for a zygote that exited with 137, or null when the log does not show the chain. The message names
     * the crash instead of the SIGKILL that followed it.
     */
    fun message(log: String): String? {
        val victim = zygoteVictim(log) ?: return null
        val (pid, sig) = victim
        val crash = systemServerCrash(log)
        // the Watchdog killed system_server instead of it crashing: that is its own cause, with its own text
        if (crash == null) WatchdogDeathPolicy.message(log)?.let { return it }
        val where = crash?.let {
            " (thread ${it.thread}, fault address 0x%08x".format(it.addr) +
                (if (it.module.isNotEmpty()) ", ${it.module}" else "") + ")"
        } ?: ""
        val signal = crash?.signal ?: "signal $sig"
        val text = StringBuilder()
        text.append("system_server (pid $pid) died with $signal$where")
        if (MtkDrvbPolicy.failed(log) || crash?.moduleName?.contains("drv", true) == true ||
            crash?.addr == MtkDrvbPolicy.POISON) {
            text.append(". MediaTek's DRVB platform check failed on this emulator: it asks the chip something only a ")
            text.append("real MediaTek chip answers, and when it fails it poisons the heap and the registers with ")
            text.append("0x%08x".format(MtkDrvbPolicy.POISON))
            text.append(" and jumps there on purpose (the DRM plug-in logs \"This is not a MTK platform!\"). ")
        }
        text.append("zygote killed itself with SIGKILL after system_server was gone, so the exit code 137 is the end ")
        text.append("of that chain and not the cause; see the \"aemu_crash\" lines of the guest log")
        return text.toString()
    }
}
