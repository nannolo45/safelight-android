package dev.spektracam

import kotlin.math.roundToInt

/**
 * Video (1.1): what the camera and the encoders can do, and the choices built from it.
 * The pure parts (mode list, bitrate, orientation, timestamps) are unit-tested; [VideoCaps] reads the phone.
 */
data class VideoMode(val w: Int, val h: Int, val fps: Int, val highSpeed: Boolean = false) {
    val id get() = "${w}x${h}@$fps" + if (highSpeed) "h" else ""
    /** "4K 60", "1080p 120". */
    val label get() = "${sizeName(w, h)} $fps"
    val frameNs get() = 1_000_000_000L / fps

    companion object {
        fun sizeName(w: Int, h: Int) = when {
            w >= 3840 -> "4K"
            w >= 2560 -> "${h}p"
            else -> "${h}p"
        }

        fun parse(id: String?): VideoMode? {
            val m = Regex("""(\d+)x(\d+)@(\d+)(h?)""").matchEntire(id ?: return null) ?: return null
            return VideoMode(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(), m.groupValues[4] == "h")
        }
    }
}

object VideoPlan {
    /** Film video from RAW: normal speed up to 30 fps, no larger than the sensor binned 2x2. */
    fun rawFits(m: VideoMode, rawW: Int, rawH: Int): Boolean = !m.highSpeed && m.fps <= 30 && maxOf(m.w, m.h) <= rawW / 2 && minOf(m.w, m.h) <= rawH / 2
    /** Frame sizes offered, largest first: 16:9 only (DCI 4K and odd sizes are left out). */
    val SIZES = listOf(3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720)
    /** Normal frame rates; 25 and 50 avoid flicker under 50 Hz mains light. */
    val RATES = listOf(24, 25, 30, 50, 60)

    /** One regular stream size the camera offers, with its shortest frame time (ns). */
    class Stream(val w: Int, val h: Int, val minFrameNs: Long)
    /** One high-speed size with its fixed rates (120, 240…). */
    class HighSpeed(val w: Int, val h: Int, val rates: List<Int>)

    /**
     * Every mode worth offering, best first (largest size, then highest rate). A regular rate needs the stream to be
     * fast enough and an AE target range whose top is that rate; a high-speed rate needs a fixed [r, r] range.
     * [encoderOk] filters out what no hardware encoder can take.
     */
    fun modes(streams: List<Stream>, aeRanges: List<IntRange>, highSpeed: List<HighSpeed>, encoderOk: (Int, Int, Int) -> Boolean): List<VideoMode> {
        val out = ArrayList<VideoMode>()
        for ((w, h) in SIZES) {
            val s = streams.firstOrNull { it.w == w && it.h == h }
            if (s != null) {
                val maxFps = 1e9 / s.minFrameNs.coerceAtLeast(1)
                for (r in RATES.sortedDescending()) {
                    if (r > maxFps + 0.5) continue
                    if (aeRangeFor(aeRanges, r) == null) continue
                    if (!encoderOk(w, h, r)) continue
                    out += VideoMode(w, h, r)
                }
            }
            highSpeed.filter { it.w == w && it.h == h }.flatMap { it.rates }.distinct().sortedDescending().forEach { r ->
                if (r > 60 && encoderOk(w, h, r)) out += VideoMode(w, h, r, highSpeed = true)
            }
        }
        return out.sortedWith(compareByDescending<VideoMode> { it.w * it.h }.thenByDescending { it.fps })
    }

    /** The AE target range for [fps]: fixed [fps, fps] if offered (steady motion), else the range up to fps with the highest floor. */
    fun aeRangeFor(ranges: List<IntRange>, fps: Int): IntRange? =
        ranges.firstOrNull { it.first == fps && it.last == fps } ?: ranges.filter { it.last == fps }.maxByOrNull { it.first }

    /** The default: 4K 30 if there, else the largest size at 30, else the first mode. */
    fun defaultMode(modes: List<VideoMode>): VideoMode? =
        modes.firstOrNull { it.w == 3840 && it.fps == 30 } ?: modes.firstOrNull { !it.highSpeed && it.fps == 30 } ?: modes.firstOrNull()

    /** The stored choice if still offered, else the closest offered (same size, nearest rate), else the default. */
    fun resolve(stored: String?, modes: List<VideoMode>): VideoMode? {
        val want = VideoMode.parse(stored) ?: return defaultMode(modes)
        if (want in modes) return want
        return modes.filter { it.w == want.w && it.h == want.h && it.highSpeed == want.highSpeed }.minByOrNull { kotlin.math.abs(it.fps - want.fps) }
            ?: defaultMode(modes)
    }

