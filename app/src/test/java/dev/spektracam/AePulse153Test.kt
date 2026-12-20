package dev.spektracam

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 1.5.3: the pulsing in Tom's recording (9 Dec). A lamp-lit room with the lamp near the camera's clip, our own AE
 * (PhotoAe) fed by the renderer's meter every 4 frames, and the camera applying a new exposure 3 frames late.
 * The clip ramp makes the metered level move ~4½ stops per stop of exposure there; the old fixed 60 % correction
 * kept overshooting. The new step waits for the frame to show the asked exposure and halves its share on a sign change.
 */
class AePulse153Test {
    private val n = 64 * 48
    private fun scene(lampLevel: Double): DoubleArray = DoubleArray(n) { i ->
        when {
            i % 50 == 0 -> lampLevel * (0.6 + 0.8 * ((i / 50) % 13) / 12.0)   // 2 % lamp shade, a gradient
            else -> 0.002 + 0.01 * ((i * 7919) % 97) / 97.0  // dim room
        }
    }

    /** Returns (product changes in the last half, range in stops of the shown brightness g×F there). */
    private fun run(legacy: Boolean, lamp: Double): Pair<Int, Double> {
        val ae = PhotoAe(100_000L, 100_000_000L, 100, 6400)
        ae.start(33_333_333L, 3000)
        val s = scene(lamp)
        val rnd = java.util.Random(7)
        var legacyP = ae.product
        val applied = ArrayDeque<Double>().apply { repeat(3) { add(ae.product) } }
        var changes = 0; var lo = 1e9; var hi = -1e9
        val frames = 600
        for (f in 0 until frames) {
            val asked = if (legacy) legacyP else ae.split().let { it.first.toDouble() * it.second }
            applied.addLast(asked)
            val fp = applied.removeFirst()
            if (f % 4 != 0) continue
            val k = fp / 1e11 * (1 + 0.03 * rnd.nextGaussian())
            val lums = FloatArray(n) { i -> min(s[i] * k, 1.0).toFloat() }
            val his = FloatArray(n) { i -> lums[i] * AutoExposure.clipOver(lums[i]) }
            // Scene EV from that frame's exposure (MainActivity.onMetered), with the push rule like FilmRenderer.meter.
            val ev = AutoExposure.sceneEv((fp / 5000).toLong(), 5000, 1.8f)
            var g = AutoExposure.gainFromLums(lums, sceneEv = ev, hiLums = his)
            if (g > 1f) g = AutoExposure.gainFromLums(lums, sceneEv = AutoExposure.effectiveEv(ev, g), hiLums = his)
            val shown = ln(g * k) / ln(2.0)  // what the viewfinder shows: film gain × the frame's real level
            val before = if (legacy) legacyP else ae.product
            if (legacy) {
                val want = fp * g
                val st = (ln(want / legacyP) / ln(2.0)).coerceIn(-3.0, 3.0)
                if (kotlin.math.abs(st) >= PhotoAe.DEAD_STOPS) legacyP = (legacyP * 2.0.pow(st * 0.6)).coerceIn(100_000.0 * 100, 33_333_333.0 * 6400)
            } else ae.step(g, fp)
            val after = if (legacy) legacyP else ae.product
            if (false && f > 400 && f < 520) System.err.println("${if (legacy) "L" else "N"} f$f fp %.3g asked %.3g ev %.2f g %.3f shown %.2f after %.3g frac %.2f".format(fp, asked, ev, g, shown, after, ae.frac))
            if (f > frames / 2) {
                if (after != before) changes++
                lo = min(lo, shown); hi = max(hi, shown)
            }
        }
        return changes to (hi - lo)
    }

    @Test fun lampNearClipDoesNotPulse() {
        val lamps = (0..40).map { 1.0 * 2.0.pow(it / 10.0) }
        val now = lamps.map { run(false, it) }
        // Old controller with the new meter: also still (the meter was the main cause).
        val old = lamps.map { run(true, it) }
        System.err.println("new " + now.joinToString { "%d/%.2f".format(it.first, it.second) })
        System.err.println("old " + old.joinToString { "%d/%.2f".format(it.first, it.second) })
        old.forEachIndexed { i, (c, r) -> assertTrue("old AE, lamp ${lamps[i]}: $c changes, $r stops", c <= 4 && r < 0.2) }
        now.forEachIndexed { i, (c, r) -> assertTrue("lamp ${lamps[i]}: $c changes, shown range $r stops", c <= 2 && r < 0.15) }
    }

    /**
     * The meter's hypersensitivity: where the protect cap ([AutoExposure.HI995]) sits inside the clip ramp, a 3 %
     * brighter lamp read up to ~4½ × as much brighter. With CLIP_SOFT 0.75 (1.5.1) this simulation pulsed 0.4 stop with
     * 40 exposure changes in 2½ s (lamp ≈ 1–1.3); the ramp now starts above the cap.
     */
    @Test fun clipRampStartsAboveTheProtectCap() {
        assertTrue(AutoExposure.CLIP_SOFT * AutoExposure.CLIP_LIN > AutoExposure.HI995)
        assertTrue(AutoExposure.clipOver(AutoExposure.HI995) == 1f)
    }

    @Test fun stillFollowsABigChange() {
        val ae = PhotoAe(100_000L, 100_000_000L, 100, 6400)
        ae.start(16_666_667L, 100)
        val wanted = 33_333_333.0 * 3000
        repeat(30) { val (e, i) = ae.split(); val fp = e.toDouble() * i; ae.step((wanted / fp).toFloat(), fp) }
        assertTrue("product ${ae.product}", kotlin.math.abs(ln(wanted / ae.product) / ln(2.0)) < PhotoAe.DEAD_STOPS)
    }
}
