package app.aemu.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.aemu.R
import app.aemu.core.VulkanDriverConfig
import java.io.File
import kotlin.math.roundToInt

/** The "Vulkan driver editor": the version the guest driver shows, its extensions, and Save. See [VulkanDriverConfig]. */
@Composable
internal fun VulkanDriverWindow(vmDir: File, sdk: Int, onDismiss: () -> Unit) {
    var config by remember { mutableStateOf(VulkanDriverConfig.load(vmDir, sdk) ?: VulkanDriverConfig.automatic(sdk)) }
    var failed by remember { mutableStateOf(false) }
    val versions = VulkanDriverConfig.VERSIONS
    val max = VulkanDriverConfig.maxFor(sdk)

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(shape = MaterialTheme.shapes.large, tonalElevation = 6.dp, modifier = Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.9f)) {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(R.string.vkd_title), style = MaterialTheme.typography.titleLarge)
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    item {
                        Text(stringResource(R.string.vkd_version, VulkanDriverConfig.label(config.api)),
                            style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
                        Slider(
                            value = versions.indexOf(config.api).toFloat(),
                            onValueChange = { v ->
                                // (the thumb stops at the last version this Android can have)
                                val api = versions[v.roundToInt().coerceIn(0, versions.indexOf(max))]
                                if (api != config.api) config = VulkanDriverConfig.preset(api)
                            },
                            valueRange = 0f..(versions.size - 1).toFloat(),
                            steps = versions.size - 2,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            versions.forEach { api ->
                                val color = MaterialTheme.colorScheme.onSurface
                                Text(VulkanDriverConfig.label(api), color = if (api <= max) color else color.copy(alpha = 0.38f))
                            }
                        }
                        Text(stringResource(R.string.vkd_version_hint), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 8.dp))
                        HorizontalDivider()
                        Text(stringResource(R.string.vkd_extensions), style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(top = 12.dp))
                        Text(stringResource(R.string.vkd_extensions_hint), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(VulkanDriverConfig.EXTENSIONS, key = { it.name }) { ext ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable { config = config.toggle(ext, !config.on(ext)) },
                        ) {
                            Checkbox(checked = config.on(ext), onCheckedChange = { config = config.toggle(ext, it) })
                            Column(Modifier.padding(vertical = 4.dp)) {
                                Text(ext.name, style = MaterialTheme.typography.bodyMedium)
                                val note = listOfNotNull(
                                    stringResource(R.string.vkd_instance).takeIf { ext.instance },
                                    stringResource(R.string.vkd_required).takeIf { ext.hwui },
                                ).joinToString(" · ")
                                if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                if (config.hwuiNeedsGl) Text(stringResource(R.string.vkd_hwui_gl), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                if (failed) Text(stringResource(R.string.vkd_save_failed), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { VulkanDriverConfig.clear(vmDir); onDismiss() }) { Text(stringResource(R.string.vkd_automatic)) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.vkd_cancel)) }
                    Button(onClick = { runCatching { config.save(vmDir) }.onSuccess { onDismiss() }.onFailure { failed = true } }) {
                        Text(stringResource(R.string.vkd_save))
                    }
                }
            }
        }
    }
}
