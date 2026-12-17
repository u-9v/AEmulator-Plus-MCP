/* Added for AEmulator Plus: emulated VR headset manager dialog. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import app.aemu.core.GuestVm
import app.aemu.core.ImageStore
import app.aemu.core.VrHeadsetType

/**
 * VR Headset Manager dialog shown from the VM menu when VR headset emulation option is enabled.
 * Allows toggling connection state and selecting the emulated VR headset model (Cardboard, Daydream, Gear VR, etc.).
 */
@Composable
fun VrHeadsetManagerDialog(vm: GuestVm, onDone: () -> Unit) {
    val ctx = LocalContext.current
    var connected by remember { mutableStateOf(vm.vrHeadsetConnected) }
    var selectedType by remember { mutableStateOf(vm.vrHeadsetType) }

    fun updateVrState(newConnected: Boolean, newType: VrHeadsetType) {
        connected = newConnected
        selectedType = newType
        vm.setVrHeadsetConnected(newConnected, newType)
        runCatching {
            ImageStore.update(ctx, vm.img.id) {
                it.copy(settings = it.settings.copy(vrHeadset = newConnected, vrHeadsetType = newType.id))
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(stringResource(R.string.m_vr_headset)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.vr_connected), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.vr_connected_sub), style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(
                        checked = connected,
                        onCheckedChange = { updateVrState(it, selectedType) }
                    )
                }

                HorizontalDivider()

                Text(stringResource(R.string.vr_type_title), style = MaterialTheme.typography.labelLarge)
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    VrHeadsetType.entries.forEach { type ->
                        FilterChip(
                            selected = selectedType == type,
                            onClick = { updateVrState(connected, type) },
                            label = { Text(type.label) }
                        )
                    }
                }

                HorizontalDivider()

                Text(
                    text = if (connected) stringResource(R.string.vr_status_connected, selectedType.label)
                    else stringResource(R.string.vr_status_disconnected),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDone) {
                Text(stringResource(R.string.close))
            }
        }
    )
}
