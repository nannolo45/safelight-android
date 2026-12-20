package dev.spektracam

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 1.3.0: highlight priority on the camera side. The phone's auto exposure meters the whole frame: in a dark room with a
 * bright strip of light it pushes ISO and shutter up (ISO 6400, 1/33 s) and the strip clips in the camera's own image,
 * where no film exposure can bring it back. The guard watches how much of the camera frame sits at its ceiling and
 * turns the camera's exposure compensation down in thirds of a stop until bright sources fit, and back up once there is
 * room. The film exposure ([AutoExposure]) then places the scene as usual, on the unclipped image: the photo is metered
 * the same way, so preview and photo still agree.
 *
 * Pure decision logic, so it can be tested; [CameraController.onHighlights] runs it.
 */
object HighlightGuard {
    /** Lower the exposure when more than this share of the frame is at the ceiling (0.4 %: about 12 of 3072 cells). */
    const val CLIP_DOWN = 0.004f
    /**
     * 1.3.1: more than this share at the ceiling (3 %: about 92 cells) is not a light source but part of the scene: a
     * monitor, a lit window, a white wall. Turning the camera down for it crushed the whole room into the bottom few
     * camera levels (1.3.0 on the phone: ISO 112, 1/77 s in a dim room with a monitor), which no film gain can bring
     * back without banding. The guard leaves such frames to the phone's own exposure, and gives back what it took.
     */
    const val CLIP_LARGE = 0.03f
    /** Raise it again only when nothing clips and, one move brighter, the brightest two-hundredth stays under this (linear). */
    const val ROOM_UP = 0.55f
    /**
     * At most this many stops under the phone's own exposure: every stop costs a stop of shadow noise, and the room
     * sinks into the bottom camera levels (banding). 1.3.2: was 3. A monitor at the edge of the frame (under 3 % of it)
     * stays at the ceiling however far the camera goes down, so the guard always ran to its limit: ISO 1286 → 121 on
     * the phone, and the room went black.
     */
    const val MAX_STOPS = 1f
    /** One move = about a third of a stop. */
    const val MOVE_EV = 1f / 3f

    /** Camera compensation steps per move, for a camera whose step is [stepEv] EV. */
    fun perMove(stepEv: Float): Int = max(1, (MOVE_EV / stepEv).roundToInt())

    /** The lowest compensation the guard may use, in camera steps (never under the camera's own range). */
    fun minSteps(stepEv: Float, rangeLower: Int): Int = max(rangeLower, -(MAX_STOPS / stepEv).roundToInt())

    /**
     * Next compensation (camera steps, ≤ 0) from [current], given the share of the frame at the ceiling [clipped] and the
     * linear value of its brightest two-hundredth [bright99].
     */
    fun next(current: Int, clipped: Float, bright99: Float, stepEv: Float, rangeLower: Int): Int {
        val move = perMove(stepEv)
        return when {
            clipped > CLIP_LARGE -> min(0, current + move)
            clipped > CLIP_DOWN -> max(minSteps(stepEv, rangeLower), current - move)
            current < 0 && clipped < CLIP_DOWN / 4 && bright99 * 2f.pow(move * stepEv) < ROOM_UP -> min(0, current + move)
            else -> current
        }
    }
}
