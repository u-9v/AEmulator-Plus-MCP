/* Sunset addition, 2026-10-07. GPL-3.0; see LICENSE. */
/* Modified for AEmulator Plus (2026-12-13): the note is shown once in a message box when the import finishes, not on the VM screen. */
package app.aemu.core

/** The optional note a VM archive carries from export to import. */
internal object OneTimeVmNote {
    const val MAX_LENGTH = 2000
    fun normalize(text: String): String = text.filter { it >= ' ' || it == '\n' || it == '\t' }
        .trim().take(MAX_LENGTH)
}
