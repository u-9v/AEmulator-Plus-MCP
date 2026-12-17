/* Added for AEmulator Plus, 2026-12-14: "Share > AEmulator Plus" saves files into a VM's SD card folder. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.aemu.AppPrefs
import app.aemu.R
import app.aemu.core.GuestImage
import app.aemu.core.ImageStore
import app.aemu.core.Sdcard
import app.aemu.core.SdcardShare
import app.aemu.core.VmFileOps
import app.aemu.core.VmHostFileImport
import app.aemu.core.VmPaths
import app.aemu.core.userMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * The "AEmulator Plus" entry of the system share sheet (ACTION_SEND / ACTION_SEND_MULTIPLE of any type).
 *
 * 1. A list of the virtual machines: name, device, Android version, ID.
 * 2. The built-in folder chooser, rooted at the card folder of the VM that was tapped (the folder the guest sees as /sdcard,
 *    on the phone <storage>/AEmulator/<name> (<id>) unless the VM's card was pointed elsewhere). It cannot leave that folder,
 *    can make new ones, and "Save here" copies the shared files into the folder it is showing. Back from there returns to the list.
 * 3. A result (or the reason it failed). Nothing is overwritten: a taken name gets "name (2).ext".
 *
 * The copy runs here, in this window, because the right to read a shared content:// URI ends with it. The window is a transparent
 * one like the tab bar's dialogs, so the app that shared the file stays visible behind it.
 */
class ShareToVmActivity : ComponentActivity() {
    private var shared: List<Uri> = emptyList()

