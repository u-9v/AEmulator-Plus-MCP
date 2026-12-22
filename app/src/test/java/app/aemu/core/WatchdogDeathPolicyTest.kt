package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The guest log of issue #242 (arm64 LineageOS 23.1, zygote exits with 137 after the boot animation). The excerpts
 * are the log's own lines: Android's own Watchdog killed system_server, and the zygote killed itself afterwards.
 */
class WatchdogDeathPolicyTest {
    /** Android 15 and later write the time the main thread was blocked behind the place it was blocked in. */
    private val modernLog = """
        W Watchdog: *** WATCHDOG KILLING SYSTEM PROCESS: Blocked in handler on main thread (main) for 65s
        W Watchdog: main annotated stack trace:
        W Watchdog:     at android.os.HwBinder.getService(Native Method)
        W Watchdog:     at android.hardware.health.V2_0.IHealth.getService(IHealth.java:60)
        W Watchdog:     at com.android.server.health.HealthServiceWrapperHidl.IHealthSupplier.get(HealthServiceWrapperHidl.java:265)
        W Watchdog:     at com.android.server.BatteryService.onStart(BatteryService.java:509)
        W Watchdog: *** GOODBYE!
        I Zygote: Process 16554 exited due to signal 9 (Killed)
        E Zygote: Exit zygote because system server (pid 16554) has terminated
    """.trimIndent()

    /** Android 13 writes the line without the time behind it (issue #141). */
    private val olderLog = """
        W Watchdog: *** WATCHDOG KILLING SYSTEM PROCESS: Blocked in handler on main thread (main)
        W Watchdog: main annotated stack trace:
        W Watchdog:     at android.view.SurfaceControl.nativeGetPhysicalDisplayIds(Native Method)
        W Watchdog:     at android.view.SurfaceControl.getPhysicalDisplayIds(SurfaceControl.java:1810)
        W Watchdog: *** GOODBYE!
    """.trimIndent()

    /** Some versions write "null" behind the mark when they could not name the place (issue #211). */
    private val unnamedLog = """
        W Watchdog: *** WATCHDOG KILLING SYSTEM PROCESS: null
    """.trimIndent()

    @Test fun theLogShowsThatTheWatchdogKilledTheSystem() {
        assertTrue(WatchdogDeathPolicy.killed(modernLog))
        assertTrue(WatchdogDeathPolicy.killed(olderLog))
        assertTrue(WatchdogDeathPolicy.killed(unnamedLog))
        assertFalse(WatchdogDeathPolicy.killed("I Zygote: Process 16554 exited due to signal 9 (Killed)"))
        assertFalse(WatchdogDeathPolicy.killed(""))
    }

    @Test fun thePlaceTheWatchdogNamesIsRead() {
        assertEquals("Blocked in handler on main thread (main) for 65s", WatchdogDeathPolicy.reason(modernLog))
        assertEquals("Blocked in handler on main thread (main)", WatchdogDeathPolicy.reason(olderLog))
        // the version that could not name the place has no reason to give
        assertNull(WatchdogDeathPolicy.reason(unnamedLog))
        assertNull(WatchdogDeathPolicy.reason(""))
    }

    @Test fun theStackTraceOfTheMainThreadIsRead() {
        val frames = WatchdogDeathPolicy.mainThreadFrames(modernLog)
        assertTrue(frames.isNotEmpty())
        assertEquals("android.os.HwBinder.getService(Native Method)", frames[0])
        assertEquals("android.hardware.health.V2_0.IHealth.getService(IHealth.java:60)", frames[1])
        assertTrue(frames.size <= 8)
        assertTrue(WatchdogDeathPolicy.mainThreadFrames(unnamedLog).isEmpty())
    }

    @Test fun theMessageNamesTheWatchdogAndNotTheKillThatFollowed() {
        val msg = WatchdogDeathPolicy.message(modernLog)
        assertNotNull(msg)
        assertTrue(msg!!.contains("Watchdog"))
        assertTrue(msg.contains("137"))
        assertTrue(msg.contains("end of that chain"))
        assertFalse(msg.contains("cause not established"))
        // the place the main thread was stuck in is what the guest has to answer faster
        assertTrue(msg.contains("android.os.HwBinder.getService"))
        assertTrue(msg.contains("android.hardware.health.V2_0.IHealth.getService"))
    }

    @Test fun theMessageWorksWithoutThePlaceAndWithoutTheTrace() {
        val msg = WatchdogDeathPolicy.message(unnamedLog)
        assertNotNull(msg)
        assertTrue(msg!!.contains("Watchdog"))
        assertFalse(msg.contains("stuck in"))
    }

    @Test fun aLogWithoutTheWatchdogHasNoMessage() {
        assertNull(WatchdogDeathPolicy.message(""))
        assertNull(WatchdogDeathPolicy.message("I Zygote: Process 16554 exited due to signal 9 (Killed)"))
    }

    @Test fun theLastRunOfTheLogIsTheOneThatIsReported() {
        // a log of several runs holds the trace of every one of them: the last run is the one the host reports
        val log = olderLog + "\n" + modernLog
        assertEquals("Blocked in handler on main thread (main) for 65s", WatchdogDeathPolicy.reason(log))
        assertEquals("android.os.HwBinder.getService(Native Method)", WatchdogDeathPolicy.mainThreadFrames(log)[0])
    }

    @Test fun theNativeCrashPolicyNamesTheWatchdogWhenNothingCrashed() {
        // issue #242: nothing crashed, the Watchdog killed system_server and the zygote killed itself afterwards
        val msg = NativeCrashPolicy.message(modernLog)
        assertNotNull(msg)
        assertTrue(msg!!.contains("Watchdog"))
        assertTrue(msg.contains("137"))
        // the native crash of the system server is the nearer cause, so it wins over the Watchdog
        val crash = "F aemu_crash: *** SIGSEGV pid 8079 tid 8079 addr 0x00000000\n" +
            "F aemu_crash: thread system_server\n" +
            "F aemu_crash: pc 0x46e3b022 /system/lib/libnativecheck-jni.so+0x00001022\n" +
            "I Zygote: Process 8079 exited due to signal (11)\n" +
            "E Zygote: Exit zygote because system server (8079) has terminated"
        assertTrue(NativeCrashPolicy.message(crash)!!.contains("SIGSEGV"))
    }
}
