package app.aemu.catalog

import java.util.Locale

/** A ROM found by [RomCatalog.search], with the variant (and folder) it sits in. */
data class CatalogHit(val section: String, val folder: String?, val rom: CatalogRom)

/**
 * Case-insensitive search over the whole catalog. The query is split on spaces and every word has to match somewhere in
 * the ROM's fields (AND), so "pixel 2.1 someone" narrows by name, version and author at once. Searched fields: name,
 * ROM version, emulator version, author (submitter), description (notes / comment), plus the device, Android version,
 * skin, and the variant and folder names.
 */
fun RomCatalog.search(query: String): List<CatalogHit> {
    val words = query.lowercase(Locale.ROOT).split(' ', '\t').filter { it.isNotBlank() }
    if (words.isEmpty()) return emptyList()
    val hits = mutableListOf<CatalogHit>()
    for (section in sections) {
        fun scan(folder: String?, roms: List<CatalogRom>) {
            for (rom in roms) {
                val d = rom.details
                val haystack = listOfNotNull(
                    d?.name, d?.androidVersion, d?.romVersion, d?.emulatorVersion, d?.submittedBy, d?.notes,
                    rom.device, rom.android, rom.skin, rom.comment, section.name, folder,
                ).joinToString("\n").lowercase(Locale.ROOT)
                if (words.all { it in haystack }) hits += CatalogHit(section.name, folder, rom)
            }
        }
        scan(null, section.roms)
        section.subsections.forEach { scan(it.name, it.roms) }
    }
    return hits
}
