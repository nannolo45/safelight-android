package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Develops a real DNG (exported by a script to /tmp/dng1) through Safelight's RAW path; env-gated (DNG_PROBE=1). */
class DngProbeTest {
    @Test fun probe() = runBlocking {
        val dir = File(System.getenv("DNG_DIR") ?: "/tmp/dng1")
        assumeTrue(System.getenv("DNG_PROBE") != null && File(dir, "meta.json").exists())
        val lines = File(dir, "meta.txt").readLines().filter { it.isNotBlank() }.map { it.split(" ") }
        val kv = lines.filter { it[0] != "map" }.associate { it[0] to it.drop(1) }
        fun fa(k: String) = kv[k]!!.map { it.toFloat() }.toFloatArray()
        fun int(k: String) = kv[k]!![0].toFloat().toInt()
        val w = int("w"); val h = int("h")
        val bytes = File(dir, "raw.u16").readBytes()
        val data = ShortArray(w * h); ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(data)
        val cfa = fa("cfa").map { it.toInt() }.toIntArray()   // DNG CFAPattern: 0 R, 1 G, 2 B
        val blackL = fa("black"); val black = FloatArray(4) { blackL[it] }
        val g = (System.getenv("DNG_GAINS") ?: "1.143,1,3.21").split(",").map { it.toFloat() }
        val gains = FloatArray(4) { g[cfa[it]] }
        val neutral = floatArrayOf(1f / g[0], 1f, 1f / g[2])
        val ccm = SensorColor.ccm(fa("fm1"), fa("fm2"), fa("cm1"), fa("cm2"), int("ill1"), int("ill2"), neutral)!!
        val maps = lines.filter { it[0] == "map" }
        val rows = maps[0][3].toInt(); val cols = maps[0][4].toInt()
        val sh = FloatArray(4 * rows * cols)
        for (mp in maps) {
            val pos = mp[1].toInt() * 2 + mp[2].toInt(); val vals = mp.drop(5).map { it.toFloat() }
            for (i in 0 until rows * cols) sh[pos * rows * cols + i] = vals[i]
        }
        val frame = RawFrame(w, h, data, cfa, black, fa("white")[0], gains, ccm, RawFrame.Shading(rows, cols, sh))
        val noise = fa("noise"); frame.noiseS = noise[0]; frame.noiseO = noise[1]
        println("RawNeutral " + RawNeutral.estimate(frame, neutral).joinToString())
        val fin = System.getenv("DNG_FINISH") ?: "print"
        val lut = File("src/main/assets/" + Luts.assetPath("portra400", false, fin)).inputStream().use { Lut.parseBin(it) }
        val boosts = (System.getenv("DNG_LUMA") ?: "1:0.12").split(",")
        for (b in boosts) {
            val v = b.split(":").map { it.toFloat() }
            LumaDenoise.SCALE = v[0]; LumaDenoise.KEEP = v[1]; ChromaDenoise.SCALE = v[2]; val sharp = v[3]
            val look = Recipe(base = "portra400").toLook(0f)
            val ev = AutoExposure.sceneEv((fa("exp")[0] * 1e9).toLong(), int("iso"), 1.8f)
            val shp = look.sharpen * Sharpen.isoScale(int("iso")) * sharp
            val res = RawDeveloper.develop(frame, lut, look, 1, autoExposure = true, sceneEv = ev, rotation = 90, sharpen = if (v.size > 4 && v[4] > 0f) shp else 0f)
            if (!res.lumaSharpened) Sharpen.apply(res.pixels, res.width, res.height, shp, look.sharpenRadius)
            val bb = ByteArray(res.pixels.size * 3)
            for (i in res.pixels.indices) { val p = res.pixels[i]; bb[i * 3] = (p shr 16).toByte(); bb[i * 3 + 1] = (p shr 8).toByte(); bb[i * 3 + 2] = p.toByte() }
            File(dir, "safelight_${b}_${res.width}x${res.height}.rgb").writeBytes(bb)
            println("wrote boost $b ${res.width}x${res.height}")
        }
        LumaDenoise.SCALE = 0.65f; LumaDenoise.KEEP = 0.2f; ChromaDenoise.SCALE = 0.8f
    }
}
