package dev.spektracam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.9.5: quick menu, reference photos, A/B compare, face-region mapping. */
class Round9Test {
    // ---------- quick menu ----------

    @Test fun quickMenuDefaultsAreTwelveUniqueValidTiles() {
        assertEquals(QuickMenu.SLOTS, QuickMenu.DEFAULT.size)
        assertEquals(QuickMenu.DEFAULT.size, QuickMenu.DEFAULT.toSet().size)
        QuickMenu.DEFAULT.forEach { assertTrue(it, QuickMenu.isTile(it)) }
        assertEquals(QuickMenu.DEFAULT, QuickMenu.decode(null))
        assertEquals(QuickMenu.DEFAULT, QuickMenu.decode(""))
        assertTrue(QuickMenu.TILES.size >= QuickMenu.SLOTS)
        for (t in listOf("focus", "eye", "face", "meter", "drive", "timer", "frame", "format", "colour", "wb", "look", "grid", "level", "histogram", "clipping", "peaking", "aelock", "aflock"))
            assertTrue(t, QuickMenu.isTile(t))
    }

    @Test fun quickMenuRoundTripsAndRepairsBadData() {
        val custom = QuickMenu.assign(QuickMenu.DEFAULT, 0, "wb")
        assertEquals(custom, QuickMenu.decode(QuickMenu.encode(custom)))
        // unknown and repeated ids are dropped, missing slots refilled, always 12 unique
        val repaired = QuickMenu.decode("bogus,wb,wb,grid")
        assertEquals(QuickMenu.SLOTS, repaired.size)
        assertEquals(QuickMenu.SLOTS, repaired.toSet().size)
        assertEquals(listOf("wb", "grid"), repaired.take(2))
        assertEquals(QuickMenu.SLOTS, QuickMenu.decode(QuickMenu.DEFAULT.take(5).joinToString(",")).size)
    }

    @Test fun quickMenuAssignSwapsDuplicates() {
        val d = QuickMenu.DEFAULT
        val out = QuickMenu.assign(d, 0, "grid")          // grid sat in slot 8
        assertEquals("grid", out[0])
        assertEquals(d[0], out[d.indexOf("grid")])
        assertEquals(d.size, out.toSet().size)
        assertEquals(d, QuickMenu.assign(d, 99, "grid"))   // bad slot: unchanged
        assertEquals(d, QuickMenu.assign(d, 0, "nope"))    // bad tile: unchanged
    }

    @Test fun quickMenuIsAnAction() {
        assertTrue(Controls.isAction("quick") && Controls.isMenu("quick"))
        assertEquals("quick", Controls.DEFAULT_DPAD['u'])
        assertEquals("Quick menu 1", Controls.actionName("quick"))
        assertEquals("Quick menu 1", Controls.menuName("quick"))
        assertEquals("quick", Controls.ACTIONS.first().id)
        assertTrue(Controls.isAction("eyeaf") && Controls.isAction("faceaf"))
        val ids = Controls.ACTIONS.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals("quick", Controls.migrate("quick", "x"))
        assertEquals("looks", Controls.DEFAULT_DPAD['l'])
    }

    // ---------- reference photos ----------

    @Test fun pinsToggleAndPrune() {
        var p = RefPins.decode("a.jpg, b.jpg,,a.jpg")
        assertEquals(listOf("a.jpg", "b.jpg"), p)
        p = RefPins.toggle(p, "c.jpg")
        assertEquals(listOf("a.jpg", "b.jpg", "c.jpg"), p)
        p = RefPins.toggle(p, "a.jpg")
        assertEquals(listOf("b.jpg", "c.jpg"), p)
        assertEquals(p, RefPins.decode(RefPins.encode(p)))
        assertEquals(listOf("b.jpg"), RefPins.prune(p, listOf("b.jpg", "z.jpg")))
    }

    @Test fun pinnedSamplesAreNeverDeleted() {
        val all = (1..12).map { "s$it.jpg" }                // newest first
        val pins = listOf("s11.jpg", "s2.jpg")
        val doomed = RefPins.toDelete(all, pins, 8)
        assertFalse("s11.jpg" in doomed || "s2.jpg" in doomed)
        assertEquals(listOf("s10.jpg", "s12.jpg"), doomed)
        assertTrue(RefPins.toDelete(all.take(5), emptyList(), 8).isEmpty())
        assertEquals(8, RefPins.recent(all, pins).size)
        assertFalse(RefPins.recent(all, pins).any { it in pins })
    }

    @Test fun defaultPhotoIsFirstPinnedElseNewest() {
        val all = listOf("n3", "n2", "n1")
        assertEquals("n3", RefPins.defaultPhoto(all, emptyList()))
        assertEquals("n1", RefPins.defaultPhoto(all, listOf("gone", "n1", "n2")))
        assertNull(RefPins.defaultPhoto(emptyList(), listOf("x")))
        assertEquals("Ref 2", RefPins.label("n2", all, listOf("n1", "n2")))
        assertEquals("Shot 1", RefPins.label("n3", all, listOf("n1", "n2")))
    }

    // ---------- A/B compare ----------

    @Test fun abDefaultsAndTargets() {
        val ab = AbState(b = "x")
        assertNull(ab.a)
        assertEquals('B', ab.target)
        assertEquals(AbState.SPLIT, ab.cmp)
        ab.tapA(); assertEquals('A', ab.target)
        ab.tapA(); assertEquals('B', ab.target)        // tapping again cancels
        ab.tapA(); ab.tapB(); assertEquals('B', ab.target)
    }

