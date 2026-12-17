package app.aemu.core

/**
 * VR Headset models supported for emulation in AEmulator Plus.
 */
enum class VrHeadsetType(val id: String, val label: String) {
    GENERIC("generic", "Generic VR Headset"),
    CARDBOARD("cardboard", "Google Cardboard"),
    DAYDREAM("daydream", "Google Daydream"),
    GEARVR("gearvr", "Samsung Gear VR"),
    OCULUS("oculus", "Oculus / Meta Quest");

    companion object {
        fun byId(id: String): VrHeadsetType = entries.firstOrNull { it.id == id } ?: GENERIC
    }
}
