/* Added for AEmulator Plus, 2026-12-16: editable on-screen controls (overlay, editor, profiles). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.aemu.R
import app.aemu.core.BindKind
import app.aemu.core.GamepadProtocol
import app.aemu.core.InputPadSink
import app.aemu.core.InputService
import app.aemu.core.PadActions
import app.aemu.core.PadBinding
import app.aemu.core.PadChoices
import app.aemu.core.PadElement
import app.aemu.core.PadGeometry
import app.aemu.core.PadKind
import app.aemu.core.PadLayoutStore
import app.aemu.core.PadProfile
import app.aemu.core.PadShape
import app.aemu.core.StickMode
import kotlinx.coroutines.delay
import kotlin.math.min
import kotlin.math.roundToInt

private val PadBlue = Color(0xFF4F7CFF)
private val PadPanel = Color(0xF2171A21)
private val PadSelect = Color(0xFFFFC857)
private val PadFace = Color.White.copy(alpha = 0.16f)
private val PadEdge = Color.White.copy(alpha = 0.38f)

/** The slots of an element's bindings that hold one finger each: the owners [PadActions] counts. */
private fun owners(el: PadElement): List<String> = List(4) { "${el.id}:$it" } + el.id

/**
 * The on-screen controls of the guest's gamepad: the profile this game uses, drawn over the whole screen. Fingers that land on an
 * element drive it; the rest of the screen still reaches the guest. The pencil opens the editor (move, resize, add and remove
 * elements, bind each to a gamepad button, a key or a point of the screen, and manage profiles); closing the editor
 * returns to play. Everything held is let go when this leaves the screen.
 *
 * [guestPoint] turns a point given as fractions of the guest view into guest touch coordinates, [guestBoundsInWindow] is where that
 * view is in the window (null while unknown); [importProfile] asks the person for a profile file and passes its text on;
 * [exportProfile] asks where to save one (a file name and the text).
 */
