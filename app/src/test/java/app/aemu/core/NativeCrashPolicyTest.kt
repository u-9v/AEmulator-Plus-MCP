package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The guest log of issue #251 (Masstel N660s, MT6735, Android 6.0). All five configurations of that issue end the
 * same way: system_server dies with SIGSEGV and zygote exits with 137 after it. The excerpts are the log's own lines.
 */
class NativeCrashPolicyTest {
    /** The default configuration: drmserver dies in its Binder_1 thread at MediaTek's poison value, then system_server. */
    private val drvbLog = """
        E DrmMtkPlugIn: onOpenDecryptSession() : This is not a MTK platform!
        E DrmCtaPlugIn: [ERROR]onOpenDecryptSession() : This is not a MTK platform!
        F aemu_crash: *** SIGSEGV pid 7604 tid 7851 addr 0xddeeaadd
        F aemu_crash: thread Binder_1
        F aemu_crash: maps exec 116 stack end 0x43a7f000
        F aemu_crash: pc 0x0040ac0a /system/bin/drmserver+0x0000ac0a
        F aemu_crash: lr 0x00000000 ?
        F aemu_crash: *** SIGSEGV pid 8079 tid 8079 addr 0x00000000
        F aemu_crash: thread system_server
        F aemu_crash: maps exec 156 stack end 0x40801000
        F aemu_crash: pc 0x46e3b022 /system/lib/libnativecheck-jni.so+0x00001022
        F aemu_crash: lr 0x40824481 [vdso]+0x00000481
        I Zygote: Process 8079 exited due to signal (11)
        E Zygote: Exit zygote because system server (8079) has terminated
    """.trimIndent()

    /** The same run as the guest writes it into dev/log/main: one record per line, the tag in front of the text. */
    private val drvbRaw = "\u0007aemu_crash\u0000*** SIGSEGV pid 8079 tid 8079 addr 0x00000000\u0000" +
        "\u0007aemu_crash\u0000thread system_server\u0000" +
        "\u0007aemu_crash\u0000maps exec 156 stack end 0x40801000\u0000" +
        "\u0007aemu_crash\u0000pc 0x46e3b022 /system/lib/libnativecheck-jni.so+0x00001022\u0000" +
        "\u0004Zygote\u0000Process 8079 exited due to signal (11)\u0000" +
        "\u0004Zygote\u0000Exit zygote because system server (8079) has terminated\u0000"

    /** The first configuration of the issue: the crash is in ART itself, at the value MediaTek's check writes. */
    private val artLog = """
        F aemu_crash: *** SIGSEGV pid 23667 tid 23667 addr 0xddeeaadd
        F aemu_crash: thread system_server
        F aemu_crash: maps exec 154 stack end 0x40801000
        F aemu_crash: pc 0x43bddb42 /system/lib/libart.so+0x0031db42
        F aemu_crash: lr 0x407ff4e0 ?
        I Zygote: Process 23667 exited due to signal (11)
        E Zygote: Exit zygote because system server (23667) has terminated
    """.trimIndent()

    /**
     * The wording of the zygote's lines on Android 14 and later (issue #242): the number of the signal stands without
     * the brackets and the name of the signal behind it, and the pid of the system server is written with its name.
     */
    private val modernLog = """
        I Zygote: Process 16554 exited due to signal 9 (Killed)
        E Zygote: Exit zygote because system server (pid 16554) has terminated
    """.trimIndent()

    @Test fun findsEveryCrashOfTheLog() {
        val crashes = NativeCrashPolicy.crashes(drvbLog)
        assertEquals(2, crashes.size)
        assertEquals("SIGSEGV", crashes[0].signal)
        assertEquals(7604, crashes[0].pid)
        assertEquals(7851, crashes[0].tid)
        assertEquals(0xddeeaaddL, crashes[0].addr)
        assertEquals("Binder_1", crashes[0].thread)
        assertEquals("drmserver", crashes[0].moduleName)
        assertEquals("0x0000ac0a", crashes[0].offset)
    }

    @Test fun picksTheCrashOfSystemServerAndNotTheOneBeforeIt() {
        val crash = NativeCrashPolicy.systemServerCrash(drvbLog)
        assertNotNull(crash)
        assertEquals(8079, crash!!.pid)
        assertEquals("system_server", crash.thread)
        assertEquals("libnativecheck-jni.so", crash.moduleName)
        assertEquals(0L, crash.addr)
        assertEquals("0x46e3b022", crash.pc)
    }

    @Test fun readsTheRawFormOfTheGuestLog() {
        val crashes = NativeCrashPolicy.crashes(drvbRaw)
        assertEquals(1, crashes.size)
        assertEquals(8079, crashes[0].pid)
        assertEquals("system_server", crashes[0].thread)
        assertEquals("libnativecheck-jni.so", crashes[0].moduleName)
        assertNotNull(NativeCrashPolicy.message(drvbRaw))
    }

