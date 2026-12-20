package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 1.5.125: the live picture's grain follows the crystal grain's strength across density, relative to mid-grey. */
class CrystalCurve15125Test {
    private fun lut(id: String) = File("src/main/assets/" + Luts.assetPath(id, false, "print")).inputStream().use { Lut.parseBin(it) }

    @Test fun curveIsSaneAndOneNearMidGrey() {
        for (id in listOf("portra400", "doublex")) {
            val look = LookLibrary.filmDefault(id).toLook(0f)
            val c = LookProcessor(lut(id), look, 0, 8, 8, null).crystalCurve(32, 3000, id in BW_STOCKS, Emulsion.typeFor(id), StockPhysics.of(id)?.blurUm)
            assertNotNull(id, c); c!!
            println("CURVE $id G: " + (0 until 32 step 4).joinToString { "%.2f".format(c[it * 3 + 1]) })
            assertTrue(id, c.all { it.isFinite() && it in 0f..4f })
            // Somewhere in the middle of the range the curve passes 1 (mid-grey).
            assertTrue(id, (4 until 28).any { kotlin.math.abs(c[it * 3 + 1] - 1f) < 0.25f })
        }
    }
}
