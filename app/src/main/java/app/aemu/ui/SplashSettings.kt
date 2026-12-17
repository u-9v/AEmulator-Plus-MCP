/* Added for AEmulator Plus, 2026-12-17: choosing the splash screen, per VM and as the app default. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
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
import app.aemu.R
import app.aemu.core.SplashScreens
import app.aemu.core.VmPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private suspend fun storeSplash(ctx: Context, uri: Uri, dest: File): Boolean = withContext(Dispatchers.IO) {
    runCatching {
        val data = ctx.contentResolver.openInputStream(uri)?.use { SplashScreens.read(it) }
        data != null && SplashScreens.save(data, dest)
    }.getOrDefault(false)
}

/** The VM settings row. [value] is [app.aemu.core.VmSettings.splash]; [saved] is what the machine has stored now. */
@Composable
fun VmSplashSetting(vmId: String, value: String, saved: String, onChange: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val dir = remember(vmId) { VmPaths(ctx, vmId).dir }
    var menu by remember { mutableStateOf(false) }
    val failed = stringResource(R.string.splash_bad_image)
    val picker = rememberSingleFilePicker { uri ->
        if (uri != null) scope.launch {
            // a new name each time: cancelling the settings then leaves the saved picture as it was
            val name = "splash-${System.currentTimeMillis()}.png"
            if (storeSplash(ctx, uri, File(dir, name))) {
                dir.listFiles()?.forEach {
                    if (SplashScreens.isOwnFile(it.name) && it.name != name && it.name != saved && it.name != SplashScreens.IMPORTED) it.delete()
                }
                onChange(name)
            } else Toast.makeText(ctx, failed, Toast.LENGTH_LONG).show()
        }
    }
    val firmware = remember(vmId) { File(dir, SplashScreens.IMPORTED).isFile }
    Box {
        ListItem(
            headlineContent = { Text(stringResource(R.string.splash_title)) },
            supportingContent = {
                Text(stringResource(when (value) {
                    "" -> R.string.splash_app_default
                    SplashScreens.NONE -> R.string.splash_none
                    SplashScreens.IMPORTED -> R.string.splash_firmware
                    else -> R.string.splash_custom
                }))
            },
            leadingContent = { Icon(Icons.Rounded.Image, null) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.clickable { menu = true },
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            fun pick(v: String) { menu = false; onChange(v) }
            DropdownMenuItem(text = { Text(stringResource(R.string.splash_app_default)) }, onClick = { pick("") })
            DropdownMenuItem(text = { Text(stringResource(R.string.splash_none)) }, onClick = { pick(SplashScreens.NONE) })
            if (firmware) DropdownMenuItem(text = { Text(stringResource(R.string.splash_firmware)) }, onClick = { pick(SplashScreens.IMPORTED) })
            DropdownMenuItem(text = { Text(stringResource(R.string.splash_choose)) }, onClick = { menu = false; picker.launch() })
        }
    }
}

/** The app settings row: the splash of every machine that has not chosen its own. */
@Composable
fun DefaultSplashSetting() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val file = remember { SplashScreens.appDefault(ctx) }
    var set by remember { mutableStateOf(file.isFile) }
    var menu by remember { mutableStateOf(false) }
    val failed = stringResource(R.string.splash_bad_image)
    val picker = rememberSingleFilePicker { uri ->
        if (uri != null) scope.launch {
            if (storeSplash(ctx, uri, file)) set = true else Toast.makeText(ctx, failed, Toast.LENGTH_LONG).show()
        }
    }
    Box {
        ListItem(
            headlineContent = { Text(stringResource(R.string.splash_default_title)) },
            supportingContent = { Text(stringResource(if (set) R.string.splash_custom else R.string.splash_none)) },
            leadingContent = { Icon(Icons.Rounded.Image, null) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.clickable { menu = true },
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.splash_none)) }, onClick = { menu = false; file.delete(); set = false })
            DropdownMenuItem(text = { Text(stringResource(R.string.splash_choose)) }, onClick = { menu = false; picker.launch() })
        }
    }
}