    @Test fun abPlacingLooks() {
        val ab = AbState(b = "x")
        ab.tapA()
        assertEquals(AbState.Place.A, ab.place("p"))
        assertEquals("p", ab.a); assertEquals('B', ab.target)  // target returns to B
        assertEquals(AbState.Place.B, ab.place("q"))           // B: the caller switches looks
        assertEquals("p", ab.a)
        assertEquals(AbState.Place.SAME, ab.place("x"))
        // No look can only go on A, even when B is armed
        assertEquals(AbState.Place.A, ab.place(null))
        assertNull(ab.a)
        ab.tapA(); ab.place("p"); ab.tapA()
        assertEquals(AbState.Place.A, ab.place(null)); assertNull(ab.a)
    }

    @Test fun abSwapResetAndCompareCycle() {
        val ab = AbState(b = "x")
        assertFalse(ab.canSwap)
        assertFalse(ab.swap())                           // A is No look: nothing happens
        assertEquals("x", ab.b)
        ab.a = "p"
        assertTrue(ab.swap())
        assertEquals("p", ab.b); assertEquals("x", ab.a)
        assertTrue(ab.swap())
        assertEquals("x", ab.b); assertEquals("p", ab.a)
        ab.tapA(); ab.resetA()
        assertNull(ab.a); assertEquals('B', ab.target)
        assertEquals("Split", ab.cmpLabel())
        ab.cycle(); assertEquals("Only A", ab.cmpLabel())
        ab.cycle(); assertEquals("Only B", ab.cmpLabel())
        ab.cycle(); assertEquals("Split", ab.cmpLabel())
        // swapping from a start without an active look can never put No look on B
        val none = AbState(a = "p", b = null)
        assertTrue(none.swap()); assertEquals("p", none.b); assertNull(none.a)
        assertFalse(none.swap())
    }

    // ---------- face regions ----------

    private fun near(a: Float, b: Float) = assertEquals(a, b, 1e-4f)

    @Test fun sensorAndPreviewCoordinatesRoundTrip() {
        for (o in listOf(0, 90, 180, 270)) for (front in listOf(false, true)) {
            for ((u, v) in listOf(0.1f to 0.2f, 0.5f to 0.5f, 0.9f to 0.35f)) {
                val (sx, sy) = FaceMap.toSensor(u, v, o, front)
                val (u2, v2) = FaceMap.toPreview(sx, sy, o, front)
                near(u, u2); near(v, v2)
            }
        }
    }

    @Test fun knownMappings() {
        // Back camera, sensor rotated 90°: the preview's top-left is the sensor's bottom-left corner.
        val (sx, sy) = FaceMap.toSensor(0f, 0f, 90, false)
        near(0f, sx); near(1f, sy)
        // the sensor's top-left (0,0) shows at the preview's top-right
        val (u, v) = FaceMap.toPreview(0f, 0f, 90, false)
        near(1f, u); near(0f, v)
        // the front camera mirrors the preview
        val (uf, _) = FaceMap.toPreview(0.25f, 0.5f, 0, true)
        near(0.75f, uf)
    }

    @Test fun rectsKeepTheirShapeAcrossTheMapping() {
        // A face in the sensor's upper-left quarter, sensor orientation 90 → right part of the upright preview, top.
        val r = FaceMap.rectToPreview(0.1f, 0.1f, 0.3f, 0.4f, 90, false)
        assertTrue(r[0] < r[2] && r[1] < r[3])
        near(0.6f, r[0]); near(0.1f, r[1]); near(0.9f, r[2]); near(0.3f, r[3])
        // preview → sensor → preview is the identity for rectangles
        val back = FaceMap.rectToSensor(r, 90, false)
        near(0.1f, back[0]); near(0.1f, back[1]); near(0.3f, back[2]); near(0.4f, back[3])
        for (o in listOf(0, 180, 270)) for (front in listOf(false, true)) {
            val rect = floatArrayOf(0.2f, 0.3f, 0.5f, 0.6f)
            val sr = FaceMap.rectToSensor(rect, o, front)
            val pr = FaceMap.rectToPreview(sr[0], sr[1], sr[2], sr[3], o, front)
            assertArrayEquals(rect, pr, 1e-4f)
        }
    }

    @Test fun choosingTheFaceToFollow() {
        val big = floatArrayOf(0.3f, 0.3f, 0.7f, 0.8f)
        val small = floatArrayOf(0.05f, 0.1f, 0.15f, 0.2f)
        assertEquals(-1, Tracking.choose(emptyList()))
        assertEquals(0, Tracking.choose(listOf(big, small)))
        assertEquals(1, Tracking.choose(listOf(small, big)))
        // a tap on a face picks it, even the smaller one
        assertEquals(1, Tracking.choose(listOf(big, small), 0.1f, 0.15f))
        // a tap near (but not on) a face picks the nearest one
        assertEquals(1, Tracking.choose(listOf(big, small), 0.2f, 0.15f))
        // a tap far from every face falls back to the best one
        assertEquals(0, Tracking.choose(listOf(big, small), 0.95f, 0.95f))
        assertTrue(Tracking.hit(big, 0.71f, 0.5f)); assertFalse(Tracking.hit(big, 0.9f, 0.5f))
    }

    @Test fun eyeBoxAndMovement() {
        val e = Tracking.nearestEye(floatArrayOf(0.4f, 0.4f), floatArrayOf(0.6f, 0.4f), 0.7f, 0.5f)
        near(0.6f, e[0])
        val box = Tracking.eyeBox(0.01f, 0.5f, 0.05f)
        assertTrue(box[0] >= 0f && box[2] > box[0] && box[3] > box[1])
        assertTrue(Tracking.moved(null, box)); assertFalse(Tracking.moved(null, null)); assertFalse(Tracking.moved(box, box.copyOf()))
        assertTrue(Tracking.moved(box, floatArrayOf(box[0] + 0.05f, box[1], box[2], box[3])))
    }
}
