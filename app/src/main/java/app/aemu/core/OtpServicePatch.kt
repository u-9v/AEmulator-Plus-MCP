/* AEmulator Plus addition, 2026-12-15. GPL-3.0; see LICENSE. */
package app.aemu.core

/**
 * Samsung firmware with Knox (Galaxy S5 mini SM-G800F, Android 6.0.1, ART): system_server's main thread stops in startOtherServices
 * and the boot never reaches ActivityManagerService.systemReady (black or frozen boot logo, adb up, no home screen):
 *
 *   "main" prio=5 tid=1 Native
 *     at com.android.server.enterprise.otp.engine.handler.securedata.TlcHandler.nativeGetDbHmacData(Native method)
 *     at ...TlcHandler.getDbHmacKey(TlcHandler.java:322)
 *     at ...handler.db.DBHandler.<init>(DBHandler.java:61)
 *     at com.android.server.enterprise.otp.OTPService.handleDBUpgrade(OTPService.java:732)
 *     at com.android.server.enterprise.otp.OTPService.systemReady(OTPService.java:664)
 *     at com.android.server.enterprise.EnterpriseDeviceManagerService.systemReady(EnterpriseDeviceManagerService.java:1609)
 *     at com.android.server.SystemServer.startOtherServices(SystemServer.java:2416)
 *
 * The OTP service keeps the HMAC key of its database in a Trustonic (&lt;t-base) trustlet, so nativeGetDbHmacData (libtlcotp.so) talks to
 * mcDriverDaemon through /dev/mobicore. There is no TrustZone here: McDaemon logs "open failed ... ERROR: Could not initialize &lt;t-base!"
 * and exits with code 1, and the native call is left waiting for a secure world that does not exist. [TreeFixer.samsungTlcGuard] cannot
 * help: it neutralizes the plain TLC libraries, but libtlcotp.so is a JNI library (its JNI_OnLoad has to keep returning the JNI version,
 * or System.loadLibrary fails in TlcHandler's static initializer and takes system_server down instead), so a blanket "return 0" is not an
 * option for it.
 *
 * The edit is on the Java side instead: OTPService.systemReady() (void, called once by EnterpriseDeviceManagerService.systemReady) returns
 * at once, so the one-time-password database is never opened and the native call is never made. What is lost is the Knox enterprise
 * one-time-password feature (EDM's OTP API); nothing in a boot without a Knox container or an MDM policy uses it.
 *
 * Only the dex inside the jar is edited (same zip rewrite and header fix-up as [WatchdogPatch]). The class has to be there, to declare a
 * void systemReady() with code and to carry the name of the method that reads the database key ("handleDBUpgrade", seen in the stack
 * above), anything else is left alone. No Android classes here, so it runs on a plain JVM.
 */
object OtpServicePatch {
    const val CLASS_DESC = "Lcom/android/server/enterprise/otp/OTPService;"
    const val METHOD = "systemReady"
    /** A name only this firmware's OTPService carries (its DB upgrade step, the caller of the HMAC key read). */
    const val MARK = "handleDBUpgrade"

    /** Jars of system/framework that may carry the class (the one that has it is patched; the others are skipped untouched). */
    val JAR_NAMES = listOf("services.jar")

    private const val RETURN_VOID: Byte = 0x0e

    private fun isDex(d: ByteArray) = d.size >= 112 && d[0] == 'd'.code.toByte() && d[1] == 'e'.code.toByte() &&
        d[2] == 'x'.code.toByte() && d[3] == '\n'.code.toByte()

    /** Patches [d] (a plain dex) in place; the outcomes are those of [WatchdogPatch]. */
    fun patchDex(d: ByteArray): WatchdogPatch.Result {
        if (!isDex(d)) return WatchdogPatch.Result(WatchdogPatch.Outcome.ABSENT, "not a dex")
        val x = try { DexTools.Dex(d) } catch (e: RuntimeException) {
            return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "unreadable header: ${e.message}")
        }
        val found = try { DexTools.methodCode(x, METHOD, CLASS_DESC, voidOnly = true) } catch (e: RuntimeException) {
            return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "unreadable class data: ${e.message}")
        } ?: return WatchdogPatch.Result(WatchdogPatch.Outcome.ABSENT)
        if (found.isEmpty()) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "no void $METHOD() with code in the class")
        if (found.size != 1) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "${found.size} methods called $METHOD")
        val marked = try { DexTools.stringsStartingWith(x, MARK).isNotEmpty() } catch (e: RuntimeException) {
            return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "unreadable string table: ${e.message}")
        }
        if (!marked) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "the dex has no \"$MARK\" name")
        val code = found[0]
        val insnsSize = DexTools.u4(d, code + 12)
        val start = code + 16
        if (insnsSize <= 0 || start + 2L * insnsSize > d.size) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "code item out of range")
        if (d[start] == RETURN_VOID && d[start + 1] == 0.toByte()) return WatchdogPatch.Result(WatchdogPatch.Outcome.ALREADY)
        // the first instruction may be wider than one code unit: the units left over become nops (never leave half an instruction behind)
        val len = DexTools.insnLength(d[start].toInt() and 0xff)
        if (len > insnsSize) return WatchdogPatch.Result(WatchdogPatch.Outcome.UNEXPECTED, "first instruction runs past the code item")
        d[start] = RETURN_VOID; d[start + 1] = 0
        for (k in 2 until 2 * len) d[start + k] = 0
        DexTools.fixHeader(d)
        return WatchdogPatch.Result(WatchdogPatch.Outcome.PATCHED)
    }

    /** Patches every classes*.dex of [jar] that has the class; rewrites the jar only when something changed. */
    fun patchJar(jar: java.io.File, backup: java.io.File?): WatchdogPatch.Result =
        WatchdogPatch.patchJar(jar, backup) { patchDex(it) }

    /** Whether [jar] is exactly the stock jar [stock] with this patch applied and nothing else (true when the check cannot be made). */
    fun isStockPlusPatch(jar: java.io.File, stock: java.io.File): Boolean {
        val tmp = java.io.File(jar.parentFile, jar.name + ".aemu-chk")
        return try {
            stock.copyTo(tmp, overwrite = true)
            patchJar(tmp, null)
            TimaServicePatch.patchJar(tmp, null)      // the jar carries both patches ([TreeFixer.samsungOtpGuard])
            tmp.readBytes().contentEquals(jar.readBytes())
        } catch (e: Exception) {
            true
        } finally {
            tmp.delete()
        }
    }
}
