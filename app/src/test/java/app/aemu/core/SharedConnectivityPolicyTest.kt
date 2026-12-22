package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedConnectivityPolicyTest {
    private val systemUiCrash =
        "E AndroidRuntime: FATAL EXCEPTION: main\n" +
        "Process: com.android.systemui, PID: 6001\n" +
        "java.lang.IllegalStateException: Service without Chimera impl\n" +
        "\tat android.net.wifi.sharedconnectivity.service.ISharedConnectivityService\$Stub\$Proxy.registerCallback(ISharedConnectivityService.java:274)\n" +
        "\tat android.net.wifi.sharedconnectivity.app.SharedConnectivityManager.registerCallbackInternal(SharedConnectivityManager.java:308)\n"

    private val tetherLine =
        "I ChimeraSrvcProxy: com.google.android.gms.magictether.service.TetherService returning NullBinder " +
        "for action com.google.android.gms.magictether.BIND"

    @Test fun recognisesTheSystemUiCrash() {
        assertTrue(SharedConnectivityPolicy.crashed(systemUiCrash))
    }

    /** system_server's geofence crash has the same exception text but a different frame: it is not this one */
    @Test fun geofenceCrashIsNotTheSystemUiCrash() {
        val geofence = "java.lang.IllegalStateException: Service without Chimera impl\n" +
            "\tat GeofenceProxy.setGeofenceHardwareInProviderLocked(GeofenceProxy.java:1)\n"
        assertFalse(SharedConnectivityPolicy.crashed(geofence))
        assertFalse(GeofenceProviderPolicy.crashed(systemUiCrash))
    }

    @Test fun namesTheClassFromPlayServicesOwnLogLine() {
        assertEquals(listOf("com.google.android.gms.magictether.service.TetherService"), SharedConnectivityPolicy.components(tetherLine))
    }

    @Test fun readsTheRawLogDeviceFormatToo() {
        val raw = "\u0004ChimeraSrvcProxy\u0000com.google.android.gms.x.Y returning NullBinder for action ${SharedConnectivityPolicy.ACTION_PLATFORM}\u0000"
        assertEquals(listOf("com.google.android.gms.x.Y"), SharedConnectivityPolicy.components(raw))
    }

    @Test fun otherNullBinderActionsAreLeftAlone() {
        val other = "I ChimeraSrvcProxy: com.google.android.gms.chimera.PersistentBoundBrokerService returning NullBinder for action android.net.action.RECOMMEND_NETWORKS"
        assertEquals(emptyList<String>(), SharedConnectivityPolicy.components(other))
    }

    @Test fun repeatedLinesGiveOneTarget() {
        assertEquals(1, SharedConnectivityPolicy.components("$tetherLine\n$tetherLine\n").size)
    }

    @Test fun fallsBackToTheKnownClassWhenTheLogNamesNone() {
        assertEquals(listOf(SharedConnectivityPolicy.FALLBACK_COMPONENT), SharedConnectivityPolicy.targets(""))
        assertEquals(listOf("com.google.android.gms.magictether.service.TetherService"), SharedConnectivityPolicy.targets(tetherLine))
    }

    /** the restrictions edit is the one the geofence fix uses; check it with this component */
    @Test fun switchesTheClassOffInPackageRestrictions() {
        val xml = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<package-restrictions>\n</package-restrictions>\n"
        val out = GeofenceProviderPolicy.disable(xml, SharedConnectivityPolicy.PACKAGE, SharedConnectivityPolicy.FALLBACK_COMPONENT)
        assertNotNull(out)
        assertTrue(out!!.contains("<pkg name=\"com.google.android.gms\">"))
        assertTrue(out.contains("<item name=\"${SharedConnectivityPolicy.FALLBACK_COMPONENT}\" />"))
        // and doing it again changes nothing
        assertNull(GeofenceProviderPolicy.disable(out, SharedConnectivityPolicy.PACKAGE, SharedConnectivityPolicy.FALLBACK_COMPONENT))
    }

    private val dumpDisabled =
        "    User 0: ceDataInode=1 installed=true hidden=false enabled=0\n" +
        "      gids=[3003]\n" +
        "      disabledComponents:\n" +
        "        com.google.android.gms.magictether.service.TetherService\n" +
        "      enabledComponents:\n" +
        "        a.b.C\n" +
        "    User 10: ceDataInode=2 installed=true\n" +
        "      disabledComponents:\n" +
        "        x.y.OnlyUser10\n"

    @Test fun readsTheDisabledComponentsOfUser0Only() {
        assertEquals(setOf("com.google.android.gms.magictether.service.TetherService"), SharedConnectivityPolicy.disabledForUser0(dumpDisabled))
    }

    @Test fun markerCountsWhileTheComponentIsStillOff() {
        assertTrue(SharedConnectivityPolicy.stillSwitchedOff("1", dumpDisabled))
        assertTrue(SharedConnectivityPolicy.stillSwitchedOff("com.google.android.gms.magictether.service.TetherService\n", dumpDisabled))
    }

    /** a data reset wipes the restrictions but not the marker: the marker must not be believed then */
    @Test fun markerIsStaleAfterADataReset() {
        val fresh = "    User 0: ceDataInode=1 installed=true hidden=false enabled=0\n      gids=[3003]\n"
        assertFalse(SharedConnectivityPolicy.stillSwitchedOff("1", fresh))
        assertFalse(SharedConnectivityPolicy.stillSwitchedOff("com.google.android.gms.x.Other", dumpDisabled))
        assertFalse(SharedConnectivityPolicy.stillSwitchedOff("1", ""))
    }
}