@Composable
internal fun PadControls(
    input: InputService,
    vmId: String,
    store: PadLayoutStore,
    guestPoint: (Float, Float) -> Pair<Int, Int>?,
    guestBoundsInWindow: () -> Rect?,
    importProfile: ((String) -> Unit) -> Unit,
    exportProfile: (String, String) -> Unit,
    onClose: () -> Unit,
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val currentGuestPoint by rememberUpdatedState(guestPoint)
    val actions = remember(input) { PadActions(InputPadSink(input) { x, y -> currentGuestPoint(x, y) }) }
    var profile by remember { mutableStateOf(store.active(vmId)) }
    var dirty by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var area by remember { mutableStateOf(IntSize.Zero) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    var bindTarget by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var pickTouch by remember { mutableStateOf<((Float, Float) -> Unit)?>(null) }
    var nameDialog by remember { mutableStateOf<String?>(null) }   // "new" or "rename"
    var confirmDelete by remember { mutableStateOf(false) }

    val latestProfile by rememberUpdatedState(profile)
    val latestDirty by rememberUpdatedState(dirty)
    fun flush() { if (dirty && !profile.builtIn) store.save(profile); dirty = false }
    fun change(p: PadProfile) { profile = p; dirty = true }
    fun toast(id: Int, vararg args: Any) = Toast.makeText(ctx, ctx.getString(id, *args), Toast.LENGTH_SHORT).show()

    // changes are written shortly after the last one, and when the editor or the controls go away
    LaunchedEffect(profile, dirty) { if (dirty) { delay(600); flush() } }
    DisposableEffect(actions) {
        onDispose {
            if (latestDirty && !latestProfile.builtIn) store.save(latestProfile)
            actions.releaseAll()
        }
    }

    fun pick(p: PadProfile) {
        flush(); actions.releaseAll()
        store.setActive(vmId, p.id); profile = p; selectedId = null; bindTarget = null; pickTouch = null
        // the shipped layout is read-only: to change it the person taps the pencil again, which makes a copy
        if (p.builtIn) editing = false
    }
    fun startEditing() {
        actions.releaseAll()
        // the shipped layout is never changed: editing it makes a copy that this game then uses
        if (profile.builtIn) {
            val c = store.duplicate(profile)
            store.setActive(vmId, c.id); profile = c
            toast(R.string.pad_copied, c.name)
        }
        editing = true
    }
    fun stopEditing() { flush(); editing = false; selectedId = null; bindTarget = null; pickTouch = null }

    val selected = profile.element(selectedId)
    fun update(e: PadElement) = change(profile.replace(e.sanitized()))

    Box(
        Modifier.fillMaxSize()
            .onGloballyPositioned { origin = it.positionInWindow() }
            .onSizeChanged { area = it },
    ) {
        if (editing) {
            // the guest is not used while editing: this swallows every touch that no element or panel takes
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f))
                    .pointerInput(Unit) { detectTapGestures { selectedId = null } }
                    .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Final).changes.forEach { it.consume() } } },
            )
        }
        if (area.width > 0 && area.height > 0) {
            val minSide = min(area.width, area.height).toFloat()
            for (el in profile.elements) key(el.id) {
                ElementView(
                    el = el, editing = editing, selected = el.id == selectedId, area = area, minSide = minSide,
                    alpha = profile.opacity * el.opacity, actions = actions,
                    onSelect = { selectedId = el.id },
                    onChange = { update(it) },
                )
            }
        }
        if (editing) {
            TouchMarkers(profile, selectedId, origin, guestBoundsInWindow, area)
            EditorToolbar(
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp, start = 6.dp, end = 6.dp),
                profile = profile, profiles = store.all(), activeUses = store.usedBy(profile.id),
                onPick = { pick(it) },
                onNew = { nameDialog = "new" },
                onDuplicate = { flush(); val c = store.duplicate(profile); pick(c); toast(R.string.pad_duplicated, c.name) },
                onRename = { nameDialog = "rename" },
                onDelete = { confirmDelete = true },
                onImport = {
                    importProfile { text ->
                        val added = store.import(text)
                        if (added.isEmpty()) toast(R.string.pad_import_bad)
                        else { pick(added.first()); toast(R.string.pad_imported, added.first().name) }
                    }
                },
                onExport = {
                    flush()
                    val safe = profile.name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").trim().ifEmpty { "profile" }
                    exportProfile("$safe.aepad.json", store.export(profile))
                },
                onOpacity = { change(profile.copy(opacity = it)) },
                onAdd = { e -> change(profile.add(e)); selectedId = e.id },
                onDone = { stopEditing() },
            )
            if (selected != null) {
                PropertiesPanel(
                    modifier = Modifier.align(if (selected.cx > 0.5f) Alignment.CenterStart else Alignment.CenterEnd)
                        .padding(top = 56.dp, start = 6.dp, end = 6.dp, bottom = 6.dp),
                    el = selected,
                    onChange = { update(it) },
                    onBind = { slot -> bindTarget = selected.id to slot },
                    onDuplicate = {
                        val c = selected.copy(id = PadElement.newId(), cx = (selected.cx + 0.05f).coerceAtMost(1f), cy = (selected.cy + 0.07f).coerceAtMost(1f))
                        change(profile.add(c)); selectedId = c.id
                    },
                    onDelete = { change(profile.remove(selected.id)); selectedId = null },
                    onClose = { selectedId = null },
                )
            }
        } else {
            Row(
                Modifier.align(Alignment.TopCenter).padding(top = 4.dp)
                    .background(Color.Black.copy(alpha = 0.35f), RoundedCornerShape(20.dp)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { startEditing() }, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Rounded.Edit, stringResource(R.string.pad_edit), tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onClose, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Rounded.Close, stringResource(R.string.vi_close), tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.size(18.dp))
                }
            }
        }

        if (editing) pickTouch?.let { onPicked ->
            TouchPicker(origin, guestBoundsInWindow, area, onPicked = { fx, fy -> pickTouch = null; onPicked(fx, fy) }, onCancel = { pickTouch = null })
        }
    }

    // ---- dialogs ----

    bindTarget?.let { (elementId, slot) ->
        val el = profile.element(elementId)
        if (el != null) BindingDialog(
            current = el.slotBindings().getOrNull(slot) ?: PadBinding.NONE,
            onPick = { b -> update(el.withBinding(slot, b)); bindTarget = null },
            onPickTouch = {
                bindTarget = null
                pickTouch = { fx, fy -> profile.element(elementId)?.let { cur -> update(cur.withBinding(slot, PadBinding.touch(fx, fy))) } }
            },
            onDismiss = { bindTarget = null },
        )
    }
    nameDialog?.let { mode ->
        val rename = mode == "rename"
        TextInputDialog(
            title = stringResource(if (rename) R.string.pad_rename else R.string.pad_new),
            initial = if (rename) profile.name else "",
            onConfirm = { text ->
                nameDialog = null
                if (rename) { flush(); store.rename(profile.id, text); store.find(profile.id)?.let { profile = it } }
                else pick(store.create(text.ifBlank { ctx.getString(R.string.pad_profile_default_name) }))
            },
            onDismiss = { nameDialog = null },
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.pad_delete_title, profile.name)) },
            text = { Text(stringResource(R.string.pad_delete_text, store.usedBy(profile.id))) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    val id = profile.id
                    dirty = false
                    if (store.delete(id)) { actions.releaseAll(); pick(store.active(vmId)) }
                }) { Text(stringResource(R.string.pad_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.pad_cancel)) } },
        )
    }
}

