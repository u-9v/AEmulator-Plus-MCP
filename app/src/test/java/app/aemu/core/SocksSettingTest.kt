/* Added for AEmulator Plus: SOCKS5 proxy for VMs. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SocksSettingTest {
    @Test fun offByDefaultAlsoForSavedVmsThatNeverHadIt() {
        assertFalse(VmSettings().socks)
        assertFalse(VmSettings.fromJson(JSONObject()).socks)
        assertFalse(VmSettings.fromJson(null).socks)
        assertEquals(1080, VmSettings.fromJson(JSONObject()).socksPort)
    }

    @Test fun survivesJsonRoundTrip() {
        val s = VmSettings(socks = true, socksHost = "10.0.0.2", socksPort = 9050, socksUser = "bob", socksPass = "pw")
        val r = VmSettings.fromJson(s.toJson())
        assertTrue(r.socks); assertEquals("10.0.0.2", r.socksHost); assertEquals(9050, r.socksPort)
        assertEquals("bob", r.socksUser); assertEquals("pw", r.socksPass)
    }

    @Test fun theProxyTypeIsSavedAndOlderVmsAreSocks5() {
        assertEquals("socks5", VmSettings().proxyType)
        assertEquals("socks5", VmSettings.fromJson(JSONObject().put("socks", true)).proxyType)           // saved before the type existed
        for (t in listOf("socks5", "http", "https")) assertEquals(t, VmSettings.fromJson(VmSettings(socks = true, proxyType = t).toJson()).proxyType)
        assertEquals("socks5", VmSettings.fromJson(JSONObject().put("proxyType", "ftp")).proxyType)
    }

    @Test fun badSavedValuesFallBack() {
        val o = JSONObject().put("socksPort", 99999).put("socksHost", "a b/c;d")
        val r = VmSettings.fromJson(o)
        assertEquals(1080, r.socksPort)
        assertEquals("abcd", r.socksHost)
        assertEquals(1080, VmSettings.fromJson(JSONObject().put("socksPort", 0)).socksPort)
    }

    @Test fun hostCleaningKeepsNamesAndAddresses() {
        assertEquals("proxy.example.com", VmSettings.cleanSocksHost("proxy.example.com"))
        assertEquals("::1", VmSettings.cleanSocksHost("::1"))
        assertEquals("192.168.1.5", VmSettings.cleanSocksHost(" 192.168.1.5 "))
        assertEquals("hostname", VmSettings.cleanSocksHost("host/name"))
    }

    @Test fun anExportedVmDoesNotCarryTheProxyOrItsLogin() {
        val s = VmSettings(socks = true, socksHost = "10.0.0.2", socksUser = "bob", socksPass = "pw", proxyType = "https", vpn = false)
        val json = JSONObject().put("id", "x").put("settings", s.toJson()).toString()
        val out = JSONObject(VmArchive.withoutProxy(json))
        val st = out.getJSONObject("settings")
        for (k in listOf("socks", "socksHost", "socksPort", "socksUser", "socksPass", "proxyType")) assertFalse(st.has(k))
        assertFalse(out.toString().contains("\"pw\""))
        assertTrue(st.has("vpn"))                                       // everything else stays
        assertFalse(VmSettings.fromJson(st).socks)
    }
}
