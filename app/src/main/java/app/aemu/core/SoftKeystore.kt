package app.aemu.core

/**
 * Added for AEmulator Plus (2026-12-24): the guest-side software keystore (app/guest-keystore). Android 10 and 11 only: 12 moved
 * to keystore2, and the callback interface it speaks does not exist before 10.
 */
internal object SoftKeystore {
    const val JAR_NAME = "aemu-keystore.jar"
    const val JAR_PATH = "system/framework/$JAR_NAME"
    val APIS = 29..30
}