// ---------------------------------------------------------------------------------------------------------------------------------
// elements
// ---------------------------------------------------------------------------------------------------------------------------------

/** One element on the screen: in play it takes fingers and drives its bindings, in the editor it can be selected, moved and resized. */
@Composable
private fun ElementView(
    el: PadElement, editing: Boolean, selected: Boolean, area: IntSize, minSide: Float, alpha: Float,
    actions: PadActions, onSelect: () -> Unit, onChange: (PadElement) -> Unit,
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val heightPx = el.size * minSide
    val widthPx = heightPx * el.aspect
    var pressed by remember { mutableStateOf(false) }
    var latched by remember { mutableStateOf(false) }
    var dirs by remember { mutableStateOf(listOf(false, false, false, false)) }
    var thumb by remember { mutableStateOf(Offset.Zero) }
    val cur by rememberUpdatedState(el)
    val commit by rememberUpdatedState(onChange)

    // an element that goes away (or the editor opening) lets go of whatever it holds
    DisposableEffect(el.id) { onDispose { owners(cur).forEach { actions.releaseOwner(it) } } }
    LaunchedEffect(editing) { if (editing) { pressed = false; latched = false; dirs = listOf(false, false, false, false); thumb = Offset.Zero } }

    val base = Modifier
        .offset { IntOffset((el.cx * area.width - widthPx / 2f).roundToInt(), (el.cy * area.height - heightPx / 2f).roundToInt()) }
        .size(with(density) { widthPx.toDp() }, with(density) { heightPx.toDp() })
        .alpha(if (editing) maxOf(alpha, 0.5f) else alpha)
    val input = if (editing) {
        Modifier
            .pointerInput(el.id) { detectTapGestures { onSelect() } }
            .pointerInput(el.id) {
                detectDragGestures(onDragStart = { onSelect() }) { change, drag ->
                    change.consume()
                    val e = cur
                    commit(e.copy(cx = (e.cx + drag.x / area.width).coerceIn(0f, 1f), cy = (e.cy + drag.y / area.height).coerceIn(0f, 1f)))
                }
            }
    } else when (el.kind) {
        PadKind.BUTTON -> Modifier.pointerInput(el) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                val b = el.slotBindings()[0]
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                if (el.toggle) { latched = !latched; actions.set(el.id, b, latched) } else { pressed = true; actions.set(el.id, b, true) }
                try {
                    do {
                        val ev = awaitPointerEvent()
                        ev.changes.filter { it.id == down.id }.forEach { it.consume() }
                    } while (ev.changes.any { it.id == down.id && it.pressed })
                } finally {
                    if (!el.toggle) { pressed = false; actions.set(el.id, b, false) }
                }
            }
        }
        PadKind.DPAD -> Modifier.pointerInput(el) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                val binds = el.slotBindings()
                val held = BooleanArray(4)
                fun track(pos: Offset) {
                    val d = PadGeometry.directions(pos.x - size.width / 2f, pos.y - size.height / 2f, size.width * 0.1f)
                    for (i in 0..3) if (d[i] != held[i]) { held[i] = d[i]; actions.set("${el.id}:$i", binds[i], d[i]) }
                    dirs = held.toList()
                }
                try {
                    track(down.position)
                    do {
                        val ev = awaitPointerEvent()
                        ev.changes.firstOrNull { it.id == down.id }?.let { c -> if (c.pressed) { c.consume(); track(c.position) } }
                    } while (ev.changes.any { it.id == down.id && it.pressed })
                } finally {
                    for (i in 0..3) if (held[i]) { held[i] = false; actions.set("${el.id}:$i", binds[i], false) }
                    dirs = listOf(false, false, false, false)
                }
            }
        }
        PadKind.STICK -> Modifier.pointerInput(el) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                val binds = el.slotBindings()
                val held = BooleanArray(4)
                fun track(pos: Offset) {
                    val (x, y) = PadGeometry.stick(pos.x, pos.y, size.width.toFloat())
                    thumb = Offset(x, y)
                    when (el.stickMode) {
                        StickMode.LEFT -> actions.axes(mapOf(GamepadProtocol.ABS_X to GamepadProtocol.stick(x), GamepadProtocol.ABS_Y to GamepadProtocol.stick(y)))
                        StickMode.RIGHT -> actions.axes(mapOf(GamepadProtocol.ABS_Z to GamepadProtocol.stick(x), GamepadProtocol.ABS_RZ to GamepadProtocol.stick(y)))
                        StickMode.DPAD, StickMode.KEYS -> {
                            val d = PadGeometry.directions(x, y, 0.4f)
                            for (i in 0..3) if (d[i] != held[i]) {
                                held[i] = d[i]
                                actions.set("${el.id}:$i", if (el.stickMode == StickMode.DPAD) PadBinding.dpad(i) else binds[i], d[i])
                            }
                        }
                    }
                }
                try {
                    track(down.position)
                    do {
                        val ev = awaitPointerEvent()
                        ev.changes.firstOrNull { it.id == down.id }?.let { c -> if (c.pressed) { c.consume(); track(c.position) } }
                    } while (ev.changes.any { it.id == down.id && it.pressed })
                } finally {
                    thumb = Offset.Zero
                    when (el.stickMode) {
                        StickMode.LEFT -> actions.axes(mapOf(GamepadProtocol.ABS_X to 0, GamepadProtocol.ABS_Y to 0))
                        StickMode.RIGHT -> actions.axes(mapOf(GamepadProtocol.ABS_Z to 0, GamepadProtocol.ABS_RZ to 0))
                        else -> for (i in 0..3) if (held[i]) {
                            held[i] = false
                            actions.set("${el.id}:$i", if (el.stickMode == StickMode.DPAD) PadBinding.dpad(i) else binds[i], false)
                        }
                    }
                }
            }
        }
    }

    Box(base.then(input).semantics { contentDescription = el.label.ifEmpty { el.kind.name } }) {
        when (el.kind) {
            PadKind.BUTTON -> ButtonFace(el, pressed || latched)
            PadKind.DPAD -> DpadFace(dirs)
            PadKind.STICK -> StickFace(thumb)
        }
        if (editing && selected) {
            val outline = when {
                el.kind == PadKind.STICK || (el.kind == PadKind.BUTTON && el.shape == PadShape.CIRCLE) -> CircleShape
                el.kind == PadKind.BUTTON && el.shape == PadShape.SQUARE -> RoundedCornerShape(6.dp)
                else -> RoundedCornerShape(14.dp)
            }
            Box(Modifier.fillMaxSize().border(2.dp, PadSelect, outline))
            // the corner that resizes: dragging it grows or shrinks the element, keeping its proportions
            Box(
                Modifier.align(Alignment.BottomEnd).size(26.dp).background(PadSelect, CircleShape)
                    .pointerInput(el.id) {
                        detectDragGestures { change, drag ->
                            change.consume()
                            val e = cur
                            val grow = (drag.x / e.aspect + drag.y) / 2f / minSide
                            commit(e.copy(size = e.size + grow))
                        }
                    },
            )
        }
    }
}

