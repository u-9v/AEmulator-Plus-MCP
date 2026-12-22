package app.aemu.core

import android.net.LocalSocket
import android.system.Os
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.atomic.AtomicLong

/**
 * Added for AEmulator Plus (2026-12-19). Stand-in for Huawei's oeminfo_nvm_server (/vendor/bin/oeminfo_nvm_server, init service
 * "oeminfo_nvm", socket /dev/socket/oeminfo_nvm).
 *
 * The firmware's server aborts at start under the translator (exit 134, "oeminfo_nvm exited, code 134") and drives an NV / oeminfo
 * partition that is not here. Every client then fails ("OEMINFO_NVM_CLIENT: OinvConnectServer, connect fail"), among them the
 * factory-data HAL (vendor.huawei.hardware.hwfactoryinterface@1.1, which libbtaddrjni.so asks for the Bluetooth address: it reads
 * the NV item "MACBT" and, failing that, oeminfo item 51). An empty address makes EMUI's needSkipSetupPhase() take the phone for a
 * production-line unit and switch the setup wizard off (see the note this replaces in InitPlan.NEVER_START).
 *
 * The protocol is that of libnvme.so / liboeminfo.so (Oinv* functions, read from their code):
 *
 *  client -> server, 20 bytes (little endian):  u32 code, u32 idx, u32 len, char name[8]
 *      code 1 oeminfo write (idx = item, len)      code 5 oeminfo erase (idx)
 *      code 2 oeminfo read  (idx = item, len)      code 6 NV read  (idx, name, len)
 *      code 4 oeminfo get_info (idx)               code 7 NV write (idx, name, len)
 *                                                  code 8 NV erase (idx, name)
 *  after a write (1, 7) the client sends 260 bytes: u32 3, char path[256], the path of a file in /dev/oinv holding the data
 *  server -> client, one 260 byte message (the client recv()s it with MSG_WAITALL): u32 status, char path[256]
 *      status 1 ok, 2 fail, 3 data (path of a file in /dev/oinv; the client reads it and unlinks it), 4 no data, 5 unsupported
 *
 * Items are kept in memory and in <image>/oeminfo_nvm.store. "MACBT" (12 hex digits, upper case) and oeminfo item 51 (the six raw
 * bytes) answer with the Bluetooth address of the VM (derived from the image id unless one is given) until a client writes another one.
 */
