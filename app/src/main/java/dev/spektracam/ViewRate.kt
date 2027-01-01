package dev.spektracam

/**
 * How many frames a second the live picture shows. 1.5.199 also slowed it while a photo developed or the phone was warm;
 * Tom's battery test showed no saving from that, so 1.5.201 took it back. The next test told why: the camera kept giving 30.
 * From 1.5.202 the app leaves the frames out itself ([show]).
 */
object ViewRate {
    const val FULL = 30
    /** Nobody touches or turns the phone, or (Settings › App › Battery saving, off by default) it is very hot. */
    const val SLOW = 15
    /** PowerManager's "severe" thermal status. */
    const val HOT = 3

    /** [heat]: PowerManager's thermal status. [saveHot]: the setting. [fixed]: video and merges need every frame. */
    fun pick(idle: Boolean, heat: Int, saveHot: Boolean, fixed: Boolean): Int = when {
        fixed -> FULL
        idle || (saveHot && heat >= HOT) -> SLOW
        else -> FULL
    }

    /** Whether the frame taken at [ts] is shown, the last shown one being [last] (ns): a third of a frame early still counts. */
    fun show(last: Long, ts: Long, fps: Int): Boolean = fps >= FULL || ts < last || ts - last >= 1_000_000_000L / fps - 11_000_000L

    /** The range that makes the sensor itself run at [SLOW] (it ignores the frame length asked for), or null if it has none. */
    fun sensorRange(offered: List<IntRange>): IntRange? = offered.filter { it.last == SLOW }.maxByOrNull { it.first }
}
