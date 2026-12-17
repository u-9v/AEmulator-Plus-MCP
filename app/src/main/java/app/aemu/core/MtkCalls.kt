/* AEmulator Plus. GPL-3.0; see LICENSE. */
package app.aemu.core

import java.io.File
import java.util.zip.ZipFile

/**
 * MediaTek 4.x call signalling. Its GsmCallTracker ignores UNSOL_RESPONSE_CALL_STATE_CHANGED: an incoming call starts with
 * an indication the phone app approves (SET_CALL_INDICATION), and every later step of a call, incoming or dialed, is a
 * "call progress info" message. Numbers and layouts were read from a vivo X5L (MT6592, 4.4.2) telephony-common.jar and agree with the MediaTekRIL.java
 * that CyanogenMod-based ports use for MT65xx blobs. Later MediaTek generations number these messages differently.
 * No Android classes here.
 */
object MtkCalls {
    const val UNSOL_CALL_PROGRESS_INFO = 3004
    const val UNSOL_INCOMING_CALL_INDICATION = 3014
    const val REQUEST_SET_CALL_INDICATION = 2036
    /** hangupAll, forceReleaseCall, hangupAllEx */
    val HANGUPS = setOf(2000, 2035, 2050)

    const val SETUP = 0
    const val ALERTING = 2
    const val CONNECTED = 6
    const val DIALING = 130
    const val DISCONNECTED = 133

    private const val CALL_ID = "1"

    private fun toa(number: String) = if (number.startsWith("+")) "145" else "129"

    /** call id, number, type of address, call mode (0 = voice), sequence number */
    fun indication(number: String, seq: Int): Array<String> = arrayOf(CALL_ID, number, toa(number), "0", seq.toString())

    /** call id, message type, two unused, direction (0 = dialed here), call mode, number, type of address, "pau" */
    fun progress(type: Int, number: String, outgoing: Boolean): Array<String> =
        arrayOf(CALL_ID, type.toString(), "", "", if (outgoing) "0" else "1", "0", number, toa(number), "")

    /** True when the firmware's telephony has these two messages; its dex is in the jar, or in the .odex beside it. */
    fun speaks(framework: File): Boolean {
        fun has(bytes: ByteArray) = bytes.toString(Charsets.ISO_8859_1).let {
            "RIL_REQUEST_SET_CALL_INDICATION" in it && "UNSOL_CALL_PROGRESS_INFO" in it
        }
        val inJar = runCatching {
            ZipFile(File(framework, "telephony-common.jar")).use { zip ->
                has(zip.getInputStream(zip.getEntry("classes.dex")).use { it.readBytes() })
            }
        }.getOrDefault(false)
        return inJar || runCatching { has(File(framework, "telephony-common.odex").readBytes()) }.getOrDefault(false)
    }
}
