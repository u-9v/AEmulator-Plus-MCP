/* Added for AEmulator Plus, 2026-12-16: editable on-screen controls (profiles, elements, bindings). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/** What an element of the on-screen controls is. */
enum class PadKind { BUTTON, DPAD, STICK }

/** The look of a [PadKind.BUTTON]. */
enum class PadShape { CIRCLE, ROUNDED, SQUARE }

/** Where an analog stick sends its movement. */
enum class StickMode {
    /** the pad's left analog stick (X / Y axes) */
    LEFT,
    /** the pad's right analog stick (Z / RZ axes) */
    RIGHT,
    /** the pad's D-pad (hat) */
    DPAD,
    /** four bindings of its own (up, down, left, right), e.g. W A S D */
    KEYS,
}

/** What a binding drives in the guest. */
enum class BindKind {
    /** nothing */
    NONE,
    /** a button of the guest's AEmulator Gamepad ([GamepadProtocol.BUTTONS]); [PadBinding.code] is its BTN_* code */
    PAD,
    /** a D-pad direction of that gamepad; code 0 up, 1 down, 2 left, 3 right */
    DPAD,
    /** an analog trigger of that gamepad; code 0 is the left (L2), 1 the right (R2) */
    TRIGGER,
    /** a key of the guest's keyboard; code is a Linux scan code */
    KEY,
    /** a finger held on one point of the guest screen; [PadBinding.x] and [PadBinding.y] are fractions of the screen (0..1) */
    TOUCH,
}

/** One action an element performs while it is held (or, for a stick or a D-pad, while it is pushed in one direction). */
data class PadBinding(val kind: BindKind = BindKind.NONE, val code: Int = 0, val x: Float = 0.5f, val y: Float = 0.5f) {
    /** The text form stored in a profile file. */
    fun encode(): String = when (kind) {
        BindKind.NONE -> "none"
        BindKind.PAD -> "pad:$code"
        BindKind.DPAD -> "dpad:$code"
        BindKind.TRIGGER -> "trig:$code"
        BindKind.KEY -> "key:$code"
        BindKind.TOUCH -> String.format(Locale.ROOT, "touch:%.4f,%.4f", x, y)
    }

    /** Identity of the thing this binding drives: two bindings with the same target share it (it is released when the last one lets go). */
    val target: String get() = if (kind == BindKind.TOUCH) "touch:${"%.3f".format(Locale.ROOT, x)},${"%.3f".format(Locale.ROOT, y)}" else encode()

    val isNone: Boolean get() = kind == BindKind.NONE

    companion object {
        val NONE = PadBinding()
        fun pad(code: Int) = PadBinding(BindKind.PAD, code)
        fun dpad(dir: Int) = PadBinding(BindKind.DPAD, dir)
        fun trigger(left: Boolean) = PadBinding(BindKind.TRIGGER, if (left) 0 else 1)
        fun key(scanCode: Int) = PadBinding(BindKind.KEY, scanCode)
        fun touch(x: Float, y: Float) = PadBinding(BindKind.TOUCH, 0, x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))

        /** Reads [s] as written by [encode]; anything unreadable is [NONE]. */
        fun decode(s: String?): PadBinding {
            if (s == null) return NONE
            val i = s.indexOf(':')
            val head = if (i < 0) s else s.substring(0, i)
            val tail = if (i < 0) "" else s.substring(i + 1)
            return when (head) {
                "pad" -> tail.toIntOrNull()?.takeIf { it in GamepadProtocol.BUTTONS }?.let { pad(it) } ?: NONE
                "dpad" -> tail.toIntOrNull()?.takeIf { it in 0..3 }?.let { dpad(it) } ?: NONE
                "trig" -> tail.toIntOrNull()?.takeIf { it in 0..1 }?.let { PadBinding(BindKind.TRIGGER, it) } ?: NONE
                "key" -> tail.toIntOrNull()?.takeIf { it in 1..767 }?.let { key(it) } ?: NONE
                "touch" -> {
                    val p = tail.split(',')
                    val x = p.getOrNull(0)?.toFloatOrNull()
                    val y = p.getOrNull(1)?.toFloatOrNull()
                    if (p.size == 2 && x != null && y != null && x.isFinite() && y.isFinite()) touch(x, y) else NONE
                }
                else -> NONE
            }
        }
    }
}

