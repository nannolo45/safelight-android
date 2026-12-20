package dev.spektracam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult

/**
 * 1.5.115: the colour data a RAW frame is developed with on the GPU (black and white levels, white-balance gains,
 * the sensor's colour matrix, the lens-shading map), read from a capture result. Shared by the RAW video negative
 * ([NegativeRecorder]) and the RAW viewfinder ([RawViewfinder]); the numbers are the RAW photo's.
 */
class RawMeta(val black: FloatArray, val white: Float, val gains: FloatArray, val ccm: FloatArray,
              val shading: FloatArray?, val shRows: Int, val shCols: Int, val shKey: String) {

    class Reader(private val chars: CameraCharacteristics) {
        private val rggb = RawFrame.rggbIndex(chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0)

        fun read(res: TotalCaptureResult): RawMeta {
            val black = res.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.let { d -> FloatArray(4) { d[it] } }
                ?: chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)!!.let { p -> FloatArray(4) { p.getOffsetForIndex(it % 2, it / 2).toFloat() } }
            val white = (res.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
            val g = res.get(CaptureResult.COLOR_CORRECTION_GAINS)
            val rg = if (g != null) floatArrayOf(g.red, g.greenEven, g.greenOdd, g.blue) else floatArrayOf(2f, 1f, 1f, 1.6f)
            val gains = FloatArray(4) { rg[rggb[it]] }
            fun m9(t: android.hardware.camera2.params.ColorSpaceTransform?) = t?.let { x -> FloatArray(9) { x.getElement(it % 3, it / 3).toFloat() } }
            val gainsNeutral = floatArrayOf(1f / rg[0], 1f / ((rg[1] + rg[2]) / 2f), 1f / rg[3])
            val neutralPt = if (g != null && res.get(CaptureResult.CONTROL_AWB_MODE) == CaptureResult.CONTROL_AWB_MODE_OFF) gainsNeutral
                else res.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.let { n -> FloatArray(3) { n[it].toFloat() } } ?: gainsNeutral
            val ccm = SensorColor.ccm(
                m9(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)), m9(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)),
                m9(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)), m9(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)),
                chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 21, (chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2) ?: 17).toInt(),
                neutralPt,
            ) ?: m9(res.get(CaptureResult.COLOR_CORRECTION_TRANSFORM))?.takeIf { !SensorColor.isIdentity(it) }
                ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            val m = res.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
            var sh: FloatArray? = null; var rows = 0; var cols = 0; var key = ""
            if (m != null) {
                rows = m.rowCount; cols = m.columnCount
                // RGBA texel per grid point: the gain for CFA position 0…3.
                sh = FloatArray(rows * cols * 4)
                var hsh = 17
                for (r in 0 until rows) for (c in 0 until cols) for (pos in 0..3) {
                    val v = if (RawDeveloper.shadingLumaOnly) m.getGainFactor(1, c, r) else m.getGainFactor(rggb[pos], c, r)
                    sh[(r * cols + c) * 4 + pos] = v
                    hsh = hsh * 31 + (v * 1000).toInt()
                }
                key = "$rows:$cols:$hsh"
            }
            return RawMeta(black, white, gains, ccm, sh, rows, cols, key)
        }
    }
}
