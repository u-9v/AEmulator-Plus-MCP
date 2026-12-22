package app.aemu.core

import java.io.OutputStream
import kotlin.concurrent.thread

/**
 * Integrated `adb shell`: one persistent guest /system/bin/sh (under qemu) with stdout+stderr merged,
 * so `cd`, variables and background jobs live across commands. No pty, hence no line editing/job control.
 */
class GuestShell(private val vm: GuestVm, private val onOutput: (String) -> Unit) {
    @Volatile private var proc: Process? = null
    private var stdin: OutputStream? = null

    val alive: Boolean get() = proc?.isAlive == true

    /**
     * Fixed for AEmulator Plus (2026-12-19): this shell was always started with the identity of uid 2000 (shell), while `adb shell` over the
     * network (AdbServer) has been root since 2026-12-18, so `whoami` in the integrated shell printed "shell" and the two disagreed.
     * Both follow AdbServer.rootShell now (root by default; `adb unroot` / `adb root` switch it). A running session keeps the identity
     * it was started with, so it is restarted when the setting changed.
     */
    private var startedRoot = true

    @Synchronized fun start(): Boolean {
        val r = vm.guestRunner
        val pb = ProcessBuilder(r.cmdline(listOf("/system/bin/sh"))).directory(vm.paths.bin).redirectErrorStream(true)
        val p: Process

        if (!vm.adbAvailable) return false
        if (alive) return true
        if (!r.qemu.canExecute()) { onOutput("[no qemu]\n"); return false }
        pb.environment().clear()
        startedRoot = vm.adb.rootShell
        pb.environment().putAll(r.shellEnv(root = startedRoot))
        pb.environment()["PATH"] = GuestRunner.shellPath(pb.environment()["PATH"])
        p = runCatching { pb.start() }.getOrElse { onOutput("[${it.message}]\n"); return false }
        proc = p; stdin = p.outputStream
        thread(name = "guest-shell-out", isDaemon = true) {
            runCatching {
                val buf = ByteArray(8192)
                val i = p.inputStream
                while (true) {
                    val n = i.read(buf); if (n < 0) break
                    onOutput(String(buf, 0, n, Charsets.UTF_8))
                }
            }
            if (proc === p) onOutput("\n[shell exited]\n")
        }
        send("cd /data/local/tmp")
        GuestRunner.scriptFns(vm.paths.root).let { if (it.isNotEmpty()) send(it) }
        return true
    }

    /** one command line; the shell is (re)started on demand */
    fun send(line: String) {
        if (alive && startedRoot != vm.adb.rootShell) close()
        if (!start()) return
        runCatching { stdin?.let { it.write((line + "\n").toByteArray()); it.flush() } }
    }

    /** no pty to deliver ^C to, so the session is killed and a fresh one started */
    @Synchronized fun interrupt() {
        val p = proc; proc = null
        runCatching { p?.destroyForcibly() }
        onOutput("^C\n")
        start()
    }

    @Synchronized fun close() {
        val p = proc; proc = null
        runCatching { p?.destroyForcibly() }
    }
}
