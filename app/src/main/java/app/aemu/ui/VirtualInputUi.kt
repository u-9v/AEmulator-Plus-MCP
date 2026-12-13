package app.aemu.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.Gamepad
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.aemu.R
import app.aemu.core.GamepadProtocol
import app.aemu.core.InputService
import app.aemu.core.KeyboardLatch
import app.aemu.core.Keypad
import app.aemu.core.PadKey
import app.aemu.core.VKey
import app.aemu.core.VirtualKeyboardLayout
import app.aemu.core.XperiaPlayPad
import app.aemu.core.VmTheme
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/** A key of the navigation bar that opens one of the floating input windows; lit while its window is open. */
@Composable
internal fun ExtraNavButton(icon: ImageVector, label: String, active: Boolean, theme: VmTheme, iconRotation: Float, compact: Float = 1f, onClick: () -> Unit) {
    val press = Color(theme.pressColor)
    val ink = theme.iconColor?.let { Color(it) } ?: LocalContentColor.current
    val click by rememberUpdatedState(onClick)
    Box(
        Modifier.size(48.dp * theme.iconScale * compact)
            .background(if (active) press else Color.Transparent, RoundedCornerShape(8.dp))
            .semantics { contentDescription = label; role = Role.Button }
            .pointerInput(Unit) { detectTapGestures(onTap = { click() }) },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, Modifier.size(24.dp * theme.iconScale * compact).rotate(iconRotation), tint = ink)
    }
}

internal val KeyboardIcon: ImageVector get() = Icons.Rounded.Keyboard
internal val KeypadIcon: ImageVector get() = Icons.Rounded.Dialpad
internal val SPenIcon: ImageVector get() = Icons.Rounded.Edit
/** the Xperia Play slider: slides the gamepad out (and back in) */
internal val XperiaPlayIcon: ImageVector get() = Icons.Rounded.SportsEsports
/** the generic gamepad: opens and closes the floating on-screen controller */
internal val GamepadIcon: ImageVector get() = Icons.Rounded.Gamepad
/** the S-Pen's side (action) button: a tap presses and releases it while the pen hovers, which opens Air Command */
internal val SPenButtonIcon: ImageVector get() = Icons.Rounded.RadioButtonChecked

/** last position and size of each floating window (by title), so it comes back as the person left it */
private val lastWindowRect = mutableMapOf<String, FloatArray>()

/**
 * Frame shared by the floating windows: draggable by its title bar, resizable by dragging any corner (width and height
 * are free, the keys share the space), half transparent (the opacity slider is in the title bar too), and it swallows
 * the touches that land on it so they never reach the guest screen below. It always stays completely on screen.
 */
