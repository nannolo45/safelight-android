package dev.spektracam

import android.content.Context
import java.io.File

/** The phone's side of a [ComputerJob]: a saved photo ([ShotStore]) with the settings of this moment, for a computer. */
object ComputerExport {
    /** Photos a computer can develop: a RAW with a film look. The Standard camera's picture is the phone's own. */
    fun possible(job: ShotStore.Job) = job.shot.raw != null && !job.recipe.phone

    /** [job] as read from [dir] (and changed by its lab settings, if any). The samples' file must still be there. */
    fun of(ctx: Context, dir: File, job: ShotStore.Job, app: String, seed: Int, keep: Boolean): ComputerJob {
        val s = job.shot; val c = job.cond; val raw = s.raw ?: error("no RAW")
        val prefs = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
        val name = if (File(dir, "raw.bin").exists()) "raw.bin" else "raw.dng"
        val at = File(dir, name).length() - raw.w * raw.h * 2L
        check(at >= 0) { "the RAW is cut off" }
        var no = 1
        if (c.border != FilmBorder.OFF) { no = prefs.getInt("filmFrame", 0) % 36 + 1; prefs.edit().putInt("filmFrame", no).apply() }
        return ComputerJob(app, s.stamp ?: dir.name, s.takenAt, job.recipe, job.title, job.look, job.evThirds, s.rotation, s.mirror, s.exposureNs, s.iso,
            s.exposureRatio, s.compEv, s.meterBias, s.warm, s.decode, s.gnd, s.diffuse, c.fNumber, c.sensorOrientation, c.autoWb, c.wbName, c.crystal, c.border, no,
            job.frameRatio, job.p3, job.quality, Luts.finishFrom(prefs), seed, keep, ComputerJob.Switches.now(), name, at, raw)
    }
}
