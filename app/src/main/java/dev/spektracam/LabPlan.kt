package dev.spektracam

import android.content.Context
import java.io.File

/**
 * 1.5.206 (Tom: "developing as a separate process, like film": shoot, then choose in the lab which photo is developed how):
 * the settings one photo is developed with. A photo that still waits ([ShotStore]) keeps them in its folder; without them
 * it is developed as it was shot. [ev]: thirds of a stop on top of the shot's own exposure.
 */
data class LabPlan(val recipe: Recipe, val title: String, val wb: PhotoRedevelop.Wb = PhotoRedevelop.Wb(PhotoRedevelop.Wb.AS_SHOT), val ev: Int = 0) {

    fun encode() = listOf("1", recipe.encode(), title.replace('\n', ' '), "${wb.mode}", "${wb.kelvin}", "$ev").joinToString("\n")

    /** Another look: its own paper and push come with it. */
    fun withLook(name: String, r: Recipe) = copy(recipe = r, title = name)

    /**
     * The saved photo [job] in [dir] with these settings. What belongs to the shot stays: its light meter, its graduated
     * filter, and the lens filters that were switched on by hand rather than by its look.
     */
    fun applyTo(ctx: Context, dir: File, job: ShotStore.Job): ShotStore.Job {
        val shot = job.shot
        val own = recipe.toLook((job.evThirds + ev) / 3f)
        // The infrared filter of the shoot screen, unless it was the old look's own.
        val look = if (job.look.response != job.recipe.response && !recipe.phone) own.copy(response = job.look.response, responseAmt = job.look.responseAmt) else own
        val prefs = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
        fun filter(kind: String, was: Int, now: Int, size: String): Diffuse? = when {
            now > 0 -> Diffuse(kind, now / 100f, prefs.getInt(size, 1).coerceIn(0, 2))
            now == 0 || was >= 0 -> null
            else -> shot.diffuse.firstOrNull { it.kind == kind }
        }
        if (recipe != job.recipe) shot.diffuse = listOfNotNull(filter("bloom", job.recipe.bloom, recipe.bloom, "bloomSize"), filter("mist", job.recipe.mist, recipe.mist, "mistSize"))
        val c = job.cond
        var auto = c.autoWb; var wbName = c.wbName; var out = shot
        when (wb.mode) {
            PhotoRedevelop.Wb.AUTO -> { auto = true; shot.warm = null; wbName = "Auto" }
            PhotoRedevelop.Wb.KELVIN -> balanced(dir, shot.raw)?.let { f ->
                auto = false; wbName = "${wb.kelvin} K"
                out = CameraController.Shot(shot.jpeg, f, null, shot.rotation, shot.mirror, shot.exposureNs, shot.iso, shot.exposureRatio, shot.compEv, shot.decode, shot.takenAt).also {
                    it.stamp = shot.stamp; it.ownStillNr = shot.ownStillNr; it.meterBias = shot.meterBias; it.flashLit = shot.flashLit
                    it.gnd = shot.gnd; it.diffuse = shot.diffuse
                }
            }
        }
        val cond = ShotStore.Conditions(c.fNumber, c.sensorOrientation, auto, wbName, c.frame, Store(ctx).crystalGrain(recipe), c.border)
        return ShotStore.Job(out, recipe, title, look, job.evThirds + ev, job.saveOrig, job.keepDng, job.saveSample, job.p3, job.quality, job.calKey, job.frameRatio, cond)
    }

    /** [raw] balanced for [wb]'s colour temperature with the sensor matrices in the photo's DNG, or null without them. */
    private fun balanced(dir: File, raw: RawFrame?): RawFrame? {
        val f = ShotStore.dngOf(dir) ?: return null
        raw ?: return null
        val dng = try { DngReader.header(f, raw.w, raw.h) } catch (e: Exception) { return null }
        val n = SensorColor.neutralFor(dng.cm1, dng.cm2, dng.ill1, dng.ill2, wb.kelvin.toFloat(), 0f) ?: return null
        return dng.withNeutral(n, raw).also { it.samplesFrom(raw) }
    }

    companion object {
        private fun file(dir: File) = File(dir, "lab")

        fun of(dir: File): LabPlan? = try { decode(file(dir).takeIf { it.exists() }?.readText()) } catch (e: java.io.IOException) { null }

        /** null = as it was shot. */
        fun set(dir: File, plan: LabPlan?) {
            if (plan == null) { file(dir).delete(); return }
            val tmp = File(dir, "lab.tmp"); tmp.writeText(plan.encode())
            check(tmp.renameTo(file(dir))) { "couldn't keep the settings of ${dir.name}" }
        }

        fun decode(s: String?): LabPlan? {
            val p = s?.split('\n') ?: return null
            if (p.size < 6 || p[0] != "1") return null
            return LabPlan(Recipe.decode(p[1]) ?: return null, p[2], PhotoRedevelop.Wb(p[3].toIntOrNull() ?: 0, p[4].toIntOrNull() ?: 5500), p[5].toIntOrNull() ?: 0)
        }
    }
}