@Composable
private fun ButtonFace(el: PadElement, lit: Boolean) {
    val density = LocalDensity.current
    val shape = when (el.shape) {
        PadShape.CIRCLE -> CircleShape
        PadShape.ROUNDED -> RoundedCornerShape(24)
        PadShape.SQUARE -> RoundedCornerShape(6.dp)
    }
    Box(
        Modifier.fillMaxSize().background(if (lit) PadBlue.copy(alpha = 0.9f) else PadFace, shape).border(1.dp, PadEdge, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (el.label.isNotEmpty()) {
            // the text scales with the button but never gets unreadable or huge
            BoxWithSize { w, h ->
                val px = min(w, h) * 0.34f
                Text(el.label, color = Color.White, fontSize = with(density) { px.toSp() }.value.coerceIn(9f, 26f).sp, maxLines = 1, fontWeight = FontWeight.Medium)
            }
        }
    }
}

/** Gives its content the size of this box in pixels (for text that follows the size of the button). */
@Composable
private fun BoxWithSize(content: @Composable (Float, Float) -> Unit) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    Box(Modifier.fillMaxSize().onSizeChanged { size = it }, contentAlignment = Alignment.Center) {
        if (size.width > 0) content(size.width.toFloat(), size.height.toFloat())
    }
}

