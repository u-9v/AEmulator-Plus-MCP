/* Added for AEmulator Plus, 2026-11-09: several VMs at once, one process per VM slot. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import android.app.Activity
import android.app.ActivityManager
import android.app.Service
import android.content.Context
import android.content.Intent
import app.aemu.ui.VmActivity
import app.aemu.ui.VmActivity1
import app.aemu.ui.VmActivity2
import app.aemu.ui.VmActivity3
import app.aemu.ui.VmOverlayActivity
import app.aemu.ui.VmOverlayActivity1
import app.aemu.ui.VmOverlayActivity2
import app.aemu.ui.VmOverlayActivity3
import dev.lk.dhd.BinderSlot
import dev.lk.dhd.BinderSlot1
import dev.lk.dhd.BinderSlot2
import dev.lk.dhd.BinderSlot3
import dev.lk.dhd.GlSlot
import dev.lk.dhd.GlSlot1
import dev.lk.dhd.GlSlot2
import dev.lk.dhd.GlSlot3
import dev.lk.dhd.Slot
import java.io.File
import java.io.RandomAccessFile

/**
 * A machine lives in a process of its own: the GL bridge, the binder daemon slots, the notification and the storage lock
 * are all per process, and a process can only be declared in the manifest, so there is a fixed number of them (slots).
 * Slot 0 is the original ":vm" process; slot N is ":vmN" with its own ":binderN" and ":glN" helper processes.
 *
 * Which slot runs which machine is kept in `files/slots/slotN.owner` (written by whoever starts the machine, read by
 * every process). A slot counts as taken while its process is alive, or for a few seconds after somebody claimed it
 * (the process is still starting).
 */
object VmSlots {
    const val COUNT = 4
    private const val CLAIM_MS = 20_000L

    /** broadcast (package-local): a machine's boot status changed; tab bars refresh right away */
    const val ACTION_STATUS_CHANGED = "app.aemu.VM_STATUS_CHANGED"

    /** Boot status of a VM shown on its tab in the switcher. */
    enum class Status {
        BOOTING,
        RUNNING,
        FAILED;

        companion object {
            fun fromVmState(state: String): Status = when (state) {
                "PREPARING", "BOOTING" -> BOOTING
                "FAILED" -> FAILED
                else -> RUNNING
            }

            fun format(id: String, status: Status): String = "$id ${status.name}"

            fun parse(raw: String?, expectedId: String): Status {
                val parts = raw?.trim()?.split(' ') ?: return RUNNING
                if (parts.size != 2 || parts[0] != expectedId) return RUNNING
                return entries.firstOrNull { it.name == parts[1] } ?: RUNNING
            }

            fun combine(statuses: Collection<Status>): Status = when {
                FAILED in statuses -> FAILED
                BOOTING in statuses -> BOOTING
                else -> RUNNING
            }
        }
    }

    fun suffix(slot: Int) = if (slot <= 0) "" else slot.toString()
    fun processName(ctx: Context, slot: Int) = ctx.packageName + ":vm" + suffix(slot)
    fun binderProcessName(ctx: Context, slot: Int) = ctx.packageName + ":binder" + suffix(slot)
    fun glProcessName(ctx: Context, slot: Int) = ctx.packageName + ":gl" + suffix(slot)

    /** -1 outside a VM process, else the slot number, read from the process's own name ("pkg:vm", "pkg:vm2") */
    private val self: Int by lazy {
        val name = runCatching { File("/proc/self/cmdline").readBytes().toString(Charsets.ISO_8859_1).substringBefore('\u0000') }.getOrDefault("")
        Regex(":vm(\\d*)$").find(name)?.let { it.groupValues[1].toIntOrNull() ?: 0 } ?: -1
    }

    /** The slot of the VM process this runs in (0 anywhere else, which is where the single-VM code always lived). */
    fun current(): Int = self.coerceIn(0, COUNT - 1)

    /**
     * The window class of a slot. The overlay variant is the same window with a translucent theme: in a tab of two machines it
     * is the one on top, which lets the other machine's window stay visible (and running) beneath it.
     */
    fun activityClass(slot: Int, overlay: Boolean = false): Class<out Activity> = if (overlay) when (slot) {
        1 -> VmOverlayActivity1::class.java
        2 -> VmOverlayActivity2::class.java
        3 -> VmOverlayActivity3::class.java
        else -> VmOverlayActivity::class.java
    } else when (slot) {
        1 -> VmActivity1::class.java
        2 -> VmActivity2::class.java
        3 -> VmActivity3::class.java
        else -> VmActivity::class.java
    }

    fun keeperClass(slot: Int): Class<out Service> = when (slot) {
        1 -> Keeper1::class.java
        2 -> Keeper2::class.java
        3 -> Keeper3::class.java
        else -> Keeper::class.java
    }

