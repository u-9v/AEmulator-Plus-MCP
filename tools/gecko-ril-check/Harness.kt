/* Added for AEmulator Plus, 2026-12-16. GPL-3.0; see LICENSE. */
import app.aemu.core.*
import java.io.*

/** args: key=value build.prop pairs for the quirks; stdin/stdout carry the RIL frames, fd 3 carries host commands */
fun main(args: Array<String>) {
    val quirks = GeckoQuirks.fromProps(args.filter { it.contains('=') }.associate { it.substringBefore('=') to it.substringAfter('=') })
    val id = GeckoModem.Identity("358240051111110", "3582400511111101", "AEMU-1.0", "310260012345678", "8900000000000000004F",
        "310", "260", "AEmulator", "+15551234567")
    val modem = GeckoModem(id, quirks, { System.err.println("[modem] $it") })
    modem.onSmsSent = { to, text -> System.err.println("[sent] $to|$text") }
    Thread {
        BufferedReader(InputStreamReader(FileInputStream(args.first { it.startsWith("ctl=") }.substring(4)))).forEachLine { l ->
            val cmd = l.substringBefore(' '); val arg = l.substringAfter(' ', "")
            val r: Any = when (cmd) {
                "ring" -> modem.ring(arg)
                "hangup" -> modem.remoteHangUp()
                "sms" -> modem.deliverSms(arg.substringBefore('|'), arg.substringAfter('|'))
                "sim" -> { modem.setSimState(GeckoModem.SimState.valueOf(arg)); true }
                "signal" -> { modem.setSignal(arg.toInt()); true }
                "tech" -> { modem.setTechnology(arg.toInt()); true }
                else -> "?"
            }
            System.err.println("[ctl] $l -> $r")
        }
    }.apply { isDaemon = true; start() }
    val out = BufferedOutputStream(FileOutputStream(FileDescriptor.out), 1 shl 14)
    modem.serve(System.`in`, object : OutputStream() {
        override fun write(b: Int) = out.write(b)
        override fun write(b: ByteArray, o: Int, l: Int) = out.write(b, o, l)
        override fun flush() = out.flush()
    })
    modem.shutdown()
}
