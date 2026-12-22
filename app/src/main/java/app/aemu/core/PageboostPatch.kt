/* AEmulator Plus addition, 2026-12-19. GPL-3.0; see LICENSE. */
package app.aemu.core

import java.io.File

/**
 * Samsung firmware on Android 10+ (Galaxy S20 SM-G981N, One UI 2.0, QP1A.190711.020): shortly after boot completes,
 * Samsung's Pageboost handler thread throws an uncaught exception in system_server and takes zygote down (exit 137)
 * in a loop:
 *
 *   E AndroidRuntime: !@*** FATAL EXCEPTION IN SYSTEM PROCESS: Pageboost
 *   java.lang.ArrayIndexOutOfBoundsException: length=0; index=0
 *       at com.android.server.am.Pageboost.getFileMapFromCmd(Pageboost.java:397)
 *       at com.android.server.am.Pageboost.DelayedInitPageboost(Pageboost.java:436)
 *       at com.android.server.am.Pageboost.access$3100(Pageboost.java:122)
 *       at com.android.server.am.Pageboost$PageboostHandler.handleMessage(Pageboost.java:3303)
 *
 * Skipping `DelayedInitPageboost` alone leaves Pageboost's database uninitialized, so the next message on the same
 * handler thread crashes with a NullPointerException instead:
 *
 *   E AndroidRuntime: !@*** FATAL EXCEPTION IN SYSTEM PROCESS: Pageboost
 *   java.lang.NullPointerException: Attempt to invoke virtual method 'android.database.Cursor
 *       android.database.sqlite.SQLiteDatabase.query(...)' on a null object reference
 *       at com.android.server.am.Pageboost$PageboostAppDBHelper.RestoreAppLRU(Pageboost.java:4118)
 *       at com.android.server.am.Pageboost.realUpdatePackages(Pageboost.java:4713)
 *       at com.android.server.am.Pageboost.access$4000(Pageboost.java:122)
 *       at com.android.server.am.Pageboost$PageboostHandler.handleMessage(Pageboost.java:3487)
 *
 * Property overrides (`ro.config.pageboost.*` / `sys.config.*`) do not stop this firmware's Pageboost from running.
 *
 * Both `Pageboost.DelayedInitPageboost()` and `Pageboost$PageboostHandler.handleMessage(Message)` (both void) have
 * their first instruction overwritten with `return-void` (`0e 00`, with any remaining code units of a wider first
 * instruction turned into nops). Only Samsung's background app-prefetch handler thread is silenced; nothing else in
 * system_server waits on it.
 *
 * Only the dex inside `services.jar` is edited (same zip rewrite and header fix-up as [WatchdogPatch]). No Android
 * classes here, so it runs on a plain JVM.
 */
object PageboostPatch {
    const val CLASS_DESC = "Lcom/android/server/am/Pageboost;"
    const val METHOD = "DelayedInitPageboost"
    /** Method name seen in the crash stack; guards against patching an unrelated implementation. */
    const val MARK = "getFileMapFromCmd"

    const val HANDLER_CLASS_DESC = "Lcom/android/server/am/Pageboost\$PageboostHandler;"
    const val HANDLER_METHOD = "handleMessage"

    /** Jars of system/framework that may carry the class. */
    val JAR_NAMES = listOf("services.jar")

    private const val RETURN_VOID: Byte = 0x0e

    private fun isDex(d: ByteArray) = (d.size >= 112) &&
        (d[0] == 'd'.code.toByte()) && (d[1] == 'e'.code.toByte()) &&
        (d[2] == 'x'.code.toByte()) && (d[3] == '\n'.code.toByte())

    private fun patchOne(d: ByteArray, cls: String, method: String, mark: String?): WatchdogPatch.Result {
        if (!isDex(d)) return WatchdogPatch.Result(WatchdogPatch.Outcome.ABSENT, "not a dex")
        var x: DexTools.Dex? = null
        var found: List<Int>? = null
        for ((headerOff, _) in DexTools.containerSlices(d)) {
            val cur = try { DexTools.Dex(d, headerOff) } catch (e: RuntimeException) {
                return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "unreadable header: ${e.message}")
            }
            val codes = try { DexTools.methodCode(cur, method, cls, voidOnly = true) } catch (e: RuntimeException) {
                return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "unreadable class data: ${e.message}")
            }
            if (codes != null) { x = cur; found = codes; break }
        }
        val dex = x ?: return WatchdogPatch.Result(WatchdogPatch.Outcome.ABSENT)
        val codes = found!!
        if (codes.isEmpty()) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "no void $method() with code in $cls")
        if (codes.size != 1) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "${codes.size} methods called $method in $cls")
        if (mark != null) {
            val marked = try { DexTools.stringsStartingWith(dex, mark).isNotEmpty() } catch (e: RuntimeException) {
                return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "unreadable string table: ${e.message}")
            }
            if (!marked) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "the dex has no \"$mark\" name")
        }
        val code = codes[0]
        val insnsSize = DexTools.u4(d, code + 12)
        val start = code + 16
        if (insnsSize <= 0 || start + 2L * insnsSize > d.size) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "code item out of range")
        if (d[start] == RETURN_VOID && d[start + 1] == 0.toByte()) return WatchdogPatch.Result(WatchdogPatch.Outcome.ALREADY)
        val len = DexTools.insnLength(d[start].toInt() and 0xff)
        if (len > insnsSize) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "first instruction runs past the code item")
        d[start] = RETURN_VOID; d[start + 1] = 0
        for (k in 2 until 2 * len) d[start + k] = 0
        DexTools.fixHeader(d)
        return WatchdogPatch.Result(WatchdogPatch.Outcome.PATCHED)
    }

    /** Patches [d] (a plain dex) in place; the outcomes are those of [WatchdogPatch]. */
    fun patchDex(d: ByteArray): WatchdogPatch.Result {
        val rs = listOf(
            patchOne(d, CLASS_DESC, METHOD, MARK),
            patchOne(d, HANDLER_CLASS_DESC, HANDLER_METHOD, mark = null),
        )
        for (o in listOf(WatchdogPatch.Outcome.PATCHED, WatchdogPatch.Outcome.ALREADY, WatchdogPatch.Outcome.UNEXPECTED)) {
            rs.firstOrNull { it.outcome == o }?.let { return it }
        }
        return rs[0]
    }

    /** Patches every classes*.dex of [jar] that has the class; rewrites the jar only when something changed. */
    fun patchJar(jar: File, backup: File?): WatchdogPatch.Result =
        WatchdogPatch.patchJar(jar, backup) { patchDex(it) }
}