@Composable
private fun DpadFace(dirs: List<Boolean>) {
    Canvas(Modifier.fillMaxSize()) {
        val s = size.minDimension
        val arm = s / 3f
        val r = CornerRadius(arm * 0.3f)
        val sc = Size(arm, arm)
        drawRoundRect(PadFace, Offset(arm, 0f), Size(arm, s), r)
        drawRoundRect(PadFace, Offset(0f, arm), Size(s, arm), r)
        drawRoundRect(PadEdge, Offset(arm, 0f), Size(arm, s), r, style = Stroke(1.dp.toPx()))
        drawRoundRect(PadEdge, Offset(0f, arm), Size(s, arm), r, style = Stroke(1.dp.toPx()))
        val spots = listOf(Offset(arm, 0f), Offset(arm, 2 * arm), Offset(0f, arm), Offset(2 * arm, arm))
        for (i in 0..3) {
            if (dirs[i]) drawRoundRect(PadBlue.copy(alpha = 0.9f), spots[i], sc, r)
            arrow(Offset(spots[i].x + arm / 2, spots[i].y + arm / 2), i, arm * 0.2f, if (dirs[i]) Color.White else Color.White.copy(alpha = 0.75f))
        }
    }
}

private fun DrawScope.arrow(c: Offset, dir: Int, r: Float, color: Color) {
    val p = Path()
    when (dir) {
        0 -> { p.moveTo(c.x, c.y - r); p.lineTo(c.x - r, c.y + r * 0.6f); p.lineTo(c.x + r, c.y + r * 0.6f) }
        1 -> { p.moveTo(c.x, c.y + r); p.lineTo(c.x - r, c.y - r * 0.6f); p.lineTo(c.x + r, c.y - r * 0.6f) }
        2 -> { p.moveTo(c.x - r, c.y); p.lineTo(c.x + r * 0.6f, c.y - r); p.lineTo(c.x + r * 0.6f, c.y + r) }
        else -> { p.moveTo(c.x + r, c.y); p.lineTo(c.x - r * 0.6f, c.y - r); p.lineTo(c.x - r * 0.6f, c.y + r) }
    }
    p.close()
    drawPath(p, color)
}

@Composable
private fun StickFace(thumb: Offset) {
    Canvas(Modifier.fillMaxSize()) {
        val r = size.minDimension / 2f
        val c = Offset(size.width / 2f, size.height / 2f)
        drawCircle(Color.White.copy(alpha = 0.10f), r, c)
        drawCircle(PadEdge, r - 0.5.dp.toPx(), c, style = Stroke(1.dp.toPx()))
        val t = Offset(c.x + thumb.x * r * 0.55f, c.y + thumb.y * r * 0.55f)
        drawCircle(PadBlue.copy(alpha = if (thumb == Offset.Zero) 0.5f else 0.92f), r * 0.42f, t)
    }
}

// ---------------------------------------------------------------------------------------------------------------------------------
// editor: toolbar
// ---------------------------------------------------------------------------------------------------------------------------------

