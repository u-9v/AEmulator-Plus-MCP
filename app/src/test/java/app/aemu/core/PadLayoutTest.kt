package app.aemu.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PadLayoutTest {
    /** Records what reaches the guest. */
    private class Rec : PadSink {
        val log = ArrayList<String>()
        override fun button(code: Int, down: Boolean) { log.add("btn $code ${if (down) 1 else 0}") }
        override fun dpad(dir: Int, down: Boolean) { log.add("dpad $dir ${if (down) 1 else 0}") }
        override fun trigger(left: Boolean, value: Float) { log.add("trig ${if (left) "L" else "R"} $value") }
        override fun key(scanCode: Int, down: Boolean) { log.add("key $scanCode ${if (down) 1 else 0}") }
        override fun touch(id: Int, x: Float, y: Float, down: Boolean) { log.add("touch $id ${if (down) 1 else 0}") }
        override fun axes(values: Map<Int, Int>) { log.add("axes $values") }
        override fun releaseAll() { log.add("release") }
    }

    // ---- bindings ----

    @Test fun bindingsSurviveTheirTextForm() {
        val all = listOf(PadBinding.NONE, PadBinding.pad(GamepadProtocol.BTN_A), PadBinding.dpad(3), PadBinding.trigger(true),
            PadBinding.trigger(false), PadBinding.key(30), PadBinding.touch(0.25f, 0.75f))
        for (b in all) assertEquals(b.encode(), b, PadBinding.decode(b.encode()))
    }

    @Test fun nonsenseDecodesToNothing() {
        for (s in listOf(null, "", "pad", "pad:9999", "pad:x", "dpad:7", "trig:2", "key:0", "key:100000", "touch:1", "touch:a,b", "touch:NaN,1", "warp:1"))
            assertTrue("$s", PadBinding.decode(s).isNone)
    }

    @Test fun touchIsClampedIntoTheScreen() {
        val t = PadBinding.touch(-3f, 9f)
        assertEquals(0f, t.x, 0f); assertEquals(1f, t.y, 0f)
    }

    // ---- elements and profiles ----

    @Test fun slotsFollowTheKind() {
        assertEquals(1, PadElement.button("A", PadBinding.NONE, 0.5f, 0.5f).slots)
        assertEquals(4, PadElement.dpad(0.5f, 0.5f).slots)
        assertEquals(0, PadElement.stick(StickMode.LEFT, 0.5f, 0.5f).slots)
        assertEquals(4, PadElement.stick(StickMode.KEYS, 0.5f, 0.5f).slots)
    }

    @Test fun switchingAStickToKeysGivesItFourEmptyBindings() {
        val s = PadElement.stick(StickMode.LEFT, 0.5f, 0.5f).withStickMode(StickMode.KEYS)
        assertEquals(List(4) { PadBinding.NONE }, s.bindings)
        assertEquals(0, s.withStickMode(StickMode.RIGHT).bindings.size)
    }

    @Test fun sanitizingKeepsEverythingInRange() {
        val e = PadElement("x", PadKind.DPAD, "a very long label indeed", Float.NaN, 5f, 99f, 50f, -1f, toggle = true).sanitized()
        assertEquals(0.5f, e.cx, 0f); assertEquals(1f, e.cy, 0f)
        assertEquals(PadElement.MAX_SIZE, e.size, 0f)
        assertEquals(1f, e.aspect, 0f)             // a D-pad is square
        assertEquals(PadElement.MIN_OPACITY, e.opacity, 0f)
        assertFalse(e.toggle)
        assertEquals(PadElement.MAX_LABEL, e.label.length)
        assertEquals(4, e.bindings.size)
    }

    @Test fun theDefaultProfileHasEveryPadControlAndOneBindingForEachButton() {
        val d = PadProfile.default()
        assertTrue(d.builtIn)
        val padCodes = d.elements.filter { it.kind == PadKind.BUTTON }.map { it.bindings[0] }
        assertTrue(padCodes.all { !it.isNone })
        for (code in GamepadProtocol.BUTTONS.keys) {
            // L2 / R2 are the analog triggers; every other pad button has its own element
            if (code == GamepadProtocol.BTN_TL2 || code == GamepadProtocol.BTN_TR2) continue
            assertTrue("button $code", padCodes.any { it.kind == BindKind.PAD && it.code == code })
        }
        assertEquals(2, d.elements.count { it.kind == PadKind.STICK })
        assertEquals(1, d.elements.count { it.kind == PadKind.DPAD })
        assertEquals(d.elements.size, d.elements.map { it.id }.toSet().size)
    }

    @Test fun aCopyNeverSharesIdsWithItsOriginal() {
        val d = PadProfile.default()
        val c = d.copyAs("Mine")
        assertFalse(c.builtIn)
        assertNotEquals(d.id, c.id)
        assertTrue(c.elements.map { it.id }.intersect(d.elements.map { it.id }.toSet()).isEmpty())
        assertEquals(d.elements.map { it.label }, c.elements.map { it.label })
    }

    @Test fun aProfileHoldsAtMostSixtyFourElements() {
        var p = PadProfile("p", "p", emptyList())
        repeat(80) { p = p.add(PadElement.button("b", PadBinding.NONE, 0.5f, 0.5f)) }
        assertEquals(PadProfile.MAX_ELEMENTS, p.elements.size)
    }

    // ---- JSON ----

    @Test fun anExportedProfileComesBackTheSame() {
        val p = PadProfile.default().copy(name = "Racing").let { base ->
            base.add(PadElement.button("Jump", PadBinding.touch(0.3f, 0.6f), 0.5f, 0.5f, 0.2f, 2f, PadShape.SQUARE).copy(toggle = true, opacity = 0.4f))
                .add(PadElement.stick(StickMode.KEYS, 0.2f, 0.3f))
        }.sanitized()
        val back = PadJson.import(PadJson.export(p)).single()
        assertEquals(p.name, back.name)
        assertEquals(p.opacity, back.opacity, 0.0001f)
        assertEquals(p.elements.size, back.elements.size)
        for ((a, b) in p.elements.zip(back.elements)) {
            assertEquals(a.id, b.id); assertEquals(a.kind, b.kind); assertEquals(a.label, b.label)
            assertEquals(a.cx, b.cx, 0.0001f); assertEquals(a.cy, b.cy, 0.0001f); assertEquals(a.size, b.size, 0.0001f)
            assertEquals(a.aspect, b.aspect, 0.0001f); assertEquals(a.opacity, b.opacity, 0.0001f)
            assertEquals(a.shape, b.shape); assertEquals(a.toggle, b.toggle); assertEquals(a.stickMode, b.stickMode)
            assertEquals(a.slotBindings(), b.slotBindings())
        }
    }

    @Test fun filesThatAreNotProfilesImportAsNothing() {
        for (s in listOf("", "not json", "{}", "[]", "{\"format\":\"other\"}", "{\"format\":\"aemu-pad-profile\",\"version\":99,\"profile\":{}}"))
            assertTrue(s, PadJson.import(s).isEmpty())
    }

    @Test fun importedGarbageIsCleanedUp() {
        val text = """{"format":"aemu-pad-profile","version":1,"profile":{"name":"  ","opacity":7,"elements":[
            {"id":"a","kind":"BUTTON","label":"A","cx":-4,"cy":2,"size":0,"aspect":99,"bindings":["pad:304","key:abc"]},
            {"id":"a","kind":"DPAD","bindings":["dpad:0"]},
            {"id":"z","kind":"WARP"}]}}"""
        val p = PadJson.import(text).single()
        assertEquals("Profile", p.name)
        assertEquals(1f, p.opacity, 0f)
        assertEquals(2, p.elements.size)                  // the unknown kind is dropped
        assertEquals(2, p.elements.map { it.id }.toSet().size)   // the repeated id is made new
        val a = p.elements[0]
        assertEquals(0f, a.cx, 0f); assertEquals(1f, a.cy, 0f)
        assertEquals(PadElement.MIN_SIZE, a.size, 0f); assertEquals(PadElement.MAX_ASPECT, a.aspect, 0f)
        assertEquals(listOf(PadBinding.pad(GamepadProtocol.BTN_A)), a.slotBindings())
        assertEquals(List(4) { PadBinding.NONE }.drop(1), p.elements[1].slotBindings().drop(1))
    }

    // ---- binding engine ----

    @Test fun aBindingGoesDownAndUpOnce() {
        val r = Rec(); val a = PadActions(r)
        a.set("e1", PadBinding.pad(304), true); a.set("e1", PadBinding.pad(304), true)
        a.set("e1", PadBinding.pad(304), false); a.set("e1", PadBinding.pad(304), false)
        assertEquals(listOf("btn 304 1", "btn 304 0"), r.log)
    }

    @Test fun twoElementsOnTheSameTargetShareIt() {
        val r = Rec(); val a = PadActions(r)
        val k = PadBinding.key(30)
        a.set("e1", k, true); a.set("e2", k, true)
        a.set("e1", k, false)
        assertEquals(listOf("key 30 1"), r.log)       // e2 still holds it
        a.set("e2", k, false)
        assertEquals(listOf("key 30 1", "key 30 0"), r.log)
    }

    @Test fun everyKindReachesItsOwnSinkCall() {
        val r = Rec(); val a = PadActions(r)
        a.set("e", PadBinding.dpad(2), true); a.set("e", PadBinding.trigger(true), true); a.set("e", PadBinding.trigger(false), true)
        a.set("e", PadBinding.touch(0.5f, 0.5f), true); a.set("e", PadBinding.NONE, true)
        assertEquals(listOf("dpad 2 1", "trig L 1.0", "trig R 1.0", "touch 0 1"), r.log)
    }

    @Test fun releasingAnOwnerLetsGoOfEverythingItHeldButNothingElse() {
        val r = Rec(); val a = PadActions(r)
        a.set("e1", PadBinding.key(30), true); a.set("e1", PadBinding.key(31), true); a.set("e2", PadBinding.key(32), true)
        r.log.clear()
        a.releaseOwner("e1")
        assertEquals(listOf("key 30 0", "key 31 0"), r.log)
    }

    @Test fun separateTouchPointsGetSeparateFingers() {
        val r = Rec(); val a = PadActions(r)
        a.set("e1", PadBinding.touch(0.1f, 0.1f), true); a.set("e2", PadBinding.touch(0.9f, 0.9f), true)
        a.set("e1", PadBinding.touch(0.1f, 0.1f), false)
        assertEquals(listOf("touch 0 1", "touch 1 1", "touch 0 0"), r.log)
    }

    @Test fun releaseAllClearsTheCountsAndTheSink() {
        val r = Rec(); val a = PadActions(r)
        a.set("e", PadBinding.key(30), true)
        a.releaseAll()
        a.set("e", PadBinding.key(30), true)          // goes down again: nothing is remembered
        assertEquals(listOf("key 30 1", "release", "key 30 1"), r.log)
    }

    // ---- geometry ----

    @Test fun aDpadReadsCardinalsAndDiagonals() {
        fun d(dx: Float, dy: Float) = PadGeometry.directions(dx, dy, 5f).toList()
        assertEquals(listOf(true, false, false, false), d(0f, -50f))
        assertEquals(listOf(false, true, false, false), d(0f, 50f))
        assertEquals(listOf(false, false, true, false), d(-50f, 0f))
        assertEquals(listOf(false, false, false, true), d(50f, 0f))
        assertEquals(listOf(true, false, false, true), d(40f, -40f))
        assertEquals(listOf(false, true, true, false), d(-40f, 40f))
        assertEquals(listOf(false, false, false, false), d(2f, 2f))   // inside the dead zone
        assertEquals(listOf(false, false, false, true), d(50f, -10f)) // a slight lean stays a cardinal
    }

    @Test fun aStickStaysInTheUnitCircle() {
        assertEquals(0f to 0f, PadGeometry.stick(100f, 100f, 200f))
        val (x, y) = PadGeometry.stick(1000f, 100f, 200f)
        assertEquals(1f, x, 0.0001f); assertEquals(0f, y, 0.0001f)
        val (dx, dy) = PadGeometry.stick(200f, 200f, 200f)
        assertEquals(1f, Math.hypot(dx.toDouble(), dy.toDouble()).toFloat(), 0.0001f)
        assertEquals(0f to 0f, PadGeometry.stick(5f, 5f, 0f))
    }

    // ---- store ----

    private fun store(): Pair<PadLayoutStore, File> {
        val f = File.createTempFile("pads", ".json").also { it.delete(); it.deleteOnExit() }
        return PadLayoutStore(f) to f
    }

    @Test fun aGameWithNoChoiceUsesTheDefault() {
        val (s, _) = store()
        assertEquals(PadProfile.DEFAULT_ID, s.active("vm1").id)
        assertEquals(1, s.all().size)
    }

    @Test fun theDefaultCannotBeSavedOrDeleted() {
        val (s, _) = store()
        assertFalse(s.save(PadProfile.default()))
        assertFalse(s.delete(PadProfile.DEFAULT_ID))
        assertFalse(s.rename(PadProfile.DEFAULT_ID, "x"))
        assertEquals(1, s.all().size)
    }

    @Test fun eachGameKeepsItsOwnChoiceAcrossRestarts() {
        val (s, f) = store()
        val a = s.duplicate(PadProfile.default()); val b = s.create("Empty")
        s.setActive("vm1", a.id); s.setActive("vm2", b.id)
        val again = PadLayoutStore(f)
        assertEquals(a.id, again.active("vm1").id)
        assertEquals(b.id, again.active("vm2").id)
        assertEquals(PadProfile.DEFAULT_ID, again.active("vm3").id)
        assertEquals(a.elements.size, again.active("vm1").elements.size)
        assertEquals(1, again.usedBy(a.id))
    }

    @Test fun editsToAProfileAreKept() {
        val (s, f) = store()
        var p = s.duplicate(PadProfile.default())
        p = p.add(PadElement.button("Fire", PadBinding.key(57), 0.5f, 0.5f))
        assertTrue(s.save(p))
        assertEquals(p.elements.size, PadLayoutStore(f).find(p.id)!!.elements.size)
    }

    @Test fun deletingAProfileSendsItsGamesBackToTheDefault() {
        val (s, _) = store()
        val p = s.create("Temp"); s.setActive("vm1", p.id)
        assertTrue(s.delete(p.id))
        assertEquals(PadProfile.DEFAULT_ID, s.active("vm1").id)
    }

    @Test fun namesStayUnique() {
        val (s, _) = store()
        assertEquals("Default 2", s.uniqueName("Default"))
        val a = s.create("Racing"); val b = s.create("racing")
        assertNotEquals(a.name.lowercase(), b.name.lowercase())
        assertTrue(s.rename(b.id, "Racing"))
        assertNotEquals(a.name, s.find(b.id)!!.name)
        assertTrue(s.rename(a.id, "Racing"))             // keeping its own name is fine
        assertEquals("Racing", s.find(a.id)!!.name)
    }

    @Test fun anImportedProfileIsAddedUnderNewIds() {
        val (s, _) = store()
        val p = s.duplicate(PadProfile.default())
        val text = s.export(p)
        val added = s.import(text).single()
        assertNotEquals(p.id, added.id)
        assertNotEquals(p.name, added.name)
        assertEquals(p.elements.size, added.elements.size)
        assertEquals(3, s.all().size)
        assertTrue(s.import("junk").isEmpty())
        assertEquals(3, s.all().size)
    }

    @Test fun aDamagedStoreFileStartsOver() {
        val (s0, f) = store()
        f.writeText("{ this is not json")
        val s = PadLayoutStore(f)
        assertEquals(PadProfile.DEFAULT_ID, s.active("vm1").id)
        assertEquals(1, s.all().size)
        s.create("After")
        assertEquals(2, PadLayoutStore(f).all().size)
    }
    // ---- choices ----

    @Test fun everyKeyOnOfferHasItsOwnCodeAndName() {
        val keys = PadChoices.keyGroups.flatMap { it.second }
        assertEquals("duplicate code", keys.size, keys.map { it.second }.toSet().size)
        assertEquals("duplicate name", keys.size, keys.map { it.first }.toSet().size)
        assertTrue(keys.all { PadBinding.decode("key:${it.second}").kind == BindKind.KEY })
        assertEquals("W", PadChoices.keyName(17)); assertEquals("Space", PadChoices.keyName(57)); assertEquals("F12", PadChoices.keyName(88))
    }

    @Test fun everyPadButtonOnOfferIsOneTheGuestDeclares() {
        assertEquals(GamepadProtocol.BUTTONS.keys, PadChoices.padButtons.map { it.second }.toSet())
    }

    @Test fun bindingsHaveReadableNames() {
        assertEquals("A", PadChoices.name(PadBinding.pad(GamepadProtocol.BTN_A)))
        assertEquals("R2", PadChoices.name(PadBinding.trigger(false)))
        assertEquals("←", PadChoices.name(PadBinding.dpad(2)))
        assertEquals("25%, 75%", PadChoices.name(PadBinding.touch(0.25f, 0.75f)))
        assertEquals("–", PadChoices.name(PadBinding.NONE))
    }
}
