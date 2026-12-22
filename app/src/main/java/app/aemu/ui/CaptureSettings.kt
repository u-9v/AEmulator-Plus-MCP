/* Added for AEmulator Plus. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.aemu.R
import app.aemu.core.CaptureLocation
import app.aemu.core.CaptureLocation.Kind
import app.aemu.core.CaptureLocation.Mode

/**
 * App settings (not the machine's): where screenshots, or screen recordings, are saved. One row per [kind]; a tap opens the choice
 * between the phone's folder (default), the machine's own card folder, and a folder of the person's own.
 */
@Composable
fun CaptureLocationSetting(kind: Kind) {
    val ctx = LocalContext.current
    var choice by remember { mutableStateOf(CaptureLocation.get(ctx, kind)) }
    var open by remember { mutableStateOf(false) }
    val shot = kind == Kind.SCREENSHOT
    val phone = "/sdcard/${kind.phoneRel}"
    val guest = "AEmulator/<${stringResource(R.string.cap_machine)}>/${kind.guestRel}"

    ListItem(
        headlineContent = { Text(stringResource(if (shot) R.string.cap_screenshots_title else R.string.cap_videos_title)) },
        supportingContent = {
            Text(when (choice.mode) {
                Mode.PHONE -> phone
                Mode.GUEST -> guest
                Mode.CUSTOM -> CaptureLocation.normalize(choice.path).ifEmpty { stringResource(R.string.cap_custom_empty) }
            })
        },
        leadingContent = { Icon(if (shot) Icons.Rounded.Image else Icons.Rounded.Videocam, null, tint = MaterialTheme.colorScheme.primary) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth().clickable { open = true },
    )
    if (open) CaptureLocationDialog(kind, choice, phone, guest,
        onDismiss = { open = false },
        onSave = { c -> choice = c; open = false; runCatching { CaptureLocation.set(ctx, kind, c) } })
}

@Composable
private fun CaptureLocationDialog(kind: Kind, initial: CaptureLocation.Choice, phone: String, guest: String,
                                  onDismiss: () -> Unit, onSave: (CaptureLocation.Choice) -> Unit) {
    var mode by remember { mutableStateOf(initial.mode) }
    var path by remember { mutableStateOf(initial.path) }
    // press and hold a folder in the browser to take it; a picked file stands for the folder it is in
    val picker = rememberFilePicker(multiple = true, folders = true) { uris ->
        val f = uris.firstOrNull()?.takeIf { it.scheme == "file" }?.path?.let { java.io.File(it) }
        if (f != null) { path = (if (f.isDirectory) f else f.parentFile ?: f).path; mode = Mode.CUSTOM }
    }
    val canSave = mode != Mode.CUSTOM || CaptureLocation.normalize(path).isNotEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (kind == Kind.SCREENSHOT) R.string.cap_screenshots_title else R.string.cap_videos_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ModeRow(mode == Mode.PHONE, stringResource(R.string.cap_mode_phone), phone) { mode = Mode.PHONE }
                ModeRow(mode == Mode.GUEST, stringResource(R.string.cap_mode_guest), guest) { mode = Mode.GUEST }
                ModeRow(mode == Mode.CUSTOM, stringResource(R.string.cap_mode_custom), null) { mode = Mode.CUSTOM }
                if (mode == Mode.CUSTOM) {
                    Spacer(Modifier.height(4.dp))
                    OutlinedTextField(
                        value = path, onValueChange = { path = it }, singleLine = true,
                        label = { Text(stringResource(R.string.cap_custom_label)) },
                        placeholder = { Text("/sdcard/${kind.phoneRel}") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(onClick = { picker.launch() }) { Text(stringResource(R.string.cap_browse)) }
                    Text(stringResource(R.string.cap_custom_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.cap_fallback_note), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(enabled = canSave, onClick = { onSave(CaptureLocation.Choice(mode, path.trim())) }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun ModeRow(selected: Boolean, title: String, sub: String?, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.RadioButton, onClick = onClick).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Start) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
