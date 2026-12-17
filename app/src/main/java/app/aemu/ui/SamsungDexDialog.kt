/* Added for AEmulator Plus: emulated Samsung DeX manager dialog. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.aemu.R
import app.aemu.core.DexConnectionType
import app.aemu.core.GuestVm
import app.aemu.core.ImageStore

/**
 * Samsung DeX emulation dialog shown from the VM ⋮ menu when DeX emulation is enabled
 * on a compatible Samsung device. Allows toggling DeX connection and selecting the
 * connection type (DeX Station, DeX Pad, Wireless DeX, or Monitor connection).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SamsungDexDialog(vm: GuestVm, onDone: () -> Unit) {
    val ctx = LocalContext.current
    var connected by remember { mutableStateOf(vm.dexConnected) }
    var selectedType by remember { mutableStateOf(vm.dexConnectionType) }

    fun labelFor(type: DexConnectionType): Int = when (type) {
        DexConnectionType.DEX_STATION -> R.string.dex_type_station
        DexConnectionType.DEX_PAD -> R.string.dex_type_pad
        DexConnectionType.WIRELESS -> R.string.dex_type_wireless
        DexConnectionType.MONITOR -> R.string.dex_type_monitor
    }

    fun updateDexState(newConnected: Boolean, newType: DexConnectionType) {
        connected = newConnected
        selectedType = newType
        vm.setDexState(newConnected, newType)
        runCatching {
            ImageStore.update(ctx, vm.img.id) {
                it.copy(
                    settings = it.settings.copy(
                        dexConnected = newConnected,
                        dexConnectionType = newType.id,
                    )
                )
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(stringResource(R.string.m_samsung_dex)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.dex_connected), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.dex_connected_sub), style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(
                        checked = connected,
                        onCheckedChange = { updateDexState(it, selectedType) },
                    )
                }

                HorizontalDivider()

                Text(stringResource(R.string.dex_type_title), style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DexConnectionType.entries.forEach { type ->
                        FilterChip(
                            selected = selectedType == type,
                            onClick = { updateDexState(connected, type) },
                            label = { Text(stringResource(labelFor(type))) },
                        )
                    }
                }

                HorizontalDivider()

                val selectedLabel = stringResource(labelFor(selectedType))
                Text(
                    text = if (connected) stringResource(R.string.dex_status_connected, selectedLabel)
                    else stringResource(R.string.dex_status_disconnected),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDone) {
                Text(stringResource(R.string.close))
            }
        },
    )
}