    @Test fun readsTheProcessZygoteReported() {
        assertEquals(8079 to 11, NativeCrashPolicy.zygoteVictim(drvbLog))
        assertEquals(23667 to 11, NativeCrashPolicy.zygoteVictim(artLog))
        assertNull(NativeCrashPolicy.zygoteVictim("I Zygote: Process 8079 exited due to signal (11)"))
    }

    @Test fun readsTheWordingOfTheNewerAndroidVersions() {
        // Android 14 and later: the signal without the brackets, the pid with its name in front of it
        assertEquals(16554 to 9, NativeCrashPolicy.zygoteVictim(modernLog))
    }

    @Test fun theSignalIsTakenFromTheProcessOfTheSystemServer() {
        // an app of the guest died of a signal first: its line must not be taken for the system server's
        val log = "I Zygote: Process 4242 exited due to signal (11)\n" +
            "I Zygote: Process 16554 exited due to signal 9 (Killed)\n" +
            "E Zygote: Exit zygote because system server (pid 16554) has terminated"
        assertEquals(16554 to 9, NativeCrashPolicy.zygoteVictim(log))
    }

    @Test fun theLastRunOfTheLogIsTheOneThatIsReported() {
        // a log of several runs holds the lines of all of them: the last run is the one the host reports
        val log = "I Zygote: Process 8079 exited due to signal (11)\n" +
            "E Zygote: Exit zygote because system server (8079) has terminated\n" +
            "F aemu_crash: *** SIGSEGV pid 23667 tid 23667 addr 0xddeeaadd\n" +
            "F aemu_crash: thread system_server\n" +
            "F aemu_crash: pc 0x43bddb42 /system/lib/libart.so+0x0031db42\n" +
            "I Zygote: Process 23667 exited due to signal (11)\n" +
            "E Zygote: Exit zygote because system server (23667) has terminated"
        assertEquals(23667 to 11, NativeCrashPolicy.zygoteVictim(log))
        assertEquals(23667, NativeCrashPolicy.systemServerCrash(log)!!.pid)
    }

    @Test fun aCrashOfAnotherProcessIsNotTheCauseOfTheSystemServer() {
        // the app of the guest crashed, the system server was killed without a crash record of its own
        val log = "F aemu_crash: *** SIGSEGV pid 4242 tid 4242 addr 0x00000000\n" +
            "F aemu_crash: thread RenderThread\n" +
            "I Zygote: Process 16554 exited due to signal 9 (Killed)\n" +
            "E Zygote: Exit zygote because system server (pid 16554) has terminated"
        assertNull(NativeCrashPolicy.systemServerCrash(log))
    }

    @Test fun theMessageNamesTheCrashAndNotTheKillThatFollowed() {
        val msg = NativeCrashPolicy.message(drvbLog)
        assertNotNull(msg)
        assertTrue(msg!!.contains("system_server (pid 8079)"))
        assertTrue(msg.contains("SIGSEGV"))
        assertTrue(msg.contains("libnativecheck-jni.so"))
        assertTrue(msg.contains("137"))
        assertTrue(msg.contains("end of that chain"))
        assertFalse(msg.contains("cause not established"))
    }

    @Test fun theMessageExplainsTheMediaTekCheck() {
        val msg = NativeCrashPolicy.message(drvbLog)
        assertNotNull(msg)
        assertTrue(msg!!.contains("DRVB"))
        assertTrue(msg.contains("0xddeeaadd"))
        assertTrue(msg.contains("This is not a MTK platform!"))
    }

    @Test fun thePoisonValueOfTheCheckIsRecognizedWithoutItsText() {
        // the same crash, but the log does not have the DRM plug-in's line (it is in another buffer)
        val msg = NativeCrashPolicy.message(artLog)
        assertNotNull(msg)
        assertTrue(msg!!.contains("libart.so"))
        assertTrue(msg.contains("DRVB"))
        assertTrue(msg.contains("system_server (pid 23667)"))
    }

    @Test fun aLogWithoutTheChainHasNoMessage() {
        assertNull(NativeCrashPolicy.message(""))
        assertNull(NativeCrashPolicy.message("I Zygote: Process 8079 exited due to signal (11)"))
        // a crash of another process alone does not explain the zygote's exit
        assertNull(NativeCrashPolicy.message(drvbLog.substringBefore("*** SIGSEGV pid 8079")))
    }

    @Test fun theChainWithoutTheCrashRecordStillNamesTheSignal() {
        val msg = NativeCrashPolicy.message(
            "I Zygote: Process 8079 exited due to signal (11)\n" +
                "E Zygote: Exit zygote because system server (8079) has terminated"
        )
        assertNotNull(msg)
        assertTrue(msg!!.contains("system_server (pid 8079)"))
        assertTrue(msg.contains("signal 11"))
    }
}