/**
 * One thing on the screen. Position is the centre as fractions of the screen (0..1 each way); the height is [size] times the
 * shorter side of the screen, so the layout keeps its proportions when the phone turns; the width is that times [aspect]
 * (buttons only: a D-pad and a stick are square).
 *
 * [bindings]: a button has one; a D-pad has four (up, down, left, right); a stick has four when [stickMode] is
 * [StickMode.KEYS] (up, down, left, right) and none otherwise.
 */
data class PadElement(
    val id: String,
    val kind: PadKind,
    val label: String,
    val cx: Float,
    val cy: Float,
    val size: Float,
    val aspect: Float = 1f,
    val opacity: Float = 1f,
    val shape: PadShape = PadShape.CIRCLE,
    /** a button only: a tap latches it down, the next tap lets it go */
    val toggle: Boolean = false,
    val stickMode: StickMode = StickMode.LEFT,
    val bindings: List<PadBinding> = emptyList(),
) {
    /** How many bindings this element has (see the class comment). */
    val slots: Int get() = when (kind) {
        PadKind.BUTTON -> 1
        PadKind.DPAD -> 4
        PadKind.STICK -> if (stickMode == StickMode.KEYS) 4 else 0
    }

    /** [bindings] padded or cut to [slots]. */
    fun slotBindings(): List<PadBinding> = List(slots) { bindings.getOrNull(it) ?: PadBinding.NONE }

    fun withBinding(slot: Int, b: PadBinding): PadElement {
        val list = slotBindings().toMutableList()
        if (slot in list.indices) list[slot] = b
        return copy(bindings = list)
    }

    fun withStickMode(mode: StickMode): PadElement = copy(stickMode = mode).let { it.copy(bindings = it.slotBindings()) }

    /** Keeps every field in its allowed range (a profile file from outside may hold anything). */
    fun sanitized(): PadElement {
        val a = if (kind == PadKind.BUTTON) aspect.finite(1f).coerceIn(MIN_ASPECT, MAX_ASPECT) else 1f
        return copy(
            label = label.take(MAX_LABEL),
            cx = cx.finite(0.5f).coerceIn(0f, 1f), cy = cy.finite(0.5f).coerceIn(0f, 1f),
            size = size.finite(0.15f).coerceIn(MIN_SIZE, MAX_SIZE), aspect = a,
            opacity = opacity.finite(1f).coerceIn(MIN_OPACITY, 1f),
            toggle = toggle && kind == PadKind.BUTTON,
            bindings = slotBindings(),
        )
    }

    companion object {
        const val MIN_SIZE = 0.06f
        const val MAX_SIZE = 0.8f
        const val MIN_ASPECT = 0.5f
        const val MAX_ASPECT = 3f
        const val MIN_OPACITY = 0.1f
        const val MAX_LABEL = 12

        fun newId(): String = UUID.randomUUID().toString().take(8)

        fun button(label: String, binding: PadBinding, cx: Float, cy: Float, size: Float = 0.15f, aspect: Float = 1f, shape: PadShape = PadShape.CIRCLE) =
            PadElement(newId(), PadKind.BUTTON, label, cx, cy, size, aspect, 1f, shape, false, StickMode.LEFT, listOf(binding))

        fun dpad(cx: Float, cy: Float, size: Float = 0.38f) = PadElement(
            newId(), PadKind.DPAD, "", cx, cy, size, 1f, 1f, PadShape.CIRCLE, false, StickMode.LEFT,
            List(4) { PadBinding.dpad(it) },
        )

        fun stick(mode: StickMode, cx: Float, cy: Float, size: Float = 0.3f) = PadElement(
            newId(), PadKind.STICK, "", cx, cy, size, 1f, 1f, PadShape.CIRCLE, false, mode,
            if (mode == StickMode.KEYS) listOf(PadBinding.key(17), PadBinding.key(31), PadBinding.key(30), PadBinding.key(32)) else emptyList(),
        )
    }
}

