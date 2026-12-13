/* Added for AEmulator Plus, 2026-12-08: dialog in the running VM's menu to trigger real
 * firmware failure mechanisms (only enabling scenarios genuinely supported by the open firmware).
 * GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.aemu.R
import app.aemu.core.AvbState
import app.aemu.core.FailUnsupportedReason
import app.aemu.core.FailedUpdateKind
import app.aemu.core.FirmwareFailSupport
import app.aemu.core.ModemCrashMode
import app.aemu.core.RecoveryCorruptReason
import app.aemu.core.ScenarioSupport

@Composable
fun FailScenarioDialog(
    support: FirmwareFailSupport,
    modemCrashed: Boolean,
    currentAvbState: AvbState,
    onTriggerModemCrash: (ModemCrashMode) -> Unit,
    onRecoverModem: () -> Unit,
    onTriggerCantLoadRecovery: (RecoveryCorruptReason) -> Unit,
    onApplyAvbAndReboot: (AvbState) -> Unit,
    onTriggerFailedUpdate: (FailedUpdateKind) -> Unit,
    onDismiss: () -> Unit,
) {
    var modemMode by remember { mutableStateOf(ModemCrashMode.SSR_RECOVER) }
    var corruptReason by remember { mutableStateOf(RecoveryCorruptReason.DATA_CORRUPT) }
    var avbState by remember(currentAvbState) {
        mutableStateOf(if (currentAvbState.isNonGreen) currentAvbState else AvbState.ORANGE)
    }
    var updateKind by remember { mutableStateOf(FailedUpdateKind.SIGNATURE_FAILED) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            VmDialogWindowConfig()
            Text(stringResource(R.string.fail_title))
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.fail_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // 1. Modem Crash (CP Crash)
                FailSectionCard(
                    title = stringResource(R.string.fail_modem_title),
                    subtitle = stringResource(R.string.fail_modem_sub),
                    support = support.modemCrash,
                    api = support.api,
                ) {
                    if (modemCrashed) {
                        Text(
                            text = stringResource(R.string.fail_modem_crashed_badge),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    CompactDropdownRow(
                        label = stringResource(R.string.fail_modem_mode),
                        selectedText = modemModeLabel(modemMode),
                        options = ModemCrashMode.entries,
                        optionLabel = { modemModeLabel(it) },
                        enabled = support.modemCrash.supported,
                        onSelect = { modemMode = it },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        FilledTonalButton(
                            enabled = support.modemCrash.supported,
                            onClick = { onTriggerModemCrash(modemMode); onDismiss() },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.fail_modem_trigger)) }
                        if (modemCrashed) {
                            OutlinedButton(
                                onClick = { onRecoverModem(); onDismiss() },
                                modifier = Modifier.weight(1f),
                            ) { Text(stringResource(R.string.fail_modem_recover)) }
                        }
                    }
                }

                // 3. "Can't load Android system" Recovery Mode
                FailSectionCard(
                    title = stringResource(R.string.fail_corrupt_title),
                    subtitle = stringResource(R.string.fail_corrupt_sub),
                    support = support.cantLoadRecovery,
                    api = support.api,
                ) {
                    if (support.recovery.supportsReason || !support.cantLoadRecovery.supported) {
                        CompactDropdownRow(
                            label = stringResource(R.string.fail_corrupt_reason),
                            selectedText = corruptReasonLabel(corruptReason),
                            options = RecoveryCorruptReason.entries,
                            optionLabel = { corruptReasonLabel(it) },
                            enabled = support.cantLoadRecovery.supported && support.recovery.supportsReason,
                            onSelect = { corruptReason = it },
                        )
                    }
                    FilledTonalButton(
                        enabled = support.cantLoadRecovery.supported,
                        onClick = { onTriggerCantLoadRecovery(corruptReason); onDismiss() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.fail_corrupt_trigger)) }
                }

                // 4. Android Verified Boot (Non-Green States)
                FailSectionCard(
                    title = stringResource(R.string.fail_avb_title),
                    subtitle = stringResource(R.string.fail_avb_sub),
                    support = support.verifiedBoot,
                    api = support.api,
                ) {
                    CompactDropdownRow(
                        label = stringResource(R.string.fail_avb_state),
                        selectedText = avbStateLabel(avbState),
                        options = AvbState.entries,
                        optionLabel = { avbStateLabel(it) },
                        enabled = support.verifiedBoot.supported,
                        onSelect = { avbState = it },
                    )
                    FilledTonalButton(
                        enabled = support.verifiedBoot.supported,
                        onClick = { onApplyAvbAndReboot(avbState); onDismiss() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.fail_avb_apply_reboot)) }
                }

                // 5. Failed Update Screen (real /sbin/recovery)
                FailSectionCard(
                    title = stringResource(R.string.fail_update_title),
                    subtitle = stringResource(R.string.fail_update_sub),
                    support = support.failedUpdate,
                    api = support.api,
                ) {
                    CompactDropdownRow(
                        label = stringResource(R.string.fail_update_kind),
                        selectedText = updateKindLabel(updateKind),
                        options = FailedUpdateKind.entries,
                        optionLabel = { updateKindLabel(it) },
                        enabled = support.failedUpdate.supported,
                        onSelect = { updateKind = it },
                    )
                    FilledTonalButton(
                        enabled = support.failedUpdate.supported,
                        onClick = { onTriggerFailedUpdate(updateKind); onDismiss() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.fail_update_trigger)) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

@Composable
private fun FailSectionCard(
    title: String,
    subtitle: String,
    support: ScenarioSupport,
    api: Int,
    content: @Composable () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (support.supported) 1f else 0.72f),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (support.supported) {
                support.detail?.let { detail ->
                    Text(
                        text = stringResource(R.string.fail_supported_via, detail),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            } else {
                Text(
                    text = stringResource(R.string.fail_unsupported_prefix, unsupportedReasonText(support, api)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            content()
        }
    }
}

@Composable
private fun unsupportedReasonText(support: ScenarioSupport, api: Int): String = when (support.reason) {
    FailUnsupportedReason.NOT_IN_ANDROID_MODE -> stringResource(R.string.fail_unsup_not_android)
    FailUnsupportedReason.RADIO_DISABLED -> stringResource(R.string.fail_unsup_radio_off)
    FailUnsupportedReason.NO_TELEPHONY_STACK -> stringResource(R.string.fail_unsup_no_telephony)
    FailUnsupportedReason.NO_RECOVERY_INSTALLED -> stringResource(R.string.fail_unsup_no_recovery)
    FailUnsupportedReason.RECOVERY_NO_PROMPT_AND_WIPE ->
        stringResource(R.string.fail_unsup_no_prompt_wipe, support.detail ?: "recovery")
    FailUnsupportedReason.RECOVERY_NO_UPDATE_PACKAGE ->
        stringResource(R.string.fail_unsup_no_update_pkg, support.detail ?: "recovery")
    FailUnsupportedReason.AVB_REQUIRES_API_23 -> stringResource(R.string.fail_unsup_avb_api, api)
    null -> ""
}

@Composable
private fun <T> CompactDropdownRow(
    label: String,
    selectedText: String,
    options: List<T>,
    optionLabel: @Composable (T) -> String,
    enabled: Boolean = true,
    onSelect: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }, enabled = enabled) { Text(selectedText, maxLines = 1) }
            DropdownMenu(expanded = open && enabled, onDismissRequest = { open = false }) {
                options.forEach { item ->
                    DropdownMenuItem(
                        text = { Text(optionLabel(item)) },
                        onClick = { open = false; onSelect(item) },
                    )
                }
            }
        }
    }
}

@Composable
fun avbStateLabel(state: AvbState): String = stringResource(
    when (state) {
        AvbState.GREEN -> R.string.fail_avb_green
        AvbState.YELLOW -> R.string.fail_avb_yellow
        AvbState.ORANGE -> R.string.fail_avb_orange
        AvbState.RED -> R.string.fail_avb_red
    },
)

@Composable
private fun modemModeLabel(mode: ModemCrashMode): String = stringResource(
    when (mode) {
        ModemCrashMode.SSR_RECOVER -> R.string.fail_modem_mode_ssr
        ModemCrashMode.PERMANENT -> R.string.fail_modem_mode_permanent
    },
)

@Composable
private fun corruptReasonLabel(reason: RecoveryCorruptReason): String = stringResource(
    when (reason) {
        RecoveryCorruptReason.DATA_CORRUPT -> R.string.fail_corrupt_reason_data
        RecoveryCorruptReason.RESCUE_PARTY -> R.string.fail_corrupt_reason_rescue
        RecoveryCorruptReason.INIT_USER0_FAILED -> R.string.fail_corrupt_reason_user0
        RecoveryCorruptReason.FS_MGR_MOUNT_ALL -> R.string.fail_corrupt_reason_mount
    },
)

@Composable
private fun updateKindLabel(kind: FailedUpdateKind): String = stringResource(
    when (kind) {
        FailedUpdateKind.SIGNATURE_FAILED -> R.string.fail_update_kind_sig
        FailedUpdateKind.CORRUPT_PACKAGE -> R.string.fail_update_kind_corrupt
        FailedUpdateKind.MISSING_PACKAGE -> R.string.fail_update_kind_missing
        FailedUpdateKind.UPDATER_ERROR_7 -> R.string.fail_update_kind_status7
    },
)
