package app.aemu.core

import java.io.File

/**
 * What the "Vulkan driver editor" saves for one VM: the Vulkan version the bridge's guest driver shows and the extensions it lists.
 * Kept in the VM's folder; without the file the driver chooses by itself, as before. It reaches the driver as the properties
 * ro.aemu.vk.api / devoff / instoff (native/vkbridge/guest.c), read once by every guest process, so it takes effect at the next start.
 *
 * @param api 10, 11, 12 or 13 (Vulkan 1.0 - 1.3)
 * @param off names of the extensions switched off
 */
data class VulkanDriverConfig(val api: Int, val off: Set<String>) {

    /**
     * @param bit the extension's place in guest.c's k_dev_exts / k_instance_exts: the two lists must keep the same order
     * @param since the version that made it core (what the version slider's preset goes by)
     * @param hwui hwui's Vulkan pipeline needs it: with it switched off, hwui draws through GL instead
     * @param requires extensions that must be on with this one
     */
    data class Ext(val name: String, val instance: Boolean, val bit: Int, val since: Int, val hwui: Boolean, val requires: List<String>)

    fun on(e: Ext): Boolean = e.name !in off

    /** hwui cannot use this driver (below Vulkan 1.1, or something it needs is switched off): it has to draw through GL */
    val hwuiNeedsGl: Boolean get() = api < 11 || EXTENSIONS.any { it.hwui && !on(it) }

    /** one switch moved: switching on brings what it requires, switching off takes what requires it */
    fun toggle(e: Ext, value: Boolean): VulkanDriverConfig {
        val next = off.toMutableSet()
        fun enable(x: Ext) {
            next -= x.name
            x.requires.forEach { n -> EXTENSIONS.firstOrNull { it.name == n }?.let(::enable) }
        }
        fun disable(x: Ext) {
            next += x.name
            EXTENSIONS.filter { x.name in it.requires }.forEach(::disable)
        }
        if (value) enable(e) else disable(e)
        return copy(off = next)
    }

    fun props(): Map<String, String> {
        fun mask(instance: Boolean) = EXTENSIONS.filter { it.instance == instance && !on(it) }.fold(0L) { m, e -> m or (1L shl e.bit) }
        return mapOf(
            "ro.aemu.vk.api" to api.toString(),
            "ro.aemu.vk.devoff" to mask(false).toString(16),
            "ro.aemu.vk.instoff" to mask(true).toString(16),
        )
    }

    fun save(vmDir: File) {
        File(vmDir, FILE).writeText("api=$api\noff=${off.sorted().joinToString(",")}\n")
    }

    companion object {
        private const val FILE = "vulkan-driver.txt"

        /** the versions on the slider; 1.4 is shown but cannot be chosen: the bridge does not implement its commands */
        val VERSIONS = listOf(10, 11, 12, 13, 14)

        fun label(api: Int) = "1.${api - 10}"

        /** the highest version that can be chosen for a guest of [sdk] */
        fun maxFor(sdk: Int): Int = when {
            sdk >= 33 -> 13
            sdk >= 30 -> 12
            sdk >= 28 -> 11
            else -> 10
        }

        private fun dev(bit: Int, name: String, since: Int, hwui: Boolean = false, vararg requires: String) =
            Ext(name, false, bit, since, hwui, requires.toList())

        private fun inst(bit: Int, name: String, hwui: Boolean) = Ext(name, true, bit, 11, hwui, emptyList())

        val EXTENSIONS: List<Ext> = listOf(
            dev(0, "VK_ANDROID_native_buffer", 10, true),
            dev(1, "VK_KHR_external_semaphore", 11, true),
            dev(2, "VK_KHR_external_semaphore_fd", 10, true),
            dev(3, "VK_KHR_external_memory", 11, true),
            dev(4, "VK_ANDROID_external_memory_android_hardware_buffer", 10, true),
            dev(5, "VK_EXT_queue_family_foreign", 10, true),
            dev(6, "VK_KHR_dedicated_allocation", 11, true),
            dev(7, "VK_KHR_get_memory_requirements2", 11, true),
            dev(8, "VK_KHR_bind_memory2", 11, true),
            dev(9, "VK_KHR_maintenance1", 11, true),
            dev(10, "VK_KHR_maintenance2", 11),
            dev(11, "VK_KHR_maintenance3", 11),
            dev(12, "VK_KHR_image_format_list", 12),
            dev(13, "VK_KHR_sampler_ycbcr_conversion", 11, true),
            dev(14, "VK_KHR_descriptor_update_template", 11),
            dev(15, "VK_KHR_timeline_semaphore", 12),
            dev(16, "VK_KHR_create_renderpass2", 12, false, "VK_KHR_maintenance2"),
            dev(17, "VK_KHR_depth_stencil_resolve", 12, false, "VK_KHR_create_renderpass2"),
            dev(18, "VK_KHR_synchronization2", 13),
            dev(19, "VK_KHR_dynamic_rendering", 13, false, "VK_KHR_depth_stencil_resolve"),
            inst(0, "VK_KHR_get_physical_device_properties2", true),
            inst(1, "VK_KHR_external_memory_capabilities", true),
            inst(2, "VK_KHR_external_semaphore_capabilities", true),
            inst(3, "VK_KHR_external_fence_capabilities", false),
        )

        /** the list a driver of [api] is expected to have: what is core by then (hwui's included, so 1.0 switches off what needs 1.1) */
        fun preset(api: Int) = VulkanDriverConfig(api, EXTENSIONS.filter { it.since > api }.map { it.name }.toSet())

        /** what the driver does with nothing saved: 1.3 / 1.1 / 1.0 by Android version, everything from 1.1 */
        fun automatic(sdk: Int): VulkanDriverConfig {
            val api = if (sdk >= 33) 13 else if (sdk >= 28) 11 else 10
            return if (api >= 11) VulkanDriverConfig(api, emptySet()) else preset(api)
        }

        /** the saved configuration, cut to what [sdk] can have; null when there is none or it cannot be read */
        fun load(vmDir: File, sdk: Int): VulkanDriverConfig? = runCatching {
            val lines = File(vmDir, FILE).readLines().associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val api = lines.getValue("api").trim().toInt().coerceIn(10, maxFor(sdk))
            val known = EXTENSIONS.map { it.name }.toSet()
            VulkanDriverConfig(api, lines["off"].orEmpty().split(',').map { it.trim() }.filter { it in known }.toSet())
        }.getOrNull()

        fun clear(vmDir: File) {
            File(vmDir, FILE).delete()
        }
    }
}
