package dev.spektracam

import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 1.5.206: keeps the light viewfinder (the phone's preview stream) looking like the photo. About once a second the camera
 * delivers one frame both ways; the phone's picture of it ([FilmRenderer.onGrid]) and its RAW ([CameraController.MatchSink])
 * meet here by timestamp, [ViewMatch.fit] finds the correction on a thread of its own, and the renderer glides to it.
 * What fits over time is kept per camera, so the next start, and video, begin close.
 */
class ViewMatcher(private val prefs: SharedPreferences, private val renderer: FilmRenderer, private val camera: CameraController) : CameraController.MatchSink {
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "view-match").apply { isDaemon = true; priority = Thread.MIN_PRIORITY + 1 } }
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val phone = LinkedHashMap<Long, FloatArray>()
    private val raw = LinkedHashMap<Long, FloatArray>()
    private var key = ""
    /** Counts the openings: a result for the camera before this one is dropped. */
    @Volatile private var opening = 0
    private var shown = ViewMatch.identity()
    private var kept = ViewMatch.identity()
    private var fits = 0; private var savedAt = 0L
    private var flip = 0

    init { camera.matchSink = this; renderer.onGrid = { ts, g -> meet(ts, g, phone) } }

    /** Main thread, when the camera's viewfinder is set up. [use]: the phone's stream is to look like the RAW. [live]: RAW frames will come to compare. */
    fun open(use: Boolean, live: Boolean, front: Boolean, lensKey: String?) = synchronized(this) {
        opening++
        phone.clear(); raw.clear(); fits = 0; flip = 0
        if (!use) { renderer.startMatch(null); diag = "off"; return@synchronized }
        key = "vmatch1_" + (if (front) "front" else "back") + (lensKey?.let { "_$it" } ?: "")
        val known = ViewMatch.parse(prefs.getString(key, null)) ?: ViewMatch.start(Build.MODEL, front, lensKey == null)
        // Nothing known and nothing coming: the phone's stream as it always was.
        if (known == null && !live) { renderer.startMatch(null); diag = "off"; return@synchronized }
        kept = known ?: ViewMatch.identity()
        shown = kept
        renderer.startMatch(shown)
        diag = "start values, no comparison yet"
    }

    fun save() { synchronized(this) { if (fits > 0) prefs.edit().putString(key, kept.serialize()).apply() } }
    fun release() { renderer.onGrid = null; camera.matchSink = null; worker.shutdown() }

    override fun started(ts: Long) { renderer.wantGrid(ts) }
    override fun raw(ts: Long, grid: FloatArray) = meet(ts, grid, raw)

    private fun meet(ts: Long, g: FloatArray, into: LinkedHashMap<Long, FloatArray>) {
        val o = opening
        val (p, r) = synchronized(this) {
            into[ts] = g
            val p = phone[ts]; val r = raw[ts]
            if (p == null || r == null) { for (m in listOf(phone, raw)) while (m.size > 3) m.remove(m.keys.first()); return }
            phone.clear(); raw.clear(); p to r
        }
        if (!busy.compareAndSet(false, true)) return
        try { worker.execute { try { learn(o, p, r) } catch (t: Throwable) { Log.w(TAG, "fit", t); diag = "failed: $t" } finally { busy.set(false) } } }
        catch (e: java.util.concurrent.RejectedExecutionException) { busy.set(false) }
    }

    private fun learn(o: Int, p: FloatArray, r0: FloatArray) {
        val w = ViewMatch.GW; val h = ViewMatch.GH
        // The two must show the same thing. A blank wall can't tell, and needn't.
        var r = ViewMatch.flip(r0, w, h, flip)
        var same = CalibrationSet.match(p, r)
        val flat = contrast(r) < FLAT
        if (!flat && same < SAME) {
            val best = (0..3).maxByOrNull { CalibrationSet.match(p, ViewMatch.flip(r0, w, h, it)) }!!
            r = ViewMatch.flip(r0, w, h, best); same = CalibrationSet.match(p, r)
            if (same < SAME) { diag = "the two pictures differ (%.2f), correction kept".format(java.util.Locale.US, same); camera.matchEvery = STEADY_MS; return }
            flip = best
        }
        val (cur, start) = synchronized(this) { shown to kept }
        val fit = ViewMatch.fit(p, r, w, h, start) ?: run { diag = "too little to compare, correction kept"; camera.matchEvery = STEADY_MS; return }
        val was = ViewMatch.error(cur, p, r, w, h); val now = ViewMatch.error(fit, p, r, w, h)
        synchronized(this) {
            if (o != opening) return
            fits++
            val moved = now < was - WORTH
            if (moved) { shown = fit; renderer.glideMatch(fit, ViewMatch.level(fit, p) - ViewMatch.level(cur, p)) }
            if (now < GOOD) kept = kept.mix(fit, if (fits <= 3) 0.3f else 0.05f)
            camera.matchEvery = if (camera.viewFps <= ViewRate.SLOW) IDLE_MS else if (moved && was - now > 1.5f || fits < 4) QUICK_MS else STEADY_MS
            val t = android.os.SystemClock.uptimeMillis()
            if (t - savedAt > SAVE_MS) { savedAt = t; prefs.edit().putString(key, kept.serialize()).apply() }
            val plain = ViewMatch.error(ViewMatch.identity(), p, r, w, h)
            diag = "%d comparisons · off from the RAW by %.1f of 255 levels (uncorrected %.1f) · same picture %.2f%s".format(java.util.Locale.US,
                fits, if (moved) now else was, plain, same, if (flip != 0) " · turned $flip" else "")
        }
    }

    /** Spread of the brightness, in ln. */
    private fun contrast(a: FloatArray): Float {
        val l = FloatArray(a.size / 3) { ln(maxOf(1e-3f, 0.2126f * a[it * 3] + 0.7152f * a[it * 3 + 1] + 0.0722f * a[it * 3 + 2])) }
        val m = l.average().toFloat(); var s = 0f
        for (v in l) s += (v - m) * (v - m)
        return sqrt(s / l.size)
    }

    companion object {
        private const val TAG = "ViewMatcher"
        /** Brightness patterns that agree less than this are not the same picture. */
        private const val SAME = 0.9f
        private const val FLAT = 0.2f
        /** A new correction must be this much closer (screen levels), or the picture would shimmer between equals. */
        private const val WORTH = 0.7f
        private const val GOOD = 6f
        private const val QUICK_MS = 250L
        private const val STEADY_MS = 1000L
        private const val IDLE_MS = 3000L
        private const val SAVE_MS = 30_000L
        /** For Camera info. */
        @Volatile var diag = "off"
    }
}
