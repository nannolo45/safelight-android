package dev.spektracam

/**
 * 1.5.197 (Tom: a photo pressed earlier was taken later, while framing something else): when a press of the shutter takes
 * a photo. It takes it now, or it isn't taken and the screen says so. A press is never kept for later.
 */
object ShutterGate {
    /** The last photo is still being prepared (a pre-flash): nobody knows when the sensor is free. */
    const val UNKNOWN = Long.MAX_VALUE
    /** A photo that would start later than this after the press would show something else than was framed. */
    const val MAX_LATE_MS = 250L
    /** Photos taken from the phone's JPEG alone once no RAW fits in memory any more; together about one RAW. */
    const val JPEG_EXTRA = 6
    /** Requests the camera may not have begun yet before a press is refused. */
    const val MAX_UNSTARTED = 3
    /** An exposure of unknown length (the phone's own auto exposure), in ms. */
    private const val USUAL_MS = 100L

    /**
     * [capturing]: the last photo isn't over. [plain]: one ordinary photo per press. [lit]: with a flash.
     * [waitMs]: time until the sensor can start it.
     */
    fun canTake(capturing: Boolean, plain: Boolean, lit: Boolean, waitMs: Long): Boolean =
        waitMs <= MAX_LATE_MS && (!capturing || (plain && !lit))

    /** When the sensor is free after one more exposure of [ns], asked for (or started) at [now]. */
    fun freeAt(before: Long, now: Long, ns: Long?): Long = maxOf(before, now) + (ns?.let { it / 1_000_000L } ?: USUAL_MS)
}