@Composable
private fun EditorToolbar(
    modifier: Modifier, profile: PadProfile, profiles: List<PadProfile>, activeUses: Int,
    onPick: (PadProfile) -> Unit, onNew: () -> Unit, onDuplicate: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit,
    onImport: () -> Unit, onExport: () -> Unit, onOpacity: (Float) -> Unit, onAdd: (PadElement) -> Unit, onDone: () -> Unit,
) {
    var profileMenu by remember { mutableStateOf(false) }
    var addMenu by remember { mutableStateOf(false) }
    Surface(modifier, color = PadPanel, shape = RoundedCornerShape(14.dp)) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box {
                OutlinedButton(onClick = { profileMenu = true }) {
                    Text(profile.name, maxLines = 1, modifier = Modifier.widthIn(max = 160.dp))
                    Icon(Icons.Rounded.ArrowDropDown, null)
                }
                DropdownMenu(expanded = profileMenu, onDismissRequest = { profileMenu = false }) {
                    for (p in profiles) DropdownMenuItem(
                        text = { Text((if (p.id == profile.id) "✓ " else "    ") + p.name) },
                        onClick = { profileMenu = false; if (p.id != profile.id) onPick(p) },
                    )
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text(stringResource(R.string.pad_new)) }, onClick = { profileMenu = false; onNew() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pad_duplicate)) }, onClick = { profileMenu = false; onDuplicate() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pad_rename)) }, onClick = { profileMenu = false; onRename() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pad_delete)) }, onClick = { profileMenu = false; onDelete() })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text(stringResource(R.string.pad_import)) }, onClick = { profileMenu = false; onImport() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pad_export)) }, onClick = { profileMenu = false; onExport() })
                    if (activeUses > 1) {
                        HorizontalDivider()
                        Text(stringResource(R.string.pad_shared_note, activeUses), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                    }
                }
            }
            Box {
                OutlinedButton(onClick = { addMenu = true }) {
                    Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                    Text(stringResource(R.string.pad_add))
                }
                DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.pad_add_button)) }, onClick = { addMenu = false; onAdd(PadElement.button("A", PadBinding.pad(GamepadProtocol.BTN_A), 0.5f, 0.5f)) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pad_add_dpad)) }, onClick = { addMenu = false; onAdd(PadElement.dpad(0.5f, 0.5f)) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pad_add_left_stick)) }, onClick = { addMenu = false; onAdd(PadElement.stick(StickMode.LEFT, 0.5f, 0.5f)) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pad_add_right_stick)) }, onClick = { addMenu = false; onAdd(PadElement.stick(StickMode.RIGHT, 0.5f, 0.5f)) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.pad_add_keys_stick)) }, onClick = { addMenu = false; onAdd(PadElement.stick(StickMode.KEYS, 0.5f, 0.5f)) })
                }
            }
            Text(stringResource(R.string.pad_opacity), color = Color.White, fontSize = 12.sp)
            Slider(
                profile.opacity, { onOpacity(it.coerceIn(PadProfile.MIN_OPACITY, 1f)) }, valueRange = PadProfile.MIN_OPACITY..1f,
                modifier = Modifier.width(110.dp).semantics { contentDescription = "Opacity" },
            )
            IconButton(onClick = onDone) { Icon(Icons.Rounded.Check, stringResource(R.string.pad_done), tint = PadSelect) }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------------------