    override fun attachBaseContext(base: Context) = super.attachBaseContext(AppPrefs.wrap(base))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shared = sharedUris(this, intent)
        setContent { AemuTheme { Content() } }
    }

    /** A VM the person chose and the folder of its card that the folder chooser starts and stays in. */
    private class Target(val img: GuestImage, val root: File)

    @Composable
    private fun Content() {
        val ctx = LocalContext.current
        val scope = rememberCoroutineScope()
        val images by produceState<List<GuestImage>?>(null) { value = withContext(Dispatchers.IO) { ImageStore.list(ctx.applicationContext) } }
        // what the one shared file is called (shown in the list's header): asked once, off the main thread
        val firstName by produceState("") {
            value = withContext(Dispatchers.IO) {
                shared.firstOrNull()?.let { runCatching { SdcardShare.cleanName(VmHostFileImport.displayName(ctx.applicationContext, it)) }.getOrDefault(SdcardShare.FALLBACK_NAME) }.orEmpty()
            }
        }
        var target by remember { mutableStateOf<Target?>(null) }
        var resolving by remember { mutableStateOf(false) }
        var saving by remember { mutableStateOf<String?>(null) }
        var result by remember { mutableStateOf<String?>(null) }
        var saved by remember { mutableStateOf(false) }

        fun choose(img: GuestImage) {
            resolving = true
            scope.launch {
                val root = withContext(Dispatchers.IO) {
                    runCatching { Sdcard.resolve(ctx.applicationContext, img, VmPaths(ctx.applicationContext, img.id))?.canonicalFile }.getOrNull()
                }
                resolving = false
                if (root == null) { saved = false; result = ctx.getString(R.string.share_card_unavailable) } else target = Target(img, root)
            }
        }

        fun save(t: Target, dir: File) {
            saving = ""
            scope.launch {
                val r = withContext(Dispatchers.IO) {
                    runCatching { saveShared(ctx.applicationContext, shared, dir, t.root) { name -> saving = name } }
                }
                saving = null
                saved = r.isSuccess
                result = r.fold(
                    { made ->
                        if (made.size == 1) ctx.getString(R.string.share_saved_one, made[0].name, dir.path)
                        else ctx.getString(R.string.share_saved_many, made.size, dir.path)
                    },
                    { ctx.getString(R.string.vmf_failed, it.userMessage(ctx)) },
                )
            }
        }

        val list = images
        val t = target
        when {
            shared.isEmpty() -> Notice(stringResource(R.string.share_no_files)) { finish() }
            list == null -> {}
            list.isEmpty() -> Notice(stringResource(R.string.share_no_vms)) { finish() }
            t == null -> VmList(list, shared.size, firstName, resolving, ::choose) { finish() }
            else -> FolderChooserDialog(
                title = stringResource(R.string.share_choose_folder, t.img.name),
                confirm = stringResource(R.string.share_save_here),
                root = t.root,
                start = t.root,
                accept = { SdcardShare.inside(t.root, it) },
                makeDir = { parent, name -> VmFileOps.makeOutsideDir(parent, name) },
                onDismiss = { target = null },
                onChoose = { dir -> save(t, dir) },
                onSystemPicker = null,
            )
        }

        saving?.let { name ->
            AlertDialog(
                onDismissRequest = { /* the copy is under way: the right to read the shared files goes with this window */ },
                title = { Text(stringResource(R.string.share_saving)) },
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        CircularProgressIndicator()
                        Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                },
                confirmButton = {},
            )
        }
        result?.let { text ->
            val done = saved
            AlertDialog(
                onDismissRequest = { result = null; if (done) finish() },
                text = { Text(text) },
                confirmButton = { TextButton(onClick = { result = null; if (done) finish() }) { Text(stringResource(R.string.ok)) } },
            )
        }
    }

    @Composable
    private fun Notice(text: String, onDone: () -> Unit) {
        AlertDialog(
            onDismissRequest = onDone,
            title = { Text(stringResource(R.string.share_title)) },
            text = { Text(text) },
            confirmButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.ok)) } },
        )
    }

    @Composable
    private fun VmList(images: List<GuestImage>, count: Int, firstName: String, busy: Boolean, onPick: (GuestImage) -> Unit, onCancel: () -> Unit) {
        AlertDialog(
            onDismissRequest = onCancel,
            title = { Text(stringResource(R.string.share_title)) },
            text = {
                Column {
                    Text(
                        if (count == 1) stringResource(R.string.share_header_one, firstName) else stringResource(R.string.share_header_many, count),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    HorizontalDivider()
                    LazyColumn(Modifier.heightIn(max = 420.dp)) {
                        items(images, key = { it.id }) { img ->
                            val device = listOf(img.brand, img.model).filter { it.isNotBlank() }.joinToString(" ")
                            ListItem(
                                modifier = Modifier.fillMaxWidth().clickable(enabled = !busy) { onPick(img) },
                                headlineContent = { Text(img.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                supportingContent = {
                                    Column {
                                        Text(listOf(device, img.displayVersion).filter { it.isNotBlank() }.joinToString(" · "), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Text(stringResource(R.string.share_vm_id, img.id), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) } },
        )
    }

    private companion object {
        /**
         * The files of the share: EXTRA_STREAM (one URI for SEND, a list for SEND_MULTIPLE), else the URIs in the ClipData that some
         * apps use alone. A URI of this app's own provider, or a path in its private data, is dropped (SdcardShare.acceptable).
         */
        @Suppress("DEPRECATION")   // the typed getParcelableExtra exists from API 33 only
        fun sharedUris(ctx: Context, intent: Intent): List<Uri> {
            val out = LinkedHashSet<Uri>()
            when (intent.action) {
                Intent.ACTION_SEND -> (
                    if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                    )?.let(out::add)
                Intent.ACTION_SEND_MULTIPLE -> (
                    if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                    )?.let(out::addAll)
            }
            if (out.isEmpty()) intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(out::add) }
            val priv = listOfNotNull(ctx.dataDir, runCatching { ctx.createDeviceProtectedStorageContext().dataDir }.getOrNull())
            return out.filter { SdcardShare.acceptable(it.scheme, it.authority, it.path, ctx.packageName, priv) }
        }

        /** Copies the shared files into [dest]; a failure removes what this call already wrote. */
        fun saveShared(ctx: Context, uris: List<Uri>, dest: File, root: File, progress: (String) -> Unit): List<File> {
            val made = ArrayList<File>()
            try {
                for (uri in uris) {
                    val name = runCatching { VmHostFileImport.displayName(ctx, uri) }.getOrDefault(SdcardShare.FALLBACK_NAME)
                    progress(name)
                    val input = ctx.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open $name")
                    input.use { made += SdcardShare.save(dest, root, name, it) }
                }
            } catch (t: Throwable) {
                made.asReversed().forEach { runCatching { it.delete() } }
                throw t
            }
            return made
        }
    }
}