/** A named set of elements: what the person picks in the controls editor, assigns to a game and shares as a file. */
data class PadProfile(
    val id: String,
    val name: String,
    val elements: List<PadElement>,
    /** overall opacity of the whole layout, on top of each element's own */
    val opacity: Float = 0.6f,
    /** true for the layout the app ships; it is never changed or deleted, an edit makes a copy */
    val builtIn: Boolean = false,
) {
    fun sanitized(): PadProfile = copy(
        name = name.trim().take(MAX_NAME).ifEmpty { "Profile" },
        opacity = opacity.finite(0.6f).coerceIn(MIN_OPACITY, 1f),
        elements = elements.take(MAX_ELEMENTS).map { it.sanitized() },
    )

    fun element(id: String?): PadElement? = elements.firstOrNull { it.id == id }
    fun replace(e: PadElement): PadProfile = copy(elements = elements.map { if (it.id == e.id) e else it })
    fun remove(id: String): PadProfile = copy(elements = elements.filter { it.id != id })
    fun add(e: PadElement): PadProfile = if (elements.size >= MAX_ELEMENTS) this else copy(elements = elements + e)

    /** The same layout under new ids (so a copy never shares ids with its original). */
    fun copyAs(newName: String): PadProfile = copy(
        id = newId(), name = newName, builtIn = false,
        elements = elements.map { it.copy(id = PadElement.newId()) },
    )

    companion object {
        const val MAX_NAME = 40
        const val MIN_OPACITY = 0.1f
        const val MAX_ELEMENTS = 64
        const val DEFAULT_ID = "default"
        fun newId(): String = UUID.randomUUID().toString()

        /**
         * The layout the app starts with: what the old floating controller offered (shoulders and triggers on top, the D-pad on
         * the left, the four face buttons on the right, Select / Mode / Start along the bottom, two sticks with their clicks).
         */
        fun default(): PadProfile {
            val b = PadBinding.Companion
            val g = GamepadProtocol
            val els = listOf(
                PadElement.button("L2", b.trigger(true), 0.08f, 0.09f, 0.12f, 1.6f, PadShape.ROUNDED),
                PadElement.button("L1", b.pad(g.BTN_TL), 0.08f, 0.23f, 0.12f, 1.6f, PadShape.ROUNDED),
                PadElement.button("R2", b.trigger(false), 0.92f, 0.09f, 0.12f, 1.6f, PadShape.ROUNDED),
                PadElement.button("R1", b.pad(g.BTN_TR), 0.92f, 0.23f, 0.12f, 1.6f, PadShape.ROUNDED),
                PadElement.dpad(0.14f, 0.62f, 0.38f),
                PadElement.button("Select", b.pad(g.BTN_SELECT), 0.41f, 0.91f, 0.1f, 1.8f, PadShape.ROUNDED),
                PadElement.button("Mode", b.pad(g.BTN_MODE), 0.50f, 0.91f, 0.1f, 1.8f, PadShape.ROUNDED),
                PadElement.button("Start", b.pad(g.BTN_START), 0.59f, 0.91f, 0.1f, 1.8f, PadShape.ROUNDED),
                PadElement.button("Y", b.pad(g.BTN_Y), 0.87f, 0.46f, 0.15f),
                PadElement.button("X", b.pad(g.BTN_X), 0.80f, 0.62f, 0.15f),
                PadElement.button("B", b.pad(g.BTN_B), 0.94f, 0.62f, 0.15f),
                PadElement.button("A", b.pad(g.BTN_A), 0.87f, 0.78f, 0.15f),
                PadElement.stick(StickMode.LEFT, 0.31f, 0.68f, 0.3f),
                PadElement.stick(StickMode.RIGHT, 0.69f, 0.68f, 0.3f),
                PadElement.button("L3", b.pad(g.BTN_THUMBL), 0.31f, 0.40f, 0.1f),
                PadElement.button("R3", b.pad(g.BTN_THUMBR), 0.69f, 0.40f, 0.1f),
            )
            return PadProfile(DEFAULT_ID, "Default", els, 0.5f, builtIn = true)
        }
    }
}

