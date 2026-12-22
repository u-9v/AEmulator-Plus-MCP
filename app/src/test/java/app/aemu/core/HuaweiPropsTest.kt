package app.aemu.core

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class HuaweiPropsTest {
    private fun put(root: File, rel: String, text: String) = File(root, rel).apply { parentFile.mkdirs(); writeText(text) }

    private fun tree(test: (File) -> Unit) {
        val root = Files.createTempDirectory("aemu-huawei").toFile()
        try {
            put(root, "system/emui/base/prop/local.prop", "ro.build.version.emui=EmotionUI_9.1.0\n")
            put(root, "product/etc/prop/local.prop", "ro.config.hw_x=1\n")
            put(root, "product/hw_oem/JAT-L03HW/prop/local.prop", "ro.config.marketing_name=Other\n")
            put(root, "product/hw_oem/JAT-L41HW/prop/local.prop", "ro.config.marketing_name=Y6s\nro.product.model=JAT-L41\n")
            put(root, "product/hw_oem/JAT-L41HW/xml/hw_launcher_default_config.xml", "<x/>")
            put(root, "product/special_cust/JAT-L41HW/hw/eu/prop/local.prop", "ro.a=b\n")
            put(root, "cust/hw/eu/prop/local.prop", "ro.hw.country=eu\n")
            test(root)
        } finally { root.deleteRecursively() }
    }

    @Test fun hwProductPartitionIsReadAndTheModelFollowsThePackageRegion() = tree { root ->
        File(root, "product").deleteRecursively()
        put(root, "hw_product/etc/prop/local.prop", "ro.config.hw_x=2\n")
        put(root, "hw_product/region_comm/oversea/prop/local.prop", "ro.config.sea=1\n")
        put(root, "hw_product/hw_oem/NOH-AN00/prop/local.prop", "ro.product.model=NOH-AN00\n")
        put(root, "hw_product/hw_oem/NOH-N04/prop/local.prop", "ro.product.model=NOH-N04\n")
        put(root, "hw_product/hw_oem/NOH-N29/prop/local.prop", "ro.product.model=NOH-NX9\n")
        put(root, "hw_product/special_cust/NOH-N29/hw/eu/prop/local.prop", "ro.config.eu=1\n")
        put(root, HuaweiProps.PACKAGE_NOTE, "update_sd_cust_X_hw_eu.zip\n")
        val r = HuaweiProps.resolve(root, emptyMap(), emptyMap(), emptyList())
        assertEquals("2", r.props["ro.config.hw_x"])
        assertEquals("NOH-NX9", r.props["ro.product.model"])
        assertEquals("1", r.props["ro.config.eu"])
        assertTrue(r.policyDirs.contains("/hw_product/etc"))
        assertTrue(r.policyDirs.indexOf("/hw_product/hw_oem/NOH-N29") < r.policyDirs.indexOf("/hw_product/etc"))
    }

    @Test fun nonHuaweiTreeIsIgnored() {
        val root = Files.createTempDirectory("aemu-plain").toFile()
        try { assertTrue(HuaweiProps.resolve(root, emptyMap(), emptyMap(), emptyList()).props.isEmpty()) } finally { root.deleteRecursively() }
    }

    @Test fun chainSetsEmuiAndModelAndOverridesUnknownManufacturer() = tree { root ->
        val r = HuaweiProps.resolve(root, emptyMap(), mapOf("ro.product.manufacturer" to "unknown"), listOf("JAT-L41 update"))
        assertEquals("EmotionUI_9.1.0", r.props["ro.build.version.emui"])
        assertEquals("Y6s", r.props["ro.config.marketing_name"])
        assertEquals("JAT-L41", r.props["ro.product.model"])
        assertEquals("HUAWEI", r.props["ro.product.manufacturer"])
    }

    @Test fun bootPropertyPicksTheModelDirectoryAndWins() = tree { root ->
        val r = HuaweiProps.resolve(root, mapOf("ro.hw.oemName" to "JAT-L03"), emptyMap(), emptyList())
        assertEquals("Other", r.props["ro.config.marketing_name"])
        val r2 = HuaweiProps.resolve(root, mapOf("ro.config.marketing_name" to "Mine"), emptyMap(), listOf("JAT-L41"))
        assertFalse(r2.props.containsKey("ro.config.marketing_name"))
    }

    @Test fun policyDirsListMostSpecificFirst() = tree { root ->
        val d = HuaweiProps.resolve(root, emptyMap(), emptyMap(), listOf("JAT-L41")).policyDirs
        assertEquals("/cust/hw/eu", d.first())
        assertTrue(d.indexOf("/product/hw_oem/JAT-L41HW") < d.indexOf("/system/emui/base"))
    }

    @Test fun policyDirsKeepTheProductLayerSoItsBootAnimationIsFound() = tree { root ->
        val d = HuaweiProps.resolve(root, emptyMap(), emptyMap(), listOf("JAT-L41")).policyDirs
        assertTrue(d.contains("/product/etc"))
        // a model or region folder still comes before the product layer
        assertTrue(d.indexOf("/product/hw_oem/JAT-L41HW") < d.indexOf("/product/etc"))
        assertTrue(d.indexOf("/product/etc") < d.indexOf("/system/emui/base"))
    }

    @Test fun noNeedPlaceholderNeverReplacesTheBuildIdentity() = tree { root ->
        put(root, "product/etc/prop/local.prop", "ro.config.hw_x=1\nro.build.display.id=no-need\nro.confg.hw_systemversion=no-need\nro.config.keep=no-need\n")
        val r = HuaweiProps.resolve(root, emptyMap(), mapOf("ro.build.display.id" to "System 9.1.0.040(1LOU)"), listOf("JAT-L41"))
        assertFalse(r.props.containsKey("ro.build.display.id"))
        assertFalse(r.props.containsKey("ro.confg.hw_systemversion"))
        assertEquals("no-need", r.props["ro.config.keep"])   // not a build / version property
        assertEquals("1", r.props["ro.config.hw_x"])
        assertTrue(HuaweiProps.isPlaceholder("ro.build.display.id", "No-Need"))
        assertFalse(HuaweiProps.isPlaceholder("ro.build.display.id", "JAT-L41 9.1.0"))
    }

    @Test fun customizationPackageNamePicksTheCustRegion() = tree { root ->
        put(root, "product/special_cust/JAT-L41HW/hw/eea/prop/local.prop", "ro.a.eea=1\n")
        put(root, "cust/hw/eea/prop/local.prop", "ro.hw.country=eea\n")
        // the names the importer noted are hints too, so the model and the region both come from them
        put(root, HuaweiProps.PACKAGE_NOTE, "update_sd_cust_JAT-L41HW_hw_eea.zip\nupdate_sd_preload_JAT-L41HW_hw_eea_R2.zip\n")
        val r = HuaweiProps.resolve(root, emptyMap(), emptyMap(), emptyList())
        assertEquals("eea", r.props["ro.hw.country"])
        assertEquals("1", r.props["ro.a.eea"])
        assertEquals("/cust/hw/eea", r.policyDirs.first())
        assertFalse(r.policyDirs.contains("/cust/hw/eu"))
        // a country the person typed wins over the package's name
        val r2 = HuaweiProps.resolve(root, mapOf("ro.hw.country" to "eu"), emptyMap(), listOf("JAT-L41"))
        assertEquals("/cust/hw/eu", r2.policyDirs.first())
    }

    @Test fun appManagedPropertiesAreNeverTaken() {
        assertTrue(HuaweiProps.managed("ro.sf.lcd_density"))
        assertTrue(HuaweiProps.managed("qemu.gles"))
        assertFalse(HuaweiProps.managed("ro.build.version.emui"))
    }
}
