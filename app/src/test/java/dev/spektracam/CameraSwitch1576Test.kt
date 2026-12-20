package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 1.5.76: switching front/back mid-clip picks a mode of the same shape, no bigger, at the nearest rate. */
class CameraSwitch1576Test {
    private val back = listOf(VideoMode(3840, 2160, 30), VideoMode(3840, 2160, 60), VideoMode(1920, 1080, 30), VideoMode(1920, 1080, 60), VideoMode(1280, 720, 240, true))
    private val front = listOf(VideoMode(1920, 1080, 30), VideoMode(1280, 720, 30), VideoMode(640, 480, 30))

    @Test fun sameModeWhenOffered() = assertEquals(VideoMode(1920, 1080, 30), VideoPlan.switchMode(VideoMode(1920, 1080, 30), front))

    @Test fun fourKGoesToLargestSmaller() = assertEquals(VideoMode(1920, 1080, 30), VideoPlan.switchMode(VideoMode(3840, 2160, 60), front))

    @Test fun backToClipModeExactly() = assertEquals(VideoMode(3840, 2160, 60), VideoPlan.switchMode(VideoMode(3840, 2160, 60), back))

    @Test fun smallClipTakesSmallestBigger() = assertEquals(VideoMode(1920, 1080, 30), VideoPlan.switchMode(VideoMode(960, 540, 30), listOf(VideoMode(3840, 2160, 30), VideoMode(1920, 1080, 30))))

    @Test fun otherShapeRefused() = assertNull(VideoPlan.switchMode(VideoMode(1920, 1080, 30), listOf(VideoMode(640, 480, 30))))

    @Test fun highSpeedNeverPicked() = assertNull(VideoPlan.switchMode(VideoMode(1280, 720, 30), listOf(VideoMode(1280, 720, 240, true))))
}
