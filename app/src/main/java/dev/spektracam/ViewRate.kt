package dev.spektracam

/**
 * 1.5.199 (Tom's Camera info: 1332 mA with the live picture, heat "severe"): how many frames a second the live picture
 * shows. Every frame is read, copied, cleaned and given the film look, so fewer frames cost less in all of them.
 */
object ViewRate {
    const val FULL = 30
    /** A photo develops, or the phone is getting hot. */
    const val EASY = 20
    /** Nobody touches or turns the phone, or it is very hot. */
    const val SLOW = 15

    /** [heat]: PowerManager's thermal status (2 = moderate, 3 = severe). [fixed]: video and merges need every frame. */
    fun pick(idle: Boolean, developing: Boolean, heat: Int, fixed: Boolean): Int = when {
        fixed -> FULL
        idle || heat >= 3 -> SLOW
        developing || heat >= 2 -> EASY
        else -> FULL
    }
}
