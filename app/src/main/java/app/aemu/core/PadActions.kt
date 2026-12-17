/* Added for AEmulator Plus, 2026-12-16: editable on-screen controls (binding engine). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/** Where the bindings of the on-screen controls end up. [InputService] is the real one ([InputPadSink]); tests use a fake. */
interface PadSink {
    fun button(code: Int, down: Boolean)
    fun dpad(dir: Int, down: Boolean)
    fun trigger(left: Boolean, value: Float)
    fun key(scanCode: Int, down: Boolean)
    /** A finger held at the fraction ([x], [y]) of the guest screen; [id] tells the fingers apart. */
    fun touch(id: Int, x: Float, y: Float, down: Boolean)
    fun axes(values: Map<Int, Int>)
    fun releaseAll()
}

class InputPadSink(private val input: InputService, private val guestPoint: (Float, Float) -> Pair<Int, Int>?) : PadSink {
    override fun button(code: Int, down: Boolean) = input.gamepadButton(code, down)
    override fun dpad(dir: Int, down: Boolean) = input.padDpad(dir, down)
    override fun trigger(left: Boolean, value: Float) = input.padTrigger(left, value)
    override fun key(scanCode: Int, down: Boolean) = input.typeKey(scanCode, down)
    override fun touch(id: Int, x: Float, y: Float, down: Boolean) {
        val p = guestPoint(x, y)
        if (p == null) { input.virtualTouch(VIRTUAL_TOUCH_BASE + id, 0, 0, false); return }
        input.virtualTouch(VIRTUAL_TOUCH_BASE + id, p.first, p.second, down)
    }
    override fun axes(values: Map<Int, Int>) = input.padAxes(values)
    override fun releaseAll() { input.padRelease(); input.virtualTouchRelease() }

    companion object {
        /** Contact ids of the bindings' fingers: far above the ids a real touch screen reports. */
        const val VIRTUAL_TOUCH_BASE = 100
    }
}

/**
 * Presses and releases bindings. Elements are independent, so two of them may be bound to the same thing (A on two buttons, a
 * stick's up and a D-pad's up); each target is counted and is let go only when the last holder lets go. A holder is any object
 * that is stable while it holds (an element id plus the slot it holds with).
 */
class PadActions(private val sink: PadSink) {
    private val holders = LinkedHashMap<String, MutableSet<String>>()
    private val bindingOf = HashMap<String, PadBinding>()
    private val touchIds = HashMap<String, Int>()
    private var nextTouch = 0

    /** [owner] presses ([down]) or lets go of [b]. Pressing what it already holds, or letting go of what it does not, does nothing. */
    @Synchronized
    fun set(owner: String, b: PadBinding, down: Boolean) {
        if (b.isNone) return
        val key = b.target
        val set = holders.getOrPut(key) { LinkedHashSet() }
        if (down) {
            val first = set.isEmpty()
            if (set.add(owner) && first) { bindingOf[key] = b; apply(b, true) }
        } else {
            if (set.remove(owner) && set.isEmpty()) { apply(b, false); holders.remove(key); bindingOf.remove(key) }
        }
    }

    /** Lets go of everything [owner] holds (the element went away or the window closed). */
    @Synchronized
    fun releaseOwner(owner: String) {
        for (key in holders.keys.toList()) {
            val set = holders[key] ?: continue
            if (set.remove(owner) && set.isEmpty()) { bindingOf[key]?.let { apply(it, false) }; holders.remove(key); bindingOf.remove(key) }
        }
    }

    /** New positions of some axes of the guest's pad (a stick that is pushed). */
    fun axes(values: Map<Int, Int>) = sink.axes(values)

    @Synchronized
    fun releaseAll() {
        holders.clear(); bindingOf.clear(); touchIds.clear(); nextTouch = 0
        sink.releaseAll()
    }

    private fun apply(b: PadBinding, down: Boolean) {
        when (b.kind) {
            BindKind.NONE -> Unit
            BindKind.PAD -> sink.button(b.code, down)
            BindKind.DPAD -> sink.dpad(b.code, down)
            BindKind.TRIGGER -> sink.trigger(b.code == 0, if (down) 1f else 0f)
            BindKind.KEY -> sink.key(b.code, down)
            BindKind.TOUCH -> {
                val id = if (down) touchIds.getOrPut(b.target) { nextTouch++ % MAX_TOUCHES } else touchIds.remove(b.target) ?: return
                sink.touch(id, b.x, b.y, down)
            }
        }
    }

    companion object { const val MAX_TOUCHES = 8 }
}

/** How a finger on a D-pad or a stick becomes directions. */
object PadGeometry {
    /** Which of up / down / left / right (indices 0..3, as [BindKind.DPAD]) a finger at ([dx], [dy]) from the centre holds; [dead] is the radius where nothing is held. */
    fun directions(dx: Float, dy: Float, dead: Float): BooleanArray {
        val out = BooleanArray(4)
        val len = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (len <= dead || len.isNaN()) return out
        // each cardinal spans 45 degrees and each diagonal (two directions at once) the 45 degrees between
        val k = 0.3827f   // sin(22.5 degrees)
        if (dy / len < -k) out[0] = true
        if (dy / len > k) out[1] = true
        if (dx / len < -k) out[2] = true
        if (dx / len > k) out[3] = true
        return out
    }

    /** A finger at ([px], [py]) in a square of [size] (its own coordinates) as a stick position, -1..1 each way, within the unit circle. */
    fun stick(px: Float, py: Float, size: Float): Pair<Float, Float> {
        val r = size / 2f
        if (r <= 0f) return 0f to 0f
        var dx = (px - r) / r
        var dy = (py - r) / r
        val len = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (len > 1f) { dx /= len; dy /= len }
        return dx to dy
    }
}
