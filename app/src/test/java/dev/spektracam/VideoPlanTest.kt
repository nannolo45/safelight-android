package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlanTest {
    private val ns60 = 16_666_666L
    private val ns30 = 33_333_333L
    private val streams = listOf(
        VideoPlan.Stream(3840, 2160, ns60), VideoPlan.Stream(1920, 1080, ns60), VideoPlan.Stream(1280, 720, ns30),
        VideoPlan.Stream(4000, 3000, ns30), // 4:3, ignored
    )
    private val ae = listOf(15..30, 30..30, 7..60, 60..60, 24..24)
    private val hs = listOf(VideoPlan.HighSpeed(1920, 1080, listOf(120, 240)), VideoPlan.HighSpeed(1280, 720, listOf(30, 120, 240, 480)))

    @Test fun modesBestFirstAndFiltered() {
        val m = VideoPlan.modes(streams, ae, hs) { _, _, _ -> true }
        assertEquals(VideoMode(3840, 2160, 60), m.first())
        // 25 and 50 have no AE range ending there.
        assertFalse(m.any { it.fps == 25 || it.fps == 50 })
        assertTrue(VideoMode(3840, 2160, 24) in m)
        assertTrue(VideoMode(1920, 1080, 240, true) in m)
        // 720p regular stream can't reach 60; high-speed 30 isn't offered as high speed.
        assertFalse(VideoMode(1280, 720, 60) in m)
        assertFalse(VideoMode(1280, 720, 30, true) in m)
        assertTrue(VideoMode(1280, 720, 480, true) in m)
        // Within a size, fastest first.
        val fhd = m.filter { it.w == 1920 }.map { it.fps }
        assertEquals(fhd.sortedDescending(), fhd)
    }

    @Test fun encoderFilter() {
        val m = VideoPlan.modes(streams, ae, hs) { w, _, f -> !(w == 3840 && f > 30) }
        assertEquals(VideoMode(3840, 2160, 30), m.first())
    }

    @Test fun aeRange() {
        assertEquals(60..60, VideoPlan.aeRangeFor(ae, 60))
        assertEquals(30..30, VideoPlan.aeRangeFor(listOf(15..30, 30..30), 30))
        assertEquals(15..30, VideoPlan.aeRangeFor(listOf(7..30, 15..30), 30))
        assertNull(VideoPlan.aeRangeFor(ae, 50))
    }

    @Test fun resolveKeepsOrFallsBack() {
        val m = VideoPlan.modes(streams, ae, hs) { _, _, _ -> true }
        assertEquals(VideoMode(3840, 2160, 30), VideoPlan.resolve(null, m))
        assertEquals(VideoMode(1920, 1080, 240, true), VideoPlan.resolve("1920x1080@240h", m))
        // A 50 fps choice from another phone lands on the nearest rate of that size.
        assertEquals(VideoMode(1920, 1080, 60), VideoPlan.resolve("1920x1080@50", m))
        assertEquals(VideoMode(3840, 2160, 30), VideoPlan.resolve("garbage", m))
        assertNull(VideoPlan.resolve(null, emptyList()))
    }

    @Test fun idRoundTrip() {
        for (v in listOf(VideoMode(3840, 2160, 60), VideoMode(1280, 720, 480, true))) assertEquals(v, VideoMode.parse(v.id))
        assertEquals("4K 60", VideoMode(3840, 2160, 60).label)
        assertEquals("1080p 240", VideoMode(1920, 1080, 240, true).label)
    }

    @Test fun bitrate() {
        val hevc = VideoPlan.bitrate(3840, 2160, 30, true, "high")
        val avc = VideoPlan.bitrate(3840, 2160, 30, false, "high")
        assertTrue(hevc in 25_000_000..40_000_000)
        assertEquals(1.5, avc.toDouble() / hevc, 0.01)
        assertTrue(VideoPlan.bitrate(3840, 2160, 60, true, "max") > VideoPlan.bitrate(3840, 2160, 60, true, "std") * 2)
        assertEquals(80_000_000, VideoPlan.bitrate(3840, 2160, 60, true, "max", 80_000_000))
    }

    @Test fun orientationAndTime() {
        assertEquals(90, VideoPlan.orientationHint(0))
        assertEquals(180, VideoPlan.orientationHint(90))
        assertEquals(0, VideoPlan.orientationHint(270))
        // 1 s at 120 fps played at 30 → 4 s.
        assertEquals(4_000_000L, VideoPlan.ptsUs(2_000_000_000L, 1_000_000_000L, 120, 30, true))
        assertEquals(1_000_000L, VideoPlan.ptsUs(2_000_000_000L, 1_000_000_000L, 120, 120, false))
        assertEquals(0L, VideoPlan.ptsUs(5L, 10L, 30, 30, false))
        assertEquals("00:42", VideoPlan.clock(42_500))
        assertEquals("1:02:03", VideoPlan.clock(3_723_000))
    }

    @Test fun stepSizeAndRate() {
        val m = VideoPlan.modes(streams, ae, hs) { _, _, _ -> true }
        // 4K 30 → 1080p 30 → 720p 30 → back to 4K 30.
        val a = VideoPlan.nextSize(m, VideoMode(3840, 2160, 30))!!
        assertEquals(VideoMode(1920, 1080, 30), a)
        val b = VideoPlan.nextSize(m, a)!!
        assertEquals(1280, b.w); assertEquals(30, b.fps)
        assertEquals(VideoMode(3840, 2160, 30), VideoPlan.nextSize(m, b))
        // Rates of 1080p: 24 → 30 → 60 → 120 → 240 → 24.
        var r = VideoMode(1920, 1080, 24)
        val seen = ArrayList<Int>()
        repeat(5) { r = VideoPlan.nextRate(m, r)!!; seen += r.fps }
        assertEquals(listOf(30, 60, 120, 240, 24), seen)
        assertNull(VideoPlan.nextRate(emptyList(), null))
        assertEquals(VideoMode(3840, 2160, 30), VideoPlan.nextSize(m, null))
    }

    @Test fun videoQuickMenu() {
        assertEquals(QuickMenu.SLOTS, QuickMenu.DEFAULT_VIDEO.size)
        assertEquals(QuickMenu.SLOTS, QuickMenu.DEFAULT_VIDEO.toSet().size)
        val video = QuickMenu.tilesFor(true).map { it.id }
        val photo = QuickMenu.tilesFor(false).map { it.id }
        QuickMenu.DEFAULT_VIDEO.forEach { assertTrue(it, it in video) }
        QuickMenu.DEFAULT.forEach { assertTrue(it, it in photo) }
        assertFalse("drive" in video); assertFalse("format" in video); assertFalse("vsize" in photo)
        assertTrue("video" in photo && "video" in video)
        assertEquals(QuickMenu.DEFAULT_VIDEO, QuickMenu.decode(null, video = true))
        // Photo-only tiles stored in the video menu are dropped and the gaps filled.
        val fixed = QuickMenu.decode("drive,vfps,format,video", video = true)
        assertEquals(listOf("vfps", "video"), fixed.take(2))
        assertEquals(QuickMenu.SLOTS, fixed.toSet().size)
        assertTrue(fixed.all { it in video })
        // The photo menu is unchanged by all this.
        assertEquals(QuickMenu.DEFAULT, QuickMenu.decode(null))
    }

    @Test fun videoBoxes() {
        assertEquals(listOf("ev", "shutter", "iso", "vformat", "cycle", "q"), Boxes.defaultVideo(Boxes.DEFAULT))
        assertEquals(listOf("ev", "vformat", "iso", "pad", "lock"), Boxes.defaultVideo(listOf("ev", "none", "iso", "pad", "lock")))
        val full = listOf("ev", "shutter", "iso", "pad", "lock")
        assertEquals(full, Boxes.defaultVideo(full))
        assertTrue(Boxes.isItem("mode")); assertTrue(Boxes.isItem("vformat"))
        assertFalse(Boxes.itemsFor(false).any { it.id == "vformat" })
        assertTrue(Boxes.itemsFor(true).any { it.id == "vformat" })
        assertTrue(Boxes.itemsFor(false).any { it.id == "mode" })
    }

    @Test fun baseShutter() {
        fun den(fps: Int, hz: Int) = Math.round(1e9 / VideoPlan.baseShutterNs(fps, hz)).toInt()
        assertEquals(48, den(24, 0)); assertEquals(120, den(60, 0))
        assertEquals(50, den(24, 50)); assertEquals(50, den(25, 50)); assertEquals(50, den(30, 50))
        assertEquals(100, den(50, 50)); assertEquals(100, den(60, 50))
        assertEquals(60, den(30, 60)); assertEquals(120, den(60, 60))
        assertEquals(50, VideoPlan.mainsFor("DE")); assertEquals(60, VideoPlan.mainsFor("us"))
    }

    private fun ae() = VideoAe(20_000_000L, 41_666_666L, 55_000L, 100, 6400)

    @Test fun aeTakesOverAtTheBaseShutter() {
        val a = ae()
        assertFalse(a.running)
        // The phone chose 1/100 s at ISO 1934 (the user's screenshot): same exposure at 1/50 s is ISO 967.
        a.start(10_000_000L, 1934, 0.15f)
        assertTrue(a.running)
        assertEquals(20_000_000L to 967, a.split(null, null))
        // Manual choices are respected; the other value follows.
        assertEquals(10_000_000L to 1934, a.split(10_000_000L, null))
        assertEquals(41_666_666L to 400, a.split(null, 400)) // would need 1/21 s: capped at one frame
        assertEquals(5_000_000L to 3200, a.split(5_000_000L, 3200))
    }

    @Test fun aeLimits() {
        val a = ae()
        // Bright: ISO at its lowest, the shutter gets faster.
        a.start(1_000_000L, 100, 0.15f)
        assertEquals(1_000_000L to 100, a.split(null, null))
        // Dark: ISO at its highest, the shutter gets slower, up to one frame.
        a.start(40_000_000L, 6400, 0.15f)
        assertEquals(40_000_000L to 6400, a.split(null, null))
        a.start(41_666_666L, 6400, 0.15f)
        repeat(5) { a.step(0.01f, null, null) }
        assertEquals(41_666_666L to 6400, a.split(null, null))
        // No wind-up: when the light comes back it reacts at once.
        assertTrue(a.step(0.6f, null, null))
    }

    @Test fun aeConvergesWithoutPumping() {
        val a = ae()
        a.start(20_000_000L, 800, 0.15f)
        // Within the dead band nothing moves.
        assertFalse(a.step(0.16f, null, null)); assertFalse(a.step(0.14f, null, null))
        // The light drops by two stops: brightness follows exposure, measured a step late.
        var scene = 0.15 / 4 / (20_000_000.0 * 800)   // brightness per unit of exposure
        var changes = 0
        repeat(12) {
            val (e, i) = a.split(null, null)
            if (a.step((scene * e * i).toFloat(), null, null)) changes++
        }
        val (e, i) = a.split(null, null)
        assertEquals(20_000_000L, e)
        assertEquals(0.15, scene * e * i, 0.15 * 0.12)     // back within the dead band
        assertTrue("settles in a few steps, got $changes", changes in 2..6)
        // Never overshoots: every step moved the ISO the same way.
        assertTrue(i in 2800..3600)
    }
}
