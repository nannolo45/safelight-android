package dev.spektracam

/**
 * How many frames a second the live picture shows. 1.5.199 also slowed it while a photo developed or the phone was warm;
 * Tom's battery test showed no saving from that (30 fps 1050 mA, 20 fps 1047, 15 fps 1091), so 1.5.201 took it back.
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
}