    fun binderSlotClass(slot: Int): Class<out Slot> = when (slot) {
        1 -> BinderSlot1::class.java
        2 -> BinderSlot2::class.java
        3 -> BinderSlot3::class.java
        else -> BinderSlot::class.java
    }

    fun glSlotClass(slot: Int): Class<out Slot> = when (slot) {
        1 -> GlSlot1::class.java
        2 -> GlSlot2::class.java
        3 -> GlSlot3::class.java
        else -> GlSlot::class.java
    }

    /** [reliable] is false when the system would not list the app's processes: nothing may be concluded from absence then. */
    class Snapshot(
        val occupied: Set<Int>,
        val owner: Map<Int, String>,
        val reliable: Boolean,
        val status: Map<String, Status> = emptyMap(),
    ) {
        fun slotOf(id: String): Int? = owner.entries.firstOrNull { it.value == id }?.key
        fun statusOf(id: String): Status = status[id] ?: Status.RUNNING
        val ids: Set<String> get() = owner.values.toSet()
    }

    private val statusLock = Any()
    private fun slotDir(ctx: Context) = File(ctx.filesDir, "slots").apply { mkdirs() }
    private fun ownerFile(ctx: Context, slot: Int) = File(slotDir(ctx), "slot$slot.owner")
    private fun statusFile(ctx: Context, slot: Int) = File(slotDir(ctx), "slot$slot.state")

    private fun writeStatus(ctx: Context, slot: Int, id: String, status: Status): Boolean = synchronized(statusLock) {
        val f = statusFile(ctx, slot)
        val content = Status.format(id, status)
        if (f.isFile && runCatching { f.readText().trim() }.getOrNull() == content) return false
        val tmp = File(f.parentFile, "slot$slot.state.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(f)) f.writeText(content)
        true
    }

    /** Records the boot status of [id] in [slot] and notifies tab bars in other processes when it changes. */
    fun publishStatus(ctx: Context, id: String, status: Status, slot: Int = current()) {
        val changed = runCatching { writeStatus(ctx, slot, id, status) }.getOrDefault(false)
        if (changed) runCatching { ctx.sendBroadcast(Intent(ACTION_STATUS_CHANGED).setPackage(ctx.packageName)) }
    }

    private fun runningProcesses(ctx: Context): Set<String>? = runCatching {
        ctx.getSystemService(ActivityManager::class.java).runningAppProcesses?.map { it.processName }?.toSet()
    }.getOrNull()

    fun snapshot(ctx: Context): Snapshot {
        val running = runningProcesses(ctx)
        val now = System.currentTimeMillis()
        val occupied = HashSet<Int>()
        val owner = HashMap<Int, String>()
        val status = HashMap<String, Status>()
        for (n in 0 until COUNT) {
            val f = ownerFile(ctx, n)
            val alive = running?.contains(processName(ctx, n)) ?: f.isFile
            val fresh = f.isFile && now - f.lastModified() < CLAIM_MS
            if (!alive && !fresh) continue
            occupied += n
            val id = runCatching { f.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
            if (id != null) {
                owner[n] = id
                val raw = runCatching { statusFile(ctx, n).takeIf { it.isFile }?.readText() }.getOrNull()
                status[id] = Status.parse(raw, id)
            }
        }
        return Snapshot(occupied, owner, running != null, status)
    }

    fun slotOf(ctx: Context, id: String): Int? = snapshot(ctx).slotOf(id)

    /** true while any machine's process exists */
    fun anyAlive(ctx: Context): Boolean = snapshot(ctx).occupied.isNotEmpty()

    /**
     * The slot [id] runs in (it keeps its slot while its process lives), else a free one, which is claimed for it.
     * -1 when every slot is taken.
     */
    @Synchronized fun allocate(ctx: Context, id: String): Int {
        RandomAccessFile(File(slotDir(ctx), "alloc.lock"), "rw").use { raf ->
            raf.channel.lock().use {
                val snap = snapshot(ctx)
                snap.slotOf(id)?.let { return it }
                val free = (0 until COUNT).firstOrNull { it !in snap.occupied } ?: return -1
                ownerFile(ctx, free).writeText(id)
                runCatching { writeStatus(ctx, free, id, Status.BOOTING) }
                return free
            }
        }
    }

    /** A VM process records what it runs (covers a start that did not come through [allocate], e.g. the notification). */
    fun adopt(ctx: Context, id: String) {
        runCatching {
            val slot = current()
            val f = ownerFile(ctx, slot)
            if (!f.isFile || f.readText().trim() != id) {
                f.writeText(id)
                writeStatus(ctx, slot, id, Status.BOOTING)
            } else {
                f.setLastModified(System.currentTimeMillis())
            }
        }
    }
}
