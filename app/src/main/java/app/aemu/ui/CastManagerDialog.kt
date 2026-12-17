/* Added for AEmulator Plus (2026-12-15): the Cast menu of a CastOS VM. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.aemu.R
import app.aemu.core.GuestVm

/**
 * The Cast menu (VM menu, shown for CastOS VMs): choose what the VM's receiver plays - a web address, or a video / audio / picture
 * file of the phone - and drive it: play, pause, seek, volume, stop. Other devices on the phone's network can cast to the VM the
 * usual way; this is the one that needs no sender app.
 */
@Composable
fun CastManagerDialog(vm: GuestVm, onDone: () -> Unit) {
    val cast = vm.cast
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(cast) {
        val l: () -> Unit = { tick++ }
        cast.addListener(l)
        onDispose { cast.removeListener(l) }
    }
    // the receiver does not report the position by itself
    LaunchedEffect(cast) {
        while (true) { kotlinx.coroutines.delay(1000); cast.poll() }
    }
    // connect when the dialog opens (the receiver can take a while to start; this waits for it)
    LaunchedEffect(cast) { cast.connect() }
    var url by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) cast.castFile(uri, "file")
    }

    @Suppress("UNUSED_VARIABLE") val changes = tick   // (reading it recomposes the dialog whenever a listener fired)
    val r = cast.receiver
    val busy = cast.busy
    val playing = r?.playerState == "PLAYING" || r?.playerState == "BUFFERING"
    val hasMedia = r != null && r.mediaSessionId != 0 && r.playerState != null && r.playerState != "IDLE"

    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(stringResource(R.string.m_cast)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.cast_hint), style = MaterialTheme.typography.bodySmall)

                OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.cast_url)) })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ cast.castUrl(url.trim(), "url") }, enabled = busy == null && url.isNotBlank()) { Text(stringResource(R.string.cast_url_go)) }
                    OutlinedButton({ picker.launch(arrayOf("video/*", "audio/*", "image/*")) }, enabled = busy == null) { Text(stringResource(R.string.cast_file)) }
                }

                HorizontalDivider()
                Text(
                    when {
                        cast.waiting != null -> stringResource(R.string.cast_waiting, cast.waiting ?: "")
                        busy != null && busy.isNotEmpty() -> stringResource(R.string.cast_busy)
                        r == null -> stringResource(R.string.cast_idle)
                        hasMedia -> listOfNotNull(r.title ?: r.appName, stateText(r.playerState), timeText(r.position, r.duration)).joinToString(" · ")
                        r.appName != null -> r.appName ?: ""
                        else -> stringResource(R.string.cast_connected)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                cast.message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (r == null && busy == null) OutlinedButton({ cast.connect() }) { Text(stringResource(R.string.cast_reconnect)) }

                if (hasMedia && r != null) {
                    if (r.duration > 0) {
                        var seeking by remember { mutableStateOf<Float?>(null) }
                        Slider(seeking ?: r.position.toFloat().coerceIn(0f, r.duration.toFloat()),
                            { seeking = it }, valueRange = 0f..r.duration.toFloat(),
                            onValueChangeFinished = { seeking?.let { cast.seek(it.toDouble()) }; seeking = null })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button({ cast.playPause() }, enabled = busy == null) { Text(stringResource(if (playing) R.string.cast_pause else R.string.cast_play)) }
                        OutlinedButton({ cast.stopMedia() }, enabled = busy == null) { Text(stringResource(R.string.cast_stop)) }
                    }
                }
                if (r != null && r.volume >= 0) {
                    var vol by remember { mutableStateOf<Float?>(null) }
                    Text(stringResource(R.string.cast_volume), style = MaterialTheme.typography.bodySmall)
                    Slider(vol ?: r.volume.toFloat(), { vol = it }, valueRange = 0f..1f,
                        onValueChangeFinished = { vol?.let { cast.setVolume(it.toDouble()) }; vol = null })
                }
                if (r?.appName != null) OutlinedButton({ cast.stopCasting() }, enabled = busy == null) { Text(stringResource(R.string.cast_end)) }
            }
        },
        confirmButton = { TextButton(onDone) { Text(stringResource(android.R.string.ok)) } },
    )
}

private fun stateText(s: String?): String? = when (s) {
    "PLAYING" -> "▶"; "PAUSED" -> "⏸"; "BUFFERING" -> "…"; else -> s
}

private fun timeText(position: Double, duration: Double): String? {
    fun f(t: Double): String { val s = t.toInt().coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60) }
    return if (duration > 0) "${f(position)} / ${f(duration)}" else null
}
