/* AEmulator Plus addition, 2026-12-24: one-time invitation to the official Telegram. GPL-3.0; see NOTICE.md. */
package app.aemu.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.aemu.AppPrefs
import app.aemu.R

private const val TELEGRAM_NAME = "aemulatorplus"

/** The Telegram app if one is installed, the website otherwise. */
private fun openTelegram(ctx: Context) {
    val app = Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?domain=$TELEGRAM_NAME"))
    if (runCatching { ctx.startActivity(app) }.isFailure) openBrowser(ctx, "https://t.me/$TELEGRAM_NAME")
}

/**
 * Shown until either button is pressed, then never again. The flag is missing after a new install,
 * after "Clear data" and after updating from a version without this notice, so all three see it once.
 */
@Composable
internal fun TelegramNotice() {
    val ctx = LocalContext.current
    var show by remember { mutableStateOf(!AppPrefs.telegramNoticeSeen(ctx)) }
    if (!show) return

    fun close() {
        AppPrefs.setTelegramNoticeSeen(ctx)
        show = false
    }

    AlertDialog(
        // Back and outside taps do nothing: only the two buttons answer the notice.
        onDismissRequest = {},
        title = { Text(stringResource(R.string.telegram_notice_title)) },
        text = { Text(stringResource(R.string.telegram_notice_text)) },
        confirmButton = {
            Button(onClick = { close(); openTelegram(ctx) }) { Text(stringResource(R.string.telegram_notice_join)) }
        },
        dismissButton = { TextButton(onClick = ::close) { Text(stringResource(R.string.close)) } },
    )
}