// editor: properties of the selected element
// ---------------------------------------------------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PropertiesPanel(
    modifier: Modifier, el: PadElement, onChange: (PadElement) -> Unit, onBind: (Int) -> Unit,
    onDuplicate: () -> Unit, onDelete: () -> Unit, onClose: () -> Unit,
) {
    Surface(modifier.width(250.dp), color = PadPanel, shape = RoundedCornerShape(14.dp)) {
        Column(
            Modifier.heightIn(max = 330.dp).verticalScroll(rememberScrollState()).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(when (el.kind) { PadKind.BUTTON -> R.string.pad_kind_button; PadKind.DPAD -> R.string.pad_kind_dpad; PadKind.STICK -> R.string.pad_kind_stick }),
                    color = Color.White, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDuplicate, modifier = Modifier.size(34.dp)) { Icon(Icons.Rounded.ContentCopy, stringResource(R.string.pad_duplicate), tint = Color.White, modifier = Modifier.size(18.dp)) }
                IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) { Icon(Icons.Rounded.Delete, stringResource(R.string.pad_remove), tint = Color.White, modifier = Modifier.size(18.dp)) }
                IconButton(onClick = onClose, modifier = Modifier.size(34.dp)) { Icon(Icons.Rounded.Close, stringResource(R.string.vi_close), tint = Color.White, modifier = Modifier.size(18.dp)) }
            }
            if (el.kind == PadKind.BUTTON) {
                OutlinedTextField(
                    value = el.label, onValueChange = { onChange(el.copy(label = it.take(PadElement.MAX_LABEL))) },
                    label = { Text(stringResource(R.string.pad_label)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(el.shape == PadShape.CIRCLE, { onChange(el.copy(shape = PadShape.CIRCLE)) }, { Text(stringResource(R.string.pad_shape_circle)) })
                    FilterChip(el.shape == PadShape.ROUNDED, { onChange(el.copy(shape = PadShape.ROUNDED)) }, { Text(stringResource(R.string.pad_shape_rounded)) })
                    FilterChip(el.shape == PadShape.SQUARE, { onChange(el.copy(shape = PadShape.SQUARE)) }, { Text(stringResource(R.string.pad_shape_square)) })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.pad_toggle), color = Color.White, modifier = Modifier.weight(1f), fontSize = 14.sp)
                    Switch(el.toggle, { onChange(el.copy(toggle = it)) })
                }
            }
            if (el.kind == PadKind.STICK) {
                Text(stringResource(R.string.pad_stick_sends), color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(el.stickMode == StickMode.LEFT, { onChange(el.withStickMode(StickMode.LEFT)) }, { Text(stringResource(R.string.pad_stick_left)) })
                    FilterChip(el.stickMode == StickMode.RIGHT, { onChange(el.withStickMode(StickMode.RIGHT)) }, { Text(stringResource(R.string.pad_stick_right)) })
                    FilterChip(el.stickMode == StickMode.DPAD, { onChange(el.withStickMode(StickMode.DPAD)) }, { Text(stringResource(R.string.pad_stick_dpad)) })
                    FilterChip(el.stickMode == StickMode.KEYS, { onChange(el.withStickMode(StickMode.KEYS)) }, { Text(stringResource(R.string.pad_stick_keys)) })
                }
            }
            LabeledSlider(stringResource(R.string.pad_size), el.size, PadElement.MIN_SIZE..PadElement.MAX_SIZE) { onChange(el.copy(size = it)) }
            if (el.kind == PadKind.BUTTON) LabeledSlider(stringResource(R.string.pad_width), el.aspect, PadElement.MIN_ASPECT..PadElement.MAX_ASPECT) { onChange(el.copy(aspect = it)) }
            LabeledSlider(stringResource(R.string.pad_opacity), el.opacity, PadElement.MIN_OPACITY..1f) { onChange(el.copy(opacity = it)) }

            if (el.slots > 0) {
                HorizontalDivider(color = Color.White.copy(alpha = 0.2f))
                Text(stringResource(if (el.kind == PadKind.BUTTON) R.string.pad_action else R.string.pad_actions), color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                val binds = el.slotBindings()
                for (i in 0 until el.slots) {
                    OutlinedButton(onClick = { onBind(i) }, modifier = Modifier.fillMaxWidth()) {
                        if (el.slots == 4) Text(PadChoices.directionNames[i] + "  ", fontWeight = FontWeight.Bold)
                        Text(bindingText(binds[i]), maxLines = 1, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color.White, fontSize = 13.sp, modifier = Modifier.width(64.dp), maxLines = 1)
        Slider(value.coerceIn(range.start, range.endInclusive), { onChange(it.coerceIn(range.start, range.endInclusive)) }, valueRange = range, modifier = Modifier.weight(1f).semantics { contentDescription = label })
    }
}

/** "Gamepad · A", "Keyboard · W" ... for a binding; "Not set" for none. */
@Composable
private fun bindingText(b: PadBinding): String {
    if (b.isNone) return stringResource(R.string.pad_not_set)
    val kind = stringResource(when (b.kind) {
        BindKind.PAD -> R.string.pad_bind_pad
        BindKind.DPAD -> R.string.pad_bind_dpad
        BindKind.TRIGGER -> R.string.pad_bind_trigger
        BindKind.KEY -> R.string.pad_bind_key
        BindKind.TOUCH -> R.string.pad_bind_touch
        BindKind.NONE -> R.string.pad_bind_none
    })
    return "$kind · ${PadChoices.name(b)}"
}

// ---------------------------------------------------------------------------------------------------------------------------------
// editor: dialogs
// ---------------------------------------------------------------------------------------------------------------------------------

/** Picks what an element does: a button of the guest's gamepad, a D-pad direction, a trigger, a keyboard key, a point on the screen, or nothing. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BindingDialog(current: PadBinding, onPick: (PadBinding) -> Unit, onPickTouch: () -> Unit, onDismiss: () -> Unit) {
    var category by remember { mutableStateOf(if (current.kind == BindKind.NONE) BindKind.PAD else current.kind) }
    val categories = listOf(
        BindKind.PAD to R.string.pad_bind_pad, BindKind.DPAD to R.string.pad_bind_dpad, BindKind.TRIGGER to R.string.pad_bind_trigger,
        BindKind.KEY to R.string.pad_bind_key, BindKind.TOUCH to R.string.pad_bind_touch, BindKind.NONE to R.string.pad_bind_none,
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.pad_choose_action)) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((k, label) in categories) FilterChip(category == k, { category = k; if (k == BindKind.NONE) onPick(PadBinding.NONE) }, { Text(stringResource(label)) })
                }
                HorizontalDivider()
                when (category) {
                    BindKind.PAD -> FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((name, code) in PadChoices.padButtons) FilterChip(current == PadBinding.pad(code), { onPick(PadBinding.pad(code)) }, { Text(name) })
                    }
                    BindKind.DPAD -> FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((name, dir) in PadChoices.dpadDirections) FilterChip(current == PadBinding.dpad(dir), { onPick(PadBinding.dpad(dir)) }, { Text(name) })
                    }
                    BindKind.TRIGGER -> FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(current == PadBinding.trigger(true), { onPick(PadBinding.trigger(true)) }, { Text("L2") })
                        FilterChip(current == PadBinding.trigger(false), { onPick(PadBinding.trigger(false)) }, { Text("R2") })
                    }
                    BindKind.KEY -> for ((group, keys) in PadChoices.keyGroups) {
                        Text(group, style = MaterialTheme.typography.labelMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for ((name, code) in keys) FilterChip(current == PadBinding.key(code), { onPick(PadBinding.key(code)) }, { Text(name) })
                        }
                    }
                    BindKind.TOUCH -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.pad_touch_help), style = MaterialTheme.typography.bodyMedium)
                        if (current.kind == BindKind.TOUCH) Text(stringResource(R.string.pad_touch_now, PadChoices.name(current)), style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = onPickTouch) { Text(stringResource(R.string.pad_touch_pick)) }
                    }
                    BindKind.NONE -> Unit
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.pad_cancel)) } },
    )
}

@Composable
private fun TextInputDialog(title: String, initial: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it.take(PadProfile.MAX_NAME) }, singleLine = true,
                label = { Text(stringResource(R.string.pad_profile_name)) }, modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(text.trim()) }) { Text(stringResource(R.string.pad_ok)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.pad_cancel)) } },
    )
}

// ---------------------------------------------------------------------------------------------------------------------------------
// editor: points on the guest screen
// ---------------------------------------------------------------------------------------------------------------------------------

/** The guest view's rectangle in this overlay's own coordinates, or the whole overlay while the guest view's place is unknown. */
private fun guestRect(origin: Offset, bounds: () -> Rect?, area: IntSize): Rect =
    bounds()?.translate(-origin.x, -origin.y)?.takeIf { it.width > 1f && it.height > 1f } ?: Rect(0f, 0f, area.width.toFloat(), area.height.toFloat())

/** Crosshairs where elements hold a finger on the guest screen, so the person can see (and tell apart) what they have set up. */
@Composable
private fun TouchMarkers(profile: PadProfile, selectedId: String?, origin: Offset, bounds: () -> Rect?, area: IntSize) {
    val spots = profile.elements.flatMap { el -> el.slotBindings().filter { it.kind == BindKind.TOUCH }.map { el.id to it } }
    if (spots.isEmpty()) return
    Canvas(Modifier.fillMaxSize()) {
        val g = guestRect(origin, bounds, area)
        for ((id, b) in spots) {
            val c = Offset(g.left + b.x * g.width, g.top + b.y * g.height)
            val color = if (id == selectedId) PadSelect else Color.White.copy(alpha = 0.7f)
            drawCircle(color, 14.dp.toPx(), c, style = Stroke(2.dp.toPx()))
            drawLine(color, Offset(c.x - 20.dp.toPx(), c.y), Offset(c.x + 20.dp.toPx(), c.y), 1.5.dp.toPx())
            drawLine(color, Offset(c.x, c.y - 20.dp.toPx()), Offset(c.x, c.y + 20.dp.toPx()), 1.5.dp.toPx())
        }
    }
}

/** A tap anywhere inside the guest screen's frame chooses the point (as fractions of the frame); everything else is held back from the guest. */
@Composable
private fun TouchPicker(origin: Offset, bounds: () -> Rect?, area: IntSize, onPicked: (Float, Float) -> Unit, onCancel: () -> Unit) {
    val g = guestRect(origin, bounds, area)
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f))
            .pointerInput(g) {
                detectTapGestures { p ->
                    onPicked(((p.x - g.left) / g.width).coerceIn(0f, 1f), ((p.y - g.top) / g.height).coerceIn(0f, 1f))
                }
            }
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Final).changes.forEach { it.consume() } } },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            drawRect(PadSelect, g.topLeft, Size(g.width, g.height), style = Stroke(2.dp.toPx()))
        }
        Surface(Modifier.align(Alignment.Center).padding(16.dp), color = PadPanel, shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.pad_touch_tap), color = Color.White)
                TextButton(onClick = onCancel) { Text(stringResource(R.string.pad_cancel)) }
            }
        }
    }
}