@Composable
private fun FloatingWindow(
    title: String, width: androidx.compose.ui.unit.Dp, height: androidx.compose.ui.unit.Dp, startX: Float, startY: Float,
    onClose: () -> Unit, content: @Composable ColumnScope.(alpha: Float) -> Unit,
) {
    val cfg = LocalConfiguration.current
    val density = LocalDensity.current
    val screenW = with(density) { cfg.screenWidthDp.dp.toPx() }
    val screenH = with(density) { cfg.screenHeightDp.dp.toPx() }
    val margin = with(density) { 12.dp.toPx() }
    val initW = minOf(with(density) { width.toPx() }, screenW - margin).coerceAtLeast(1f)
    val initH = minOf(with(density) { height.toPx() }, screenH - margin).coerceAtLeast(1f)
    val minW = minOf(with(density) { 150.dp.toPx() }, initW)
    val minH = minOf(with(density) { 130.dp.toPx() }, initH)
    val saved = remember { lastWindowRect[title] }
    var w by remember { mutableFloatStateOf(saved?.get(2) ?: initW) }
    var h by remember { mutableFloatStateOf(saved?.get(3) ?: initH) }
    var offset by remember { mutableStateOf(Offset(saved?.get(0) ?: (startX * screenW), saved?.get(1) ?: (startY * screenH))) }
    var alpha by remember { mutableFloatStateOf(0.6f) }
    // keep it inside the screen now and whenever the screen changes (rotation)
    fun fit() {
        w = w.coerceIn(minOf(minW, screenW), screenW); h = h.coerceIn(minOf(minH, screenH), screenH)
        offset = Offset(offset.x.coerceIn(0f, screenW - w), offset.y.coerceIn(0f, screenH - h))
        lastWindowRect[title] = floatArrayOf(offset.x, offset.y, w, h)
    }
    LaunchedEffect(screenW, screenH) { fit() }
    fun dragCorner(dx: Float, dy: Float, left: Boolean, top: Boolean) {
        var l = offset.x; var t = offset.y; var r = l + w; var b = t + h
        if (left) l = (l + dx).coerceIn(0f, r - minW) else r = (r + dx).coerceIn(l + minW, screenW)
        if (top) t = (t + dy).coerceIn(0f, b - minH) else b = (b + dy).coerceIn(t + minH, screenH)
        offset = Offset(l, t); w = r - l; h = b - t
        lastWindowRect[title] = floatArrayOf(offset.x, offset.y, w, h)
    }
    @Composable fun BoxScope.Grip(align: Alignment, left: Boolean, top: Boolean) {
        Box(
            Modifier.align(align).size(26.dp).pointerInput(screenW, screenH) {
                detectDragGestures { change, drag -> change.consume(); dragCorner(drag.x, drag.y, left, top) }
            },
            contentAlignment = align,
        ) { Box(Modifier.padding(3.dp).size(9.dp).background(Color.White.copy(alpha = 0.6f), RoundedCornerShape(3.dp))) }
    }
    Box(
        Modifier
            .offset { IntOffset(offset.x.roundToInt(), offset.y.roundToInt()) }
            .size(with(density) { w.toDp() }, with(density) { h.toDp() })
            // an overlay with a pointer handler is the only hit target here: touches stop at it
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Final).changes.forEach { it.consume() } } },
    ) {
        Column(
            Modifier.fillMaxSize()
                .background(Color(0xFF15171C).copy(alpha = alpha), RoundedCornerShape(14.dp))
                .border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
                .padding(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().height(32.dp).pointerInput(screenW, screenH) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        offset = Offset(
                            (offset.x + drag.x).coerceIn(0f, (screenW - w).coerceAtLeast(0f)),
                            (offset.y + drag.y).coerceIn(0f, (screenH - h).coerceAtLeast(0f)),
                        )
                        lastWindowRect[title] = floatArrayOf(offset.x, offset.y, w, h)
                    }
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.DragHandle, null, tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.padding(horizontal = 6.dp).size(18.dp))
                Text(title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f), maxLines = 1)
                Slider(
                    alpha, { alpha = it.coerceIn(0.25f, 1f) }, valueRange = 0.25f..1f,
                    modifier = Modifier.width(72.dp).semantics { contentDescription = "Opacity" },
                )
                IconButton(onClick = onClose, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Rounded.Close, stringResource(R.string.vi_close), tint = Color.White)
                }
            }
            content(alpha)
        }
        Grip(Alignment.TopStart, left = true, top = true)
        Grip(Alignment.TopEnd, left = false, top = true)
        Grip(Alignment.BottomStart, left = true, top = false)
        Grip(Alignment.BottomEnd, left = false, top = false)
    }
}

/** One key: held in the guest from touch-down to release, several at once for chords. */
@Composable
private fun KeyCap(
    label: String, sub: String = "", modifier: Modifier, lit: Boolean = false,
    onDown: () -> Unit, onUp: () -> Unit, fontSize: Int = 13,
) {
    val haptic = LocalHapticFeedback.current
    var pressed by remember { mutableStateOf(false) }
    val up by rememberUpdatedState(onUp)
    DisposableEffect(Unit) { onDispose { if (pressed) up() } }
    Box(
        modifier
            .background(if (pressed || lit) Color(0xFF4F7CFF).copy(alpha = 0.9f) else Color.White.copy(alpha = 0.16f), RoundedCornerShape(7.dp))
            .semantics { contentDescription = label; role = Role.Button }
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    pressed = true
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onDown()
                    try { tryAwaitRelease() } finally { pressed = false; up() }
                })
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, color = Color.White, fontSize = fontSize.sp, maxLines = 1)
            if (sub.isNotEmpty()) Text(sub, color = Color.White.copy(alpha = 0.6f), fontSize = 9.sp, maxLines = 1)
        }
    }
}

