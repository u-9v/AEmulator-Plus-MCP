package app.aemu.importer

import app.aemu.importer.tools.FirmwareToolset
import org.junit.Assert.assertEquals
import org.junit.Test

class ImportThreadsTest {
    @Test fun defaultImportThreadsFollowsCpuCount() {
        assertEquals(1, FirmwareToolset.defaultImportThreads(0))
        assertEquals(1, FirmwareToolset.defaultImportThreads(1))
        assertEquals(1, FirmwareToolset.defaultImportThreads(2))
        assertEquals(2, FirmwareToolset.defaultImportThreads(3))
        assertEquals(2, FirmwareToolset.defaultImportThreads(4))
        assertEquals(4, FirmwareToolset.defaultImportThreads(5))
        assertEquals(4, FirmwareToolset.defaultImportThreads(6))
        assertEquals(4, FirmwareToolset.defaultImportThreads(8))
        assertEquals(6, FirmwareToolset.defaultImportThreads(9))
        assertEquals(6, FirmwareToolset.defaultImportThreads(10))
        assertEquals(6, FirmwareToolset.defaultImportThreads(16))
    }
}