    /**
     * 1.5.76: switching cameras during a clip: a regular mode of [modes] with the clip's shape (aspect within 1 %),
     * the largest no bigger than the clip (else the smallest bigger one), at the frame rate nearest the clip's. Null = none fits.
     */
    fun switchMode(clip: VideoMode, modes: List<VideoMode>): VideoMode? {
        val aspect = clip.w.toFloat() / clip.h
        val same = modes.filter { !it.highSpeed && kotlin.math.abs(it.w.toFloat() / it.h - aspect) < aspect * 0.01f }
        if (same.isEmpty()) return null
        if (clip in same) return clip
        val area = clip.w.toLong() * clip.h
        val smaller = same.filter { it.w.toLong() * it.h <= area }
        val pool = if (smaller.isNotEmpty()) smaller.filter { it.w.toLong() * it.h == smaller.maxOf { s -> s.w.toLong() * s.h } }
            else same.filter { it.w.toLong() * it.h == same.minOf { s -> s.w.toLong() * s.h } }
        return pool.minByOrNull { kotlin.math.abs(it.fps - clip.fps) }
    }

    /** Next frame size (largest first, wrapping), keeping the rate as close as that size allows; regular modes are preferred over high speed. */
    fun nextSize(modes: List<VideoMode>, cur: VideoMode?): VideoMode? {
        if (modes.isEmpty()) return null
        cur ?: return defaultMode(modes)
        val sizes = modes.map { it.w to it.h }.distinct()
        val (w, h) = sizes[(sizes.indexOf(cur.w to cur.h) + 1).mod(sizes.size)]
        val there = modes.filter { it.w == w && it.h == h }
        return there.minWithOrNull(compareBy<VideoMode> { kotlin.math.abs(it.fps - cur.fps) }.thenBy { it.highSpeed != cur.highSpeed })
    }

    /** Next frame rate of the same size (slowest → fastest, wrapping). */
    fun nextRate(modes: List<VideoMode>, cur: VideoMode?): VideoMode? {
        if (modes.isEmpty()) return null
        cur ?: return defaultMode(modes)
        val rates = modes.filter { it.w == cur.w && it.h == cur.h }.sortedBy { it.fps }
        if (rates.isEmpty()) return defaultMode(modes)
        return rates[(rates.indexOf(cur) + 1).mod(rates.size)]
    }

    /**
     * Auto shutter speed for video: twice the frame rate ("180° shutter": 1/48 s at 24 fps), moved to the nearest speed
     * that doesn't flicker under mains light ([mainsHz] 50 → 1/100, 1/50, 1/33, 1/25 s; 60 → 1/120, 1/60, 1/40, 1/30 s;
     * 0 = leave it). Never longer than a frame.
     */
    fun baseShutterNs(fps: Int, mainsHz: Int): Long {
        val frame = 1_000_000_000L / fps
        val ideal = frame / 2
        if (mainsHz <= 0) return ideal
        val half = 1_000_000_000L / (2 * mainsHz)
        val safe = (1..8).map { it * half }.filter { it <= frame }
        return safe.minByOrNull { kotlin.math.abs(kotlin.math.ln(it.toDouble() / ideal)) } ?: ideal
    }

    /** Mains frequency by country (ISO code): 60 Hz in the Americas' north, parts of Asia and a few others; 50 Hz elsewhere. */
    fun mainsFor(country: String): Int = if (country.uppercase() in MAINS_60) 60 else 50
    private val MAINS_60 = setOf("US", "CA", "MX", "BR", "CO", "VE", "PE", "EC", "CU", "DO", "PR", "GT", "HN", "NI", "CR", "PA", "SV",
        "KR", "TW", "PH", "SA", "LR", "BS", "BZ", "HT", "JM", "TT", "GU", "VI", "KY", "BM", "SR", "GY")

    // ---------- encoding ----------

    val QUALITIES = listOf("std" to "Standard", "high" to "High", "max" to "Max")

    /**
     * Target bitrate: bits per pixel per frame × pixels × rate. HEVC needs about 2/3 of H.264 for the same picture.
     * Grain and film texture are expensive to encode, hence fairly generous figures.
     * [rate] is the playback rate (slow motion encodes at 30), clamped to the encoder's range.
     */
    fun bitrate(w: Int, h: Int, rate: Int, hevc: Boolean, quality: String, maxBps: Int = Int.MAX_VALUE): Int {
        val bpp = when (quality) { "std" -> 0.07; "max" -> 0.2; "neg" -> 0.8; else -> 0.12 } * if (hevc) 1.0 else 1.5
        val bps = (w.toDouble() * h * rate * bpp).roundToInt()
        return bps.coerceIn(2_000_000, maxBps.coerceAtLeast(2_000_000))
    }

