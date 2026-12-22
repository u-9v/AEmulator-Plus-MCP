package app.aemu.core

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class BootMediaServicesTest {
    private fun fixture(run: (File) -> Unit) {
        val root = Files.createTempDirectory("boot-media").toFile()
        try {
            File(root, "system/bin").mkdirs()
            File(root, "system/bin/samsungani").writeText("elf")
            File(root, "system/bin/playsound").writeText("elf")
            File(root, "init.rc").writeText("service bootanim /system/bin/samsungani --boot\n    disabled\n    oneshot\nservice playsound /system/bin/playsound /system/media/PowerOn.ogg\n    disabled\n    oneshot\non property:service.bootanim.exit=0\n    start playsound\n    start dangerous\non property:service.bootanim.exit=1\n    stop playsound\n")
            run(root)
        } finally { root.deleteRecursively() }
    }
    @Test fun preservesFirmwareArgumentsAndNeverRestartsMedia() = fixture { root ->
        val animation = BootMediaServices.resolve(root, "bootanim")!!
        assertEquals(listOf("/system/bin/samsungani", "--boot"), animation.argv)
        assertFalse(animation.restart); assertTrue(animation.optional)
        assertEquals("/system/media/PowerOn.ogg", BootMediaServices.resolve(root, "playsound")!!.argv.last())
    }
    @Test fun allowsOnlyBootMediaTriggers() = fixture { root ->
        assertEquals(listOf(true to "playsound"), BootMediaServices.triggers(root, "service.bootanim.exit", "0"))
        assertEquals(listOf(false to "playsound"), BootMediaServices.triggers(root, "service.bootanim.exit", "1"))
        assertTrue(BootMediaServices.triggers(root, "sys.boot_completed", "1").isEmpty())
    }
    @Test fun absentMediaDoesNotCreateBrokenServices() = fixture { root ->
        File(root, "system/bin/playsound").delete()
        assertNull(BootMediaServices.resolve(root, "playsound"))
        assertNull(BootMediaServices.resolve(root, "charger"))
    }
    @Test fun touchWizRunsOnlyPresentBootMedia() = fixture { root ->
        assertEquals(listOf("samsungani", "playsound"), BootMediaServices.touchWizBootMedia(root, "TouchWiz"))
        File(root, "system/bin/playsound").delete()
        assertEquals(listOf("samsungani"), BootMediaServices.touchWizBootMedia(root, "TouchWiz"))
        File(root, "system/bin/samsungani").delete()
        assertTrue(BootMediaServices.touchWizBootMedia(root, "TouchWiz").isEmpty())
    }
    @Test fun otherRomsGetNoProactiveBootMedia() = fixture { root ->
        assertTrue(BootMediaServices.touchWizBootMedia(root, "AOSP").isEmpty())
        assertTrue(BootMediaServices.touchWizBootMedia(root, "MIUI").isEmpty())
    }
    @Test fun samsungLegacyLogoRunsBeforeZygote() {
        val root = Files.createTempDirectory("legacy-logo").toFile()
        try {
            File(root, "system/bin").mkdirs()
            File(root, "system/bin/playlogos1").writeText("elf")
            File(root, "init.rc").writeText("service playlogos1 /system/bin/playlogos1\n    user root\n    oneshot\n")
            val base = listOf(GuestService("mediaserver", listOf("/system/bin/mediaserver")), GuestService("zygote", listOf("/system/bin/app_process")))
            val plan = BootMediaServices.withLegacyLogo(base, root, 8)
            assertEquals(listOf("mediaserver", "playlogos1", "zygote"), plan.map { it.name })
            assertFalse(plan[1].restart)
            assertEquals(plan, BootMediaServices.withLegacyLogo(plan, root, 8))
            assertEquals(base, BootMediaServices.withLegacyLogo(base, root, 19))
        } finally { root.deleteRecursively() }
    }
    @Test fun samsungPlaylogoNeedsItsAnimationAndGetsItsSize() {
        val root = Files.createTempDirectory("playlogo").toFile()
        try {
            File(root, "system/bin").mkdirs(); File(root, "system/media").mkdirs()
            File(root, "system/bin/playlogo").writeText("elf")
            File(root, "init.rc").writeText("service playlogo /system/bin/playlogo\n    user root\n    oneshot\n")
            val base = listOf(GuestService("zygote", listOf("/system/bin/app_process")))
            assertEquals(base, BootMediaServices.withLegacyLogo(base, root, 8))
            File(root, "system/media/bootani.qmg").writeBytes(byteArrayOf(0x51, 0x4d, 0x0b, 0x07, 0x80.toByte(), 0, 0xf0.toByte(), 0, 0x90.toByte(), 1))
            assertEquals(listOf("playlogo", "zygote"), BootMediaServices.withLegacyLogo(base, root, 8).map { it.name })
            val env = BootMediaServices.logoEnv(root, "playlogo")
            assertEquals("1", env["GUEST_FB_LOGO32"])
            assertEquals("240", env["GUEST_FB_W"])
            assertEquals("400", env["GUEST_FB_H"])
            assertTrue(BootMediaServices.logoEnv(root, "playlogos1").isEmpty())
        } finally { root.deleteRecursively() }
    }
    @Test fun powersndIsResolvedAndTriggered() {
        val root = Files.createTempDirectory("powersnd").toFile()
        try {
            File(root, "system/bin").mkdirs()
            File(root, "system/bin/powersnd").writeText("elf")
            File(root, "init.rc").writeText("service powersnd /system/bin/powersnd /system/media/audio/PowerOn.ogg\n    disabled\n    oneshot\non property:service.bootanim.exit=0\n    start powersnd\non property:service.bootanim.exit=1\n    stop powersnd\n")
            val svc = BootMediaServices.resolve(root, "powersnd")!!
            assertEquals("powersnd", svc.name)
            assertEquals("/system/media/audio/PowerOn.ogg", svc.argv.last())
            assertFalse(svc.restart)
            assertEquals(listOf(true to "powersnd"), BootMediaServices.triggers(root, "service.bootanim.exit", "0"))
            assertEquals(listOf(false to "powersnd"), BootMediaServices.triggers(root, "service.bootanim.exit", "1"))
            assertEquals(listOf("powersnd"), BootMediaServices.touchWizBootMedia(root, "TouchWiz"))
            assertTrue(BootMediaServices.touchWizBootMedia(root, "AOSP").isEmpty())
        } finally { root.deleteRecursively() }
    }
    @Test fun powersndNotStartedUnlessInitDeclaresIt() {
        val root = Files.createTempDirectory("powersnd-undeclared").toFile()
        try {
            File(root, "system/bin").mkdirs()
            File(root, "system/bin/powersnd").writeText("elf")
            File(root, "init.rc").writeText("service other /system/bin/other\n")
            assertTrue(BootMediaServices.touchWizBootMedia(root, "TouchWiz").isEmpty())
        } finally { root.deleteRecursively() }
    }
    @Test fun powersndRunsSamsungPowerSoundPlayBinary() {
        val root = Files.createTempDirectory("powersnd-sec").toFile()
        try {
            File(root, "system/bin").mkdirs()
            File(root, "system/bin/samsungpowersoundplay").writeText("elf")
            File(root, "init.rc").writeText("service powersnd /system/bin/samsungpowersoundplay\n    class main\n    user media\n    group audio\n    disabled\n    oneshot\n")
            assertEquals(listOf("/system/bin/samsungpowersoundplay"), BootMediaServices.resolve(root, "powersnd")!!.argv)
            assertEquals(listOf("powersnd"), BootMediaServices.touchWizBootMedia(root, "TouchWiz"))
            File(root, "init.rc").writeText("service other /system/bin/other\n")
            assertEquals(listOf("/system/bin/samsungpowersoundplay"), BootMediaServices.resolve(root, "powersnd")!!.argv)
            assertTrue(BootMediaServices.touchWizBootMedia(root, "TouchWiz").isEmpty())
        } finally { root.deleteRecursively() }
    }
}
