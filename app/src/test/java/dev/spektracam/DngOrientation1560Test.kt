package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 1.5.60: the DNG/EXIF Orientation tag must turn the sensor image exactly as the developed JPEG does
 * (RawDeveloper.Orient). Each EXIF value is applied here the way the TIFF/EXIF spec defines it.
 */
class DngOrientation1560Test {
    /** Where stored pixel (x, y) of a w×h image shows for EXIF orientation [o] (TIFF 6.0 definitions). */
    private fun exifPlace(o: Int, w: Int, h: Int, x: Int, y: Int): Pair<Int, Int> = when (o) {
        1 -> x to y
        2 -> (w - 1 - x) to y
        3 -> (w - 1 - x) to (h - 1 - y)
        4 -> x to (h - 1 - y)
        5 -> y to x                              // row 0 = left side, column 0 = top
        6 -> (h - 1 - y) to x                    // rotate 90 cw
        7 -> (h - 1 - y) to (w - 1 - x)          // row 0 = right side, column 0 = bottom
        8 -> y to (w - 1 - x)                    // rotate 270 cw
        else -> error("bad $o")
    }

    @Test fun tagMatchesDevelopedJpegForEveryTurn() {
        val w = 5; val h = 3
        for (rot in intArrayOf(0, 90, 180, 270)) for (mirror in booleanArrayOf(false, true)) {
            val o = CameraController.exifOrientation(rot, mirror)
            val orient = RawDeveloper.Orient(w, h, rot, mirror)
            for (y in 0 until h) for (x in 0 until w) {
                val (ex, ey) = exifPlace(o, w, h, x, y)
                assertEquals("rot $rot mirror $mirror tag $o at ($x,$y)", orient.index(x, y), ey * orient.outW + ex)
            }
        }
    }

    @Test fun portraitSelfieIsTransverse() {
        // Front sensor 270°, phone upright: 270 − 0 = 270, mirrored like the preview.
        assertEquals(7, CameraController.exifOrientation(270, true))
        assertEquals(6, CameraController.exifOrientation(90, false))   // back camera, upright
    }
}