    /** "~75 Mbit/s · ~560 MB/min". */
    fun bitrateLabel(bps: Int): String {
        val mbps = bps / 1e6
        val mbPerMin = bps / 8.0 * 60 / 1e6
        return "${mbps.roundToInt()} Mbit/s · ~${(mbPerMin / 10).roundToInt() * 10} MB/min"
    }

    /**
     * Rotation the player applies (MP4 orientation hint). Frames are encoded landscape: the upright portrait preview
     * turned 90° counter-clockwise, so a phone held upright needs 90°. [deviceOrientation] is the OrientationEventListener
     * value rounded to 0/90/180/270, as for photos.
     */
    fun orientationHint(deviceOrientation: Int): Int = (90 + deviceOrientation) % 360

    /**
     * Presentation time (µs) of a frame captured at [ts] ns, the first frame at [t0]. Slow motion stretches time so that a
     * [captureFps] clip plays at [playFps].
     */
    fun ptsUs(ts: Long, t0: Long, captureFps: Int, playFps: Int, slowMo: Boolean): Long {
        val d = (ts - t0).coerceAtLeast(0)
        val scaled = if (slowMo && captureFps > playFps) d * captureFps / playFps else d
        return scaled / 1000
    }

    /** "00:42", "1:02:03". */
    fun clock(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600; val m = (s / 60) % 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
    }
}

/**
 * Video auto-exposure with the shutter held still (1.1.4). The phone's own auto-exposure picks the shutter speed itself
 * (often 1/100 s where 1/50 would do, at twice the ISO), and Android 13 has no "shutter priority". So the phone's AE
 * runs only for a moment when the camera opens: its exposure and the image brightness it produced are taken over
 * ([start]), then the sensor is driven by hand: the shutter stays at [baseExpNs] and the ISO follows the brightness
 * ([step]). In bright light, with the ISO at its lowest, the shutter gets faster; in the dark, at the highest ISO, it
 * gets slower, up to one frame. A manual shutter speed or a manual ISO is respected, the other one follows.
 * Pure arithmetic, unit-tested; CameraController feeds it.
 */
class VideoAe(val baseExpNs: Long, val frameNs: Long, val minExpNs: Long, val isoMin: Int, val isoMax: Int) {
    /** Image brightness (mean linear luminance, 0…1) to hold; −1 until [start]. */
    var target = -1f; private set
    /** Exposure time × ISO currently asked for. */
    var product = 0.0; private set
    val running get() = target > 0f

    fun start(expNs: Long, iso: Int, mean: Float) {
        product = expNs.toDouble() * iso
        // A covered lens or a lamp filling the frame must not become the level to hold.
        target = mean.coerceIn(0.05f, 0.35f)
    }

    /** Shutter and ISO for the current [product] under the manual choices (null = auto). */
    fun split(manualExpNs: Long?, manualIso: Int?): Pair<Long, Int> {
        val maxExp = frameNs
        if (manualExpNs != null) {
            val exp = manualExpNs.coerceIn(minExpNs, maxExp)
            return exp to (manualIso ?: (product / exp).toInt().coerceIn(isoMin, isoMax))
        }
        if (manualIso != null) return (product / manualIso).toLong().coerceIn(minExpNs, maxExp) to manualIso
        val base = baseExpNs.coerceIn(minExpNs, maxExp)
        val iso = product / base
        return when {
            iso < isoMin -> (product / isoMin).toLong().coerceIn(minExpNs, base) to isoMin
            iso > isoMax -> (product / isoMax).toLong().coerceIn(base, maxExp) to isoMax
            else -> base to iso.toInt()
        }
    }

    /**
     * One correction from the measured [mean] brightness. Small errors are left alone (no pumping), larger ones are
     * corrected by a bit more than half each time (the change takes a few frames to show, so a full correction would
     * overshoot). Returns true if shutter or ISO changed.
     */
    fun step(mean: Float, manualExpNs: Long?, manualIso: Int?): Boolean {
        if (!running || mean <= 0f) return false
        val stops = (kotlin.math.ln((target / mean.coerceAtLeast(1e-4f)).toDouble()) / kotlin.math.ln(2.0)).coerceIn(-2.0, 2.0)
        if (kotlin.math.abs(stops) < DEAD_STOPS) return false
        val before = split(manualExpNs, manualIso)
        product *= Math.pow(2.0, stops * 0.6)
        val after = split(manualExpNs, manualIso)
        // Don't wind up beyond what shutter and ISO can deliver.
        product = after.first.toDouble() * after.second
        return after != before
    }

    companion object { const val DEAD_STOPS = 0.15 }
}