/** Half-transparent keyboard whose keys are real key events of the guest's keyboard device. */
@Composable
internal fun VirtualKeyboardWindow(send: (Int, Boolean) -> Unit, rows: List<List<VKey>> = VirtualKeyboardLayout.rows, onClose: () -> Unit) {
    val latch = remember { KeyboardLatch(send) }
    var latched by remember { mutableStateOf(emptySet<Int>()) }
    DisposableEffect(Unit) { onDispose { latch.releaseAll() } }
    val shift = app.aemu.core.VirtualKeys.SHIFT in latched
    FloatingWindow(stringResource(R.string.vi_keyboard), 420.dp, (rows.size * 37 + 48).dp, 0.02f, 0.45f, onClose) {
        rows.forEach { row ->
            Row(Modifier.fillMaxWidth().weight(1f).padding(vertical = 1.5.dp)) {
                row.forEach { key -> KeyboardKey(key, shift, key.code in latched, latch) { latched = latch.latchedModifiers.toSet() } }
            }
        }
    }
}

@Composable
private fun RowScope.KeyboardKey(key: VKey, shift: Boolean, lit: Boolean, latch: KeyboardLatch, changed: () -> Unit) {
    val shown = if (shift && key.shifted != null) key.shifted else key.label
    KeyCap(
        shown, modifier = Modifier.weight(key.weight).padding(horizontal = 1.5.dp).fillMaxHeight(), lit = lit,
        onDown = { if (key.isModifier) { latch.tapModifier(key.code); changed() } else latch.down(key.code) },
        onUp = { if (!key.isModifier) { latch.up(key.code); changed() } },
        fontSize = if (shown.length > 2) 10 else 13,
    )
}

/** Feature-phone keypad: soft keys, call/home/end, a navigation cross and the number block. Touch stays on. */
@Composable
internal fun KeypadWindow(send: (Int, Boolean) -> Unit, homeCode: Int, onClose: () -> Unit) {
    val held = remember { mutableSetOf<Int>() }
    DisposableEffect(Unit) { onDispose { held.toList().forEach { send(it, false) }; held.clear() } }
    fun down(k: PadKey) { if (held.add(k.code)) send(k.code, true) }
    fun up(k: PadKey) { if (held.remove(k.code)) send(k.code, false) }
    val home = remember(homeCode) { PadKey("Home", homeCode) }
    @Composable fun RowScope.Cap(k: PadKey) =
        KeyCap(k.label, k.sub, Modifier.weight(1f).padding(2.dp).fillMaxHeight(), onDown = { down(k) }, onUp = { up(k) }, fontSize = 15)
    @Composable fun ColumnScope.PadRow(content: @Composable RowScope.() -> Unit) = Row(Modifier.fillMaxWidth().weight(1f), content = content)
    FloatingWindow(stringResource(R.string.vi_keypad_title), 220.dp, 460.dp, 0.55f, 0.2f, onClose) {
        PadRow { Cap(Keypad.softLeft); Cap(Keypad.softRight) }
        PadRow { Spacer(Modifier.weight(1f)); Cap(Keypad.up); Spacer(Modifier.weight(1f)) }
        PadRow { Cap(Keypad.left); Cap(Keypad.ok); Cap(Keypad.right) }
        PadRow { Spacer(Modifier.weight(1f)); Cap(Keypad.down); Spacer(Modifier.weight(1f)) }
        PadRow { Cap(Keypad.call); Cap(home); Cap(Keypad.end) }
        Keypad.digits.chunked(3).forEach { r -> PadRow { r.forEach { Cap(it) } } }
    }
}

/**
 * The Xperia Play's slid-out gamepad ([XperiaPlayPad]): shoulders on top, the D-pad on the left, Select/Start/Menu/Play in
 * the middle, the four face buttons on the right. Its keys are real key events of the guest's key device; touch stays on.
 * Closing the window slides the keypad back in ([onClose] shuts the slider).
 */
