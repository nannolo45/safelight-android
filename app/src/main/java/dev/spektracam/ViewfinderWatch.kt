package dev.spektracam

/**
 * 1.5.152 (Tom: black viewfinder on coming back with Standard camera): notices that no picture reaches the viewfinder
 * any more and says when to start the camera afresh. Each new try waits twice as long, so a camera that is only slow is
 * never interrupted over and over, and after [MAX_TRIES] it stops until a frame comes or the app is opened again.
 */
class ViewfinderWatch {
    private var armed = false
    private var since = 0L
    private var tries = 0

    /** The camera has been asked for (the app came to the front). */
    fun arm(now: Long) { armed = true; since = now; tries = 0 }
    fun disarm() { armed = false }

    /** [frameAt]: when the newest frame was drawn; [busy]: a photo, series or recording that may hold the live picture up. */
    fun stalled(now: Long, frameAt: Long, busy: Boolean): Boolean {
        if (!armed) return false
        if (busy) { since = now; return false }
        if (frameAt > since) { since = frameAt; tries = 0 }
        if (tries >= MAX_TRIES || now - since < (WAIT_MS shl tries)) return false
        tries++; since = now
        return true
    }

    companion object {
        const val WAIT_MS = 3000L
        const val MAX_TRIES = 3
        const val TICK_MS = 1000L
    }
}
