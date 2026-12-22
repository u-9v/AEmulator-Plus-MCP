package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 2026-12-19: itel S688LN (Unisoc, Android 15). system_server's UmmdConnection.waitForConnection waited for the ummd socket
 * inside ActivityManagerService's lock, so every system app failed to complete startup. ummd lives in system_ext, which the
 * plan did not start programs from.
 */
class UnisocUmmdTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun write(root: File, rel: String, text: String = "") =
        File(root, rel).also { it.parentFile?.mkdirs(); it.writeText(text) }

    @Test
    fun predicateMatchesOnlyUmmd() {
        assertTrue(InitPlan.isUnisocUmmd("/system_ext/bin/ummd"))
        assertTrue(InitPlan.isUnisocUmmd("/system/system_ext/bin/ummd"))
        assertFalse(InitPlan.isUnisocUmmd("/system/bin/ummd"))
        assertFalse(InitPlan.isUnisocUmmd("/system_ext/bin/mmlistservice"))
    }

    @Test
    fun planStartsUmmdBeforeZygoteAndNotOnDemand() {
        val root = tmp.newFolder("root")
        write(root, "system/bin/ummd")
        write(root, "system_ext/bin/ummd")
        write(root, "system/bin/app_process64")
        val init = write(root, "init.rc", "service zygote /system/bin/app_process64 -Xzygote /system/bin --zygote --start-system-server\n    class main\n")
        val ummdRc = write(root, "system_ext/etc/init/ummd.rc",
            "service ummd /system_ext/bin/ummd\n    class core\n    user root\n    socket ummd stream 0660 system system\n")
        val plan = InitPlan.plan(InitPlan.parse(listOf(init, ummdRc)), 35, root)
        val names = plan.map { it.name }
        val u = plan.firstOrNull { it.name == "ummd" }
        assertTrue("ummd in plan: $names", u != null)
        assertTrue("ummd before zygote: $names", names.indexOf("ummd") < names.indexOf("zygote"))
        assertFalse(u!!.onDemand)
        assertEquals(setOf("ummd"), u.sockets.keys)
    }
}
