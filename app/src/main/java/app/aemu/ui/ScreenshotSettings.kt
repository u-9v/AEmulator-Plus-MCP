/* Added for AEmulator Plus X, 2026-12-17: choosing where the screenshots of a machine are saved.
 * GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.aemu.R
import app.aemu.core.ScreenshotDest

/**
 * The VM settings row: where the screenshots of this machine are saved.
 *
 * [value] is [app.aemu.core.VmSettings.screenshotDir], [romDir] the card folder of the machine
 * ("<name> (<id>)"), which is where the screenshots go by default (issue #217). Besides that, the
 * phone's public "Pictures", the machine's own folder inside the app and a folder of the person's
 * own choosing can be used.
 */
@Composable
fun VmScreenshotSetting(value: String, romDir: String, onChange: (String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    val where = ScreenshotDest.normalize(value)
    val sub = when {
        where == ScreenshotDest.OFF -> stringResource(R.string.shot_off_sub)
        where == ScreenshotDest.MACHINE -> stringResource(R.string.shot_machine_sub)
        where == ScreenshotDest.PUBLIC -> stringResource(R.string.shot_public_sub)
        where == ScreenshotDest.DEFAULT -> stringResource(R.string.shot_app_sub)
        where == ScreenshotDest.CARD -> stringResource(R.string.shot_card_sub, romDir)
        else -> stringResource(R.string.shot_sub, ScreenshotDest.picturesRelative(value) ?: ScreenshotDest.DEFAULT_FOLDER)
    }
    Box {
        ListItem(
            headlineContent = { Text(stringResource(R.string.shot_title)) },
            supportingContent = { Text(sub) },
            leadingContent = { Icon(Icons.Rounded.PhotoCamera, null) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.clickable { menu = true },
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            fun pick(v: String) { menu = false; onChange(v) }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.shot_app)) },
                onClick = { pick(ScreenshotDest.DEFAULT) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.shot_card)) },
                onClick = { pick(ScreenshotDest.CARD) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.shot_public)) },
                onClick = { pick(ScreenshotDest.PUBLIC) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.shot_machine)) },
                onClick = { pick(ScreenshotDest.MACHINE) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.shot_choose)) },
                onClick = { menu = false; naming = true },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.shot_off)) },
                onClick = { pick(ScreenshotDest.OFF) },
            )
        }
    }
    if (naming) {
        var typed by remember { mutableStateOf(ScreenshotDest.picturesRelative(value) ?: "") }
        AlertDialog(
            onDismissRequest = { naming = false },
            title = { Text(stringResource(R.string.shot_choose)) },
            text = {
                Column {
                    OutlinedTextField(
                        value = typed,
                        onValueChange = { typed = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.shot_folder_label)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        stringResource(R.string.shot_folder_hint),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    naming = false
                    val clean = ScreenshotDest.normalize(typed)
                    if (clean != ScreenshotDest.OFF && clean != ScreenshotDest.CARD && clean != ScreenshotDest.MACHINE && clean != ScreenshotDest.PUBLIC) onChange(clean)
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = {
                TextButton(onClick = { naming = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
