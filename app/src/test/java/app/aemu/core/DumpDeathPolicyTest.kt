package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DumpDeathPolicyTest {
    // what the SM-G610M log showed, in logcat text form
    private val chain = """
        I zygote: libdebuggerd_client: started dumping process 31671
        E libbacktrace: bool BacktraceCurrent::UnwindThread(size_t): Timed out waiting for signal handler to get ucontext data.
        F libc: attempted to use currently-in-use fallback allocator
        E libc: recursed signal handler call, exiting
        I Zygote: Process 31671 exited cleanly (1)
    """.trimIndent()

    @Test fun recognisesTheChain() {
        assertEquals(31671, DumpDeathPolicy.pid(chain))
        assertTrue(DumpDeathPolicy.died(chain))
    }

    @Test fun recognisesTheRawLogForm() {
        val raw = "\u0004zygote\u0000libdebuggerd_client: started dumping process 31671\u0000" +
            "\u0006libc\u0000recursed signal handler call, exiting\u0000" +
            "\u0004Zygote\u0000Process 31671 exited cleanly (1)\u0000"
        assertEquals(31671, DumpDeathPolicy.pid(raw))
    }

    @Test fun anotherProcessThatExitedIsNotIt() {
        // the dumped process is still alive; some other process ended with status 1
        val log = chain.replace("Process 31671 exited cleanly (1)", "Process 2222 exited cleanly (1)")
        assertNull(DumpDeathPolicy.pid(log))
    }

    @Test fun aCleanExitWithAnotherCodeIsNotIt() {
        assertFalse(DumpDeathPolicy.died(chain.replace("exited cleanly (1)", "exited cleanly (0)")))
    }

    @Test fun needsTheRecursionLine() {
        assertFalse(DumpDeathPolicy.died(chain.replace("recursed signal handler call, exiting", "something else")))
    }

    @Test fun anUnrelatedLogIsNotIt() {
        assertFalse(DumpDeathPolicy.died("I Zygote: Process 12 exited cleanly (1)"))
        assertFalse(DumpDeathPolicy.died(""))
    }
}