class OeminfoNvmStub(
    private val paths: VmPaths,
    private val log: (String) -> Unit,
    /** the Bluetooth address of the emulated phone ("AA:BB:CC:DD:EE:FF"); "" (or anything that is not an address) gives one derived from the image id */
    private val btAddress: () -> String,
) {
    private val server = UnixServer(paths.socket(SOCKET), SOCKET) { c -> serveOne(c) }
    private val dataDir = File(paths.root, "dev/oinv")
    private val store = File(paths.dir, "oeminfo_nvm.store")
    private val nv = HashMap<String, ByteArray>()
    private val oem = HashMap<Int, ByteArray>()
    private val seq = AtomicLong()
    private val traced = AtomicLong()
    @Volatile var serving = false
        private set

    fun serve() {
        load()
        runCatching {
            dataDir.mkdirs()
            dataDir.listFiles()?.forEach { it.delete() }
            Os.chmod(dataDir.absolutePath, "777".toInt(8))
        }
        serving = server.start(log)
        if (serving) log("oeminfo_nvm: stand-in server up (Bluetooth address ${mac12()})")
    }

    fun stop() { serving = false; server.stop() }

    /** the Bluetooth address as 12 upper-case hex digits */
    fun mac12(): String = macBytes().joinToString("") { "%02X".format(it.toInt() and 0xff) }

    private fun macBytes(): ByteArray {
        val parts = btAddress().trim().split(':')
        val ok = parts.size == 6 && parts.all { it.length == 2 && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } }
        val b = if (ok) ByteArray(6) { parts[it].toInt(16).toByte() } else ByteArray(6)
        // the placeholder every app gets from Android 6 on (and no address at all) is not an identity: derive one from the image id
        if (!ok || b.all { it == 0.toByte() } || (b[0] == 2.toByte() && b.drop(1).all { it == 0.toByte() })) {
            val h = MessageDigest.getInstance("SHA-1").digest(("aemu-bt:" + paths.id).toByteArray())
            for (i in 0 until 6) b[i] = h[i]
            b[0] = ((b[0].toInt() and 0xfe) or 0x02).toByte()   // unicast, locally administered
        }
        return b
    }

    private fun serveOne(c: LocalSocket) {
        val ins = c.inputStream
        val out = c.outputStream
        val cmd = ByteArray(CMD_LEN)
        while (true) {
            if (!readFully(ins, cmd)) return
            val bb = ByteBuffer.wrap(cmd).order(ByteOrder.LITTLE_ENDIAN)
            val code = bb.int; val idx = bb.int; val len = bb.int
            val name = String(cmd, 12, 8, Charsets.ISO_8859_1).substringBefore('\u0000')
            val reply: ByteArray = try {
                handle(c, code, idx, len, name, ins)
            } catch (e: Throwable) {
                log("oeminfo_nvm: command $code ($name/$idx) failed: $e")
                status(FAIL)
            }
            if (traced.incrementAndGet() <= TRACE_LIMIT) {
                log("oeminfo_nvm: cmd $code idx=$idx len=$len name='$name' -> status ${ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN).int}")
            }
            out.write(reply)
            out.flush()
        }
    }

    private fun handle(c: LocalSocket, code: Int, idx: Int, len: Int, name: String, ins: InputStream): ByteArray = when (code) {
        NV_READ -> {
            val v = nvGet(name)
            if (v == null) status(FAIL) else data(if (len in 1 until v.size) v.copyOf(len) else v, name)
        }
        OEM_READ -> {
            val v = oemGet(idx)
            if (v == null) status(NO_DATA) else data(if (len in 1 until v.size) v.copyOf(len) else v, "oem$idx")
        }
        OEM_INFO -> {
            val v = oemGet(idx)
            if (v == null) status(NO_DATA) else data(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(v.size).putInt(0).array(), "info$idx")
        }
        NV_WRITE, OEM_WRITE -> {
            val body = receiveData(c, ins)
            if (body == null) status(FAIL) else {
                val v = if (len in 1 until body.size) body.copyOf(len) else body
                synchronized(this) { if (code == NV_WRITE) nv[name] = v else oem[idx] = v; save() }
                log("oeminfo_nvm: ${if (code == NV_WRITE) "NV $name" else "oeminfo $idx"} written (${v.size} bytes)")
                status(OK)
            }
        }
        NV_ERASE -> { synchronized(this) { nv.remove(name); save() }; status(OK) }
        OEM_ERASE -> { synchronized(this) { oem.remove(idx); save() }; status(OK) }
        else -> { log("oeminfo_nvm: unsupported command $code"); status(UNSUPPORTED) }
    }

    private fun nvGet(name: String): ByteArray? = synchronized(this) { nv[name] } ?: when (name) {
        "MACBT" -> mac12().toByteArray(Charsets.US_ASCII)
        else -> null
    }

    private fun oemGet(idx: Int): ByteArray? = synchronized(this) { oem[idx] } ?: when (idx) {
        OEM_BTMAC -> macBytes()
        else -> null
    }

    /** the data message of a write: u32 3 and the path of the file the client wrote; the file goes once read */
    private fun receiveData(c: LocalSocket, ins: InputStream): ByteArray? {
        val m = ByteArray(MSG_LEN)
        // a client that does not send the path message must not leave this thread (and itself, waiting for the reply) hanging for ever
        val ok = try { c.soTimeout = DATA_WAIT_MS; readFully(ins, m) } finally { runCatching { c.soTimeout = 0 } }
        if (!ok) { log("oeminfo_nvm: write without a data message, answered fail"); return null }
        val guest = String(m, 4, MSG_LEN - 4, Charsets.ISO_8859_1).substringBefore('\u0000')
        if (!guest.startsWith("/dev/oinv/") || "/../" in guest || guest.contains("..")) return null
        val f = File(paths.root, guest.removePrefix("/"))
        return runCatching { f.readBytes().also { f.delete() } }.getOrNull()
    }

    /**
     * A data answer is two messages: the data message, then a status OK. Read from liboeminfo.so (rmt_oeminfo_read, rmt_oeminfo_get_info)
     * and libnvme.so (hweiOperaNVWR): the client calls OinvRecvReturn(fd, buf, len) (260-byte message, MSG_WAITALL; status 3 = open the
     * file named in it, which must be /dev/oinv/..., at most [len] bytes, copy, unlink it; returns len) and then OinvRecvReturn(fd, 0, 0)
     * once more for the final code (status 1 = 0, 2 = -1, 4 = -2, 5 = -3). Without that second message the client sits in recv() for
     * good: the factory-data HAL never answered system_server and the boot stopped in the package scan (aemu.log 00:44:56, cmd 4 idx=51).
     * A write is one status only (OinvSendCmd, OinvSendData, one OinvRecvReturn).
     */
    private fun data(bytes: ByteArray, tag: String): ByteArray {
        val n = seq.incrementAndGet()
        val fname = "r${System.nanoTime()}.$n.${tag.filter { it.isLetterOrDigit() }.take(8)}"
        val f = File(dataDir, fname)
        dataDir.mkdirs()
        f.writeBytes(bytes)
        runCatching { Os.chmod(f.absolutePath, "666".toInt(8)) }
        return message(DATA, "/dev/oinv/$fname") + status(OK)
    }

    private fun status(s: Int) = message(s, "")

    private fun message(s: Int, path: String): ByteArray {
        val m = ByteArray(MSG_LEN)
        ByteBuffer.wrap(m).order(ByteOrder.LITTLE_ENDIAN).putInt(s)
        val p = path.toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(p, 0, m, 4, minOf(p.size, MSG_LEN - 5))
        return m
    }

    private fun readFully(ins: InputStream, b: ByteArray): Boolean {
        var o = 0
        while (o < b.size) {
            val n = try { ins.read(b, o, b.size - o) } catch (e: Exception) { -1 }
            if (n <= 0) return false
            o += n
        }
        return true
    }

    @Synchronized
    private fun load() {
        nv.clear(); oem.clear()
        runCatching {
            if (!store.isFile) return
            val p = Properties().also { pr -> store.inputStream().use { pr.load(it) } }
            for (k in p.stringPropertyNames()) {
                val v = unhex(p.getProperty(k))
                if (k.startsWith("nv.")) nv[k.substring(3)] = v else if (k.startsWith("oem.")) k.substring(4).toIntOrNull()?.let { oem[it] = v }
            }
        }
    }

    @Synchronized
    private fun save() {
        runCatching {
            val p = Properties()
            nv.forEach { (k, v) -> p.setProperty("nv.$k", hex(v)) }
            oem.forEach { (k, v) -> p.setProperty("oem.$k", hex(v)) }
            store.outputStream().use { p.store(it, "oeminfo_nvm stand-in") }
        }
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    companion object {
        const val SOCKET = "oeminfo_nvm"
        private const val CMD_LEN = 20
        private const val MSG_LEN = 260
        private const val MAX = 1 shl 20
        private const val DATA_WAIT_MS = 3000
        private const val TRACE_LIMIT = 200
        private const val OEM_WRITE = 1
        private const val OEM_READ = 2
        private const val OEM_INFO = 4
        private const val OEM_ERASE = 5
        private const val NV_READ = 6
        private const val NV_WRITE = 7
        private const val NV_ERASE = 8
        private const val OK = 1
        private const val FAIL = 2
        private const val DATA = 3
        private const val NO_DATA = 4
        private const val UNSUPPORTED = 5
        /** oeminfo item that holds the Bluetooth address (six raw bytes; libbtaddrjni.so falls back to it with type 51) */
        private const val OEM_BTMAC = 51

        /** the firmware's server program */
        fun isServerProgram(argv0: String) = argv0.substringAfterLast('/') == "oeminfo_nvm_server"
    }
}