@Composable
internal fun XperiaPlayWindow(send: (Int, Boolean) -> Unit, onClose: () -> Unit) {
    val held = remember { mutableSetOf<Int>() }
    DisposableEffect(Unit) { onDispose { held.toList().forEach { send(it, false) }; held.clear() } }
    fun down(k: PadKey) { if (held.add(k.code)) send(k.code, true) }
    fun up(k: PadKey) { if (held.remove(k.code)) send(k.code, false) }
    @Composable fun RowScope.Cap(k: PadKey, weight: Float = 1f) =
        KeyCap(k.label, k.sub, Modifier.weight(weight).padding(2.dp).fillMaxHeight(), onDown = { down(k) }, onUp = { up(k) }, fontSize = if (k.label.length > 2) 11 else 16)
    @Composable fun RowScope.Gap(weight: Float = 1f) = Spacer(Modifier.weight(weight))
    @Composable fun ColumnScope.PadRow(weight: Float = 1f, content: @Composable RowScope.() -> Unit) = Row(Modifier.fillMaxWidth().weight(weight), content = content)
    FloatingWindow(stringResource(R.string.vi_xperia_play_title), 440.dp, 250.dp, 0.5f, 0.55f, onClose) {
        PadRow(0.8f) { Cap(XperiaPlayPad.l, 2f); Gap(3f); Cap(XperiaPlayPad.r, 2f) }
        Row(Modifier.fillMaxWidth().weight(3f)) {
            Column(Modifier.weight(3f).fillMaxHeight()) {
                PadRow { Gap(); Cap(XperiaPlayPad.up); Gap() }
                PadRow { Cap(XperiaPlayPad.left); Gap(); Cap(XperiaPlayPad.right) }
                PadRow { Gap(); Cap(XperiaPlayPad.down); Gap() }
            }
            Column(Modifier.weight(2f).fillMaxHeight()) {
                PadRow { Cap(XperiaPlayPad.select) }
                PadRow { Cap(XperiaPlayPad.start) }
                PadRow { Cap(XperiaPlayPad.menu) }
                PadRow { Cap(XperiaPlayPad.play) }
            }
            Column(Modifier.weight(3f).fillMaxHeight()) {
                PadRow { Gap(); Cap(XperiaPlayPad.triangle); Gap() }
                PadRow { Cap(XperiaPlayPad.square); Gap(); Cap(XperiaPlayPad.circle) }
                PadRow { Gap(); Cap(XperiaPlayPad.cross); Gap() }
            }
        }
    }
}

/**
 * One analog stick of the on-screen gamepad: a disc the thumb is dragged in, reporting where the thumb is as -1..1 on both
 * axes (screen right and screen down are positive, like an evdev stick). It follows the first finger that lands on it and
 * snaps back to the centre when that finger lifts, or when the window goes away.
 */
@Composable
private fun AnalogStick(label: String, modifier: Modifier, onMove: (Float, Float) -> Unit) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    var thumb by remember { mutableStateOf(Offset.Zero) }
    val move by rememberUpdatedState(onMove)
    DisposableEffect(Unit) { onDispose { move(0f, 0f) } }
    fun place(p: Offset) {
        val r = min(size.width, size.height) / 2f
        if (r <= 0f) return
        var dx = (p.x - size.width / 2f) / r
        var dy = (p.y - size.height / 2f) / r
        val len = hypot(dx, dy)
        if (len > 1f) { dx /= len; dy /= len }
        thumb = Offset(dx, dy)
        move(dx, dy)
    }
    Box(modifier.padding(2.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.fillMaxHeight().aspectRatio(1f, matchHeightConstraintsFirst = true)
                .onSizeChanged { size = it }
                .background(Color.White.copy(alpha = 0.10f), CircleShape)
                .border(1.dp, Color.White.copy(alpha = 0.3f), CircleShape)
                .semantics { contentDescription = label }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume(); place(down.position)
                        do {
                            val event = awaitPointerEvent()
                            val c = event.changes.firstOrNull { it.id == down.id }
                            if (c != null && c.pressed) { c.consume(); place(c.position) }
                        } while (event.changes.any { it.id == down.id && it.pressed })
                        thumb = Offset.Zero; move(0f, 0f)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val r = min(size.width, size.height) / 2f
            Box(
                Modifier.offset { IntOffset((thumb.x * r * 0.55f).roundToInt(), (thumb.y * r * 0.55f).roundToInt()) }
                    .fillMaxSize(0.42f)
                    .background(Color(0xFF4F7CFF).copy(alpha = if (thumb == Offset.Zero) 0.45f else 0.9f), CircleShape),
            )
        }
    }
}

