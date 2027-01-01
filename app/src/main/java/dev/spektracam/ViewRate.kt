package dev.spektracam

/**
 * How many frames a second the live picture shows. 1.5.199 also slowed it while a photo developed or the phone was warm;
 * Tom's battery test showed no saving from that, so 1.5.201 took it back. The next test told why: the camera kept giving 30.
 * From 1.5.202 the app leaves the frames out itself ([show]).
 */
object ViewRate {
    const val FULL = 30
    /** Nobody touches or turns the phone, or it is about to shut down from heat. */
    const val SLOW = 15

    /** [heat]: PowerManager's thermal status (3 = severe, 4 = critical). [fixed]: video and merges need every frame. */
    fun pick(idle: Boolean, heat: Int, fixed: Boolean): Int = when {
        fixed -> FULL
        idle || heat >= 4 -> SLOW
        else -> FULL
    }

    /** Whether the frame taken at [ts] is shown, the last shown one being [last] (ns): a third of a frame early still counts. */
    fun show(last: Long, ts: Long, fps: Int): Boolean = fps >= FULL || ts < last || ts - last >= 1_000_000_000L / fps - 11_000_000L
}
