package app.aemu.core

import java.io.File

/**
 * Where the libeffects.so / libeffectsconfig.so pair for an effect HAL that imports EffectCreateOnDevice comes from
 * (see TreeFixer.useEffectsLibWithCreateOnDevice). Added for AEmulator Plus (2026-12-13).
 */
internal object EffectsLibSource {
    data class Pair(val effects: File, val config: File)

    /**
     * The first pair whose libeffects.so satisfies [defines]: the engine's audio directories [engineDirs] (relative to
     * [root]), then the firmware's own 64-bit copies that the engine's files displaced into system/.aemu-parked (a
     * MediaTek Android 13 board: the engine has no aemu-audio directory for it, and its effect HAL was built against
     * the firmware's libeffects.so).
     */
    fun find(root: File, engineDirs: List<String>, defines: (File) -> Boolean): Pair? {
        val engine = engineDirs.map { File(root, it) }.map { Pair(File(it, "libeffects.so"), File(it, "libeffectsconfig.so")) }
        val parked = File(root, "system/.aemu-parked")
        val firmware = Pair(File(parked, "vendor#lib64#libeffects.so"), File(parked, "vendor#lib64#libeffectsconfig.so"))
        return (engine + firmware).firstOrNull { it.effects.isFile && it.config.isFile && defines(it.effects) }
    }
}