/**
 * The generic gamepad ([GamepadProtocol]) as an on-screen controller: shoulders and triggers on top, the D-pad on the left, the
 * four face buttons on the right, Select / Mode / Start between them, two analog sticks with their thumb clicks below. Everything
 * goes to the guest's AEmulator Gamepad device; the guest touch screen and keys are not involved, so the window can stay open
 * while the guest is used by touch. Whatever is held is let go when the window closes.
 */
@Composable
internal fun GamepadWindow(input: InputService, onClose: () -> Unit) {
    DisposableEffect(Unit) { onDispose { input.padRelease() } }
    @Composable fun RowScope.Cap(label: String, weight: Float = 1f, onDown: () -> Unit, onUp: () -> Unit) =
        KeyCap(label, "", Modifier.weight(weight).padding(2.dp).fillMaxHeight(), onDown = onDown, onUp = onUp, fontSize = if (label.length > 2) 11 else 16)
    @Composable fun RowScope.Btn(label: String, code: Int, weight: Float = 1f) =
        Cap(label, weight, { input.gamepadButton(code, true) }, { input.gamepadButton(code, false) })
    @Composable fun RowScope.Dir(label: String, dir: Int) =
        Cap(label, 1f, { input.padDpad(dir, true) }, { input.padDpad(dir, false) })
    @Composable fun RowScope.Trigger(label: String, left: Boolean, weight: Float = 1f) =
        Cap(label, weight, { input.padTrigger(left, 1f) }, { input.padTrigger(left, 0f) })
    @Composable fun RowScope.Gap(weight: Float = 1f) = Spacer(Modifier.weight(weight))
    @Composable fun ColumnScope.PadRow(weight: Float = 1f, content: @Composable RowScope.() -> Unit) = Row(Modifier.fillMaxWidth().weight(weight), content = content)
    FloatingWindow(stringResource(R.string.vi_gamepad_title), 460.dp, 360.dp, 0.3f, 0.25f, onClose) {
        PadRow(0.75f) { Trigger("L2", true, 1.4f); Btn("L1", GamepadProtocol.BTN_TL, 1.4f); Gap(2.2f); Btn("R1", GamepadProtocol.BTN_TR, 1.4f); Trigger("R2", false, 1.4f) }
        Row(Modifier.fillMaxWidth().weight(2.6f)) {
            Column(Modifier.weight(3f).fillMaxHeight()) {
                PadRow { Gap(); Dir("▲", 0); Gap() }
                PadRow { Dir("◀", 2); Gap(); Dir("▶", 3) }
                PadRow { Gap(); Dir("▼", 1); Gap() }
            }
            Column(Modifier.weight(2f).fillMaxHeight()) {
                PadRow { Btn("Select", GamepadProtocol.BTN_SELECT) }
                PadRow { Btn("Mode", GamepadProtocol.BTN_MODE) }
                PadRow { Btn("Start", GamepadProtocol.BTN_START) }
            }
            Column(Modifier.weight(3f).fillMaxHeight()) {
                PadRow { Gap(); Btn("Y", GamepadProtocol.BTN_Y); Gap() }
                PadRow { Btn("X", GamepadProtocol.BTN_X); Gap(); Btn("B", GamepadProtocol.BTN_B) }
                PadRow { Gap(); Btn("A", GamepadProtocol.BTN_A); Gap() }
            }
        }
        Row(Modifier.fillMaxWidth().weight(2.4f)) {
            AnalogStick(stringResource(R.string.vi_gamepad_left_stick), Modifier.weight(3f).fillMaxHeight()) { x, y ->
                input.padAxes(mapOf(GamepadProtocol.ABS_X to GamepadProtocol.stick(x), GamepadProtocol.ABS_Y to GamepadProtocol.stick(y)))
            }
            Column(Modifier.weight(2f).fillMaxHeight()) {
                PadRow { Btn("L3", GamepadProtocol.BTN_THUMBL) }
                PadRow { Btn("R3", GamepadProtocol.BTN_THUMBR) }
            }
            AnalogStick(stringResource(R.string.vi_gamepad_right_stick), Modifier.weight(3f).fillMaxHeight()) { x, y ->
                input.padAxes(mapOf(GamepadProtocol.ABS_Z to GamepadProtocol.stick(x), GamepadProtocol.ABS_RZ to GamepadProtocol.stick(y)))
            }
        }
    }
}