private fun Float.finite(fallback: Float): Float = if (isNaN() || isInfinite()) fallback else this

/** The profile file format: JSON, one profile per file (export / import) or a list of them (the app's own store). */
object PadJson {
    const val FORMAT = "aemu-pad-profile"
    const val VERSION = 1

    fun element(e: PadElement): JSONObject = JSONObject().apply {
        put("id", e.id); put("kind", e.kind.name); put("label", e.label)
        put("cx", e.cx.toDouble()); put("cy", e.cy.toDouble()); put("size", e.size.toDouble())
        put("aspect", e.aspect.toDouble()); put("opacity", e.opacity.toDouble())
        put("shape", e.shape.name); put("toggle", e.toggle); put("stickMode", e.stickMode.name)
        put("bindings", JSONArray().also { a -> e.slotBindings().forEach { a.put(it.encode()) } })
    }

    fun profile(p: PadProfile): JSONObject = JSONObject().apply {
        put("id", p.id); put("name", p.name); put("opacity", p.opacity.toDouble())
        put("elements", JSONArray().also { a -> p.elements.forEach { a.put(element(it)) } })
    }

    private inline fun <reified T : Enum<T>> JSONObject.enum(key: String, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == optString(key) } ?: fallback

    fun readElement(o: JSONObject): PadElement? {
        val kind = enumValues<PadKind>().firstOrNull { it.name == o.optString("kind") } ?: return null
        val arr = o.optJSONArray("bindings")
        val binds = List(arr?.length() ?: 0) { PadBinding.decode(arr?.optString(it)) }
        return PadElement(
            id = o.optString("id").ifEmpty { PadElement.newId() }, kind = kind, label = o.optString("label"),
            cx = o.optDouble("cx", 0.5).toFloat(), cy = o.optDouble("cy", 0.5).toFloat(), size = o.optDouble("size", 0.15).toFloat(),
            aspect = o.optDouble("aspect", 1.0).toFloat(), opacity = o.optDouble("opacity", 1.0).toFloat(),
            shape = o.enum("shape", PadShape.CIRCLE), toggle = o.optBoolean("toggle", false),
            stickMode = o.enum("stickMode", StickMode.LEFT), bindings = binds,
        ).sanitized()
    }

    fun readProfile(o: JSONObject): PadProfile? {
        val arr = o.optJSONArray("elements") ?: return null
        val els = ArrayList<PadElement>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { readElement(it) }?.let { els.add(it) }
        // two elements with one id would be edited together: make the later ones new
        val seen = HashSet<String>()
        val unique = els.map { if (seen.add(it.id)) it else it.copy(id = PadElement.newId()).also { n -> seen.add(n.id) } }
        return PadProfile(
            id = o.optString("id").ifEmpty { PadProfile.newId() }, name = o.optString("name"),
            elements = unique, opacity = o.optDouble("opacity", 0.6).toFloat(),
        ).sanitized()
    }

    /** A profile as the text of a shareable file. */
    fun export(p: PadProfile): String = JSONObject().apply {
        put("format", FORMAT); put("version", VERSION); put("profile", profile(p))
    }.toString(2)

    /** The profiles in a file made by [export] (one profile), or a bundle with a "profiles" list; empty when [text] is not such a file. */
    fun import(text: String): List<PadProfile> = runCatching {
        val o = JSONObject(text)
        if (o.optString("format") != FORMAT) return emptyList()
        if (o.optInt("version", 0) > VERSION) return emptyList()
        val list = ArrayList<PadProfile>()
        o.optJSONObject("profile")?.let { readProfile(it) }?.let { list.add(it) }
        o.optJSONArray("profiles")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { readProfile(it) }?.let { list.add(it) } }
        list
    }.getOrDefault(emptyList())
}
