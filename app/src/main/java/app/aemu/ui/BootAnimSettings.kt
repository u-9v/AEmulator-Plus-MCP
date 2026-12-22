/* Added for AEmulator Plus, 2026-12-19: importing a custom boot animation zip in the VM settings (see CustomBootAnimation). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.aemu.R
import app.aemu.core.CustomBootAnimation
import app.aemu.core.VmPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The zip is copied to [dest] when it is a boot animation; null when it is, else what is wrong with it. */
private suspend fun storeBootAnim(ctx: Context, uri: Uri, dest: File): String? = withContext(Dispatchers.IO) {
    val part = File(dest.parentFile, dest.name + ".check")
    runCatching {
        val input = ctx.contentResolver.openInputStream(uri) ?: return@runCatching "the file cannot be opened"
        // save() validates; its own failure carries no reason, so the reason is asked of the copy it leaves out
        val ok = input.use { CustomBootAnimation.save(it, dest) }
        if (ok) null else {
            ctx.contentResolver.openInputStream(uri)?.use { i -> part.outputStream().use { o -> i.copyTo(o) } }
            CustomBootAnimation.problem(part) ?: "too big or unreadable"
        }
    }.getOrElse { it.message ?: "unreadable" }.also { part.delete() }
}

/**
 * The VM settings row, at the bottom of the Screen section. [value] is [app.aemu.core.VmSettings.bootAnim]; [saved] is what the
 * machine has stored now (a file the saved settings name is never deleted, so cancelling the sheet leaves the machine as it was).
 */
@Composable
fun VmBootAnimSetting(vmId: String, value: String, saved: String, onChange: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val dir = remember(vmId) { VmPaths(ctx, vmId).dir }
    var menu by remember { mutableStateOf(false) }
    val picker = rememberSingleFilePicker { uri ->
        if (uri != null) scope.launch {
            val name = CustomBootAnimation.newName()
            val why = storeBootAnim(ctx, uri, File(dir, name))
            if (why == null) {
                dir.listFiles()?.forEach { if (CustomBootAnimation.isOwnFile(it.name) && it.name != name && it.name != saved) it.delete() }
                onChange(name)
            } else Toast.makeText(ctx, ctx.getString(R.string.bootanim_bad_zip, why), Toast.LENGTH_LONG).show()
        }
    }
    val custom = CustomBootAnimation.isOwnFile(value)
    val size = if (custom) File(dir, value).takeIf { it.isFile }?.length() else null
    Box {
        ListItem(
            headlineContent = { Text(stringResource(R.string.bootanim_title)) },
            supportingContent = {
                Text(if (custom) stringResource(R.string.bootanim_custom, Formatter.formatShortFileSize(ctx, size ?: 0L))
                     else stringResource(R.string.bootanim_firmware))
            },
            leadingContent = { Icon(Icons.Rounded.PlayCircle, null) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.clickable { menu = true },
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.bootanim_firmware)) }, onClick = { menu = false; onChange("") })
            DropdownMenuItem(text = { Text(stringResource(R.string.bootanim_choose)) }, onClick = { menu = false; picker.launch() })
        }
    }
    Text(stringResource(R.string.bootanim_hint), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp))
}
