/* AEmulator Plus addition, 2026-12-15. GPL-3.0; see LICENSE. */
package app.aemu.core

/**
 * Samsung firmware with TIMA (Galaxy S5 mini SM-G800F, Android 6.0.1, ART): the zygote "crashes" (exit code 137) a few minutes into the
 * boot and the whole system is restarted, over and over. The real fault is in system_server, which ART aborts:
 *
 *   F art: JNI DETECTED ERROR IN APPLICATION: java_array == null
 *   F art:     in call to SetPrimitiveArrayRegion
 *   F art:     from byte[] com.android.server.TimaService.timaAttestation(byte[], byte[], byte[])
 *   F art:   at com.android.server.TimaService.attestation(TimaService.java:494)
 *   F art:   at com.android.server.TimaService.startAttestationBoot(TimaService.java:960)
 *   F art:   at com.android.server.TimaService$1.onReceive(TimaService.java:2269)
 *
 * TIMA's attestation talks to a Trustonic trustlet (libtlc_tima_atn.so). There is no TrustZone here, so the native code gets no answer,
 * allocates no result array and goes on to copy into a null jbyteArray; ART's JNI check turns that into Runtime::Abort, which takes
 * system_server (and with it the zygote) down. It cannot be fixed in the native library: it is a JNI library whose JNI_OnLoad has to keep
 * working (see [OtpServicePatch], same reason).
 *
 * The edit is on the Java side: TimaService.startAttestationBoot() (void; run from the service's boot broadcast receiver) returns at once,
 * so the attestation is never attempted and the native call is never made. What is lost is TIMA's boot-time attestation of the kernel
 * and system, which has no one to report to on an emulated phone.
 *
 * Applied together with [OtpServicePatch] to the same jar (see [TreeFixer.samsungOtpGuard]). Same dex edit as there. No Android
 * classes here, so it runs on a plain JVM.
 */
object TimaServicePatch {
    const val CLASS_DESC = "Lcom/android/server/TimaService;"
    const val METHOD = "startAttestationBoot"
    /** A name only a TimaService with this attestation carries (the native method that kills system_server). */
    const val MARK = "timaAttestation"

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
}
