package dev.spektracam

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * 1.5.211 (Tom: quick develop for RAW videos, like for photos): the look a RAW negative was filmed with, kept beside its
 * exposure file (filesDir/negatives/<name>.look), so it can be developed without choosing anything. What the shoot
 * screen adds to a look comes along: the Infrared filter ([response] null = the look's own) and the bloom and mist that were on.
 */
data class NegativeLook(val recipe: Recipe, val title: String, val response: Int? = null, val responseAmt: Float = 0f, val diffuse: List<Diffuse> = emptyList()) {
    fun look(): Look = recipe.simLook(0f).let { l -> response?.let { l.copy(response = it, responseAmt = responseAmt) } ?: l }

    fun encode() = (listOf("1", recipe.encode(), title.replace('\n', ' '), response?.let { "$it $responseAmt" } ?: "-") +
        diffuse.map { "${it.kind} ${it.strength} ${it.size}" }).joinToString("\n")

    companion object {
        private const val TAG = "NegativeLook"
        fun dir(c: Context) = File(c.filesDir, "negatives")
        private fun file(c: Context, name: String) = File(dir(c), "$name.look")
        private fun doneFile(c: Context, name: String) = File(dir(c), "$name.done")

        /** The look on the shoot screen now. */
        fun now(store: Store, lib: LookLibrary): NegativeLook {
            val ir = store.filterOn("ir")
            return NegativeLook(lib.working, lib.active?.name ?: "No look", if (ir) store.irKind else null, if (ir) store.irStrength / 100f else 0f,
                listOfNotNull(store.bloom.takeIf { store.filterOn("bloom") && it.on }, store.mist.takeIf { store.filterOn("mist") && it.on }))
        }

        fun decode(s: String?): NegativeLook? = try {
            val p = s.orEmpty().split('\n')
            if (p.size < 4 || p[0] != "1") null else Recipe.decode(p[1])?.let { r ->
                val ir = p[3].split(' ').takeIf { it.size == 2 }
                NegativeLook(r, p[2], ir?.get(0)?.toInt(), ir?.get(1)?.toFloat() ?: 0f,
                    p.drop(4).filter { it.isNotBlank() }.map { l -> l.split(' ').let { Diffuse(it[0], it[1].toFloat(), it[2].toInt()) } })
            }
        } catch (e: RuntimeException) { null }

        fun save(c: Context, name: String, look: NegativeLook) { dir(c).mkdirs(); file(c, name).writeText(look.encode()) }
        /** null for a negative filmed before 1.5.211. */
        fun of(c: Context, name: String): NegativeLook? = try { decode(file(c, name).takeIf { it.exists() }?.readText()) } catch (e: java.io.IOException) { null }

        /** Developed once, with whatever look: it no longer waits. */
        fun developed(c: Context, name: String, clip: Uri? = null) { try { dir(c).mkdirs(); doneFile(c, name).let { it.createNewFile(); nameOf(c, clip)?.let { n -> it.appendText(n + "\n") } } } catch (e: java.io.IOException) { Log.w(TAG, "mark $name", e) } }
        private fun nameOf(c: Context, clip: Uri?): String? = clip?.let { u -> c.contentResolver.query(u, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }
        /** 1.5.213: developed clip → the negative it was made from, so the gallery keeps them together. */
        fun links(c: Context): Map<String, String> = try {
            dir(c).listFiles { f -> f.name.endsWith(".done") }.orEmpty().flatMap { f -> f.readLines().filter { it.isNotBlank() }.map { it to f.name.removeSuffix(".done") } }.toMap()
        } catch (e: java.io.IOException) { emptyMap() }
        fun waits(c: Context, name: String) = file(c, name).exists() && !doneFile(c, name).exists()

        class Clip(val uri: Uri, val name: String, val durationMs: Long)
        /** Every RAW negative on the phone, newest first. */
        fun clips(c: Context): List<Clip> {
            val out = ArrayList<Clip>()
            try {
                c.contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DURATION),
                    "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?", arrayOf(NegLog.PREFIX + "%"),
                    "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use { q ->
                    while (q.moveToNext()) out += Clip(ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, q.getLong(0)), q.getString(1), q.getLong(2))
                }
            } catch (e: Exception) { Log.w(TAG, "query", e) }
            return out
        }
        /** The negatives not developed yet, whose look is known. */
        fun waiting(c: Context): List<Clip> =
            if (dir(c).list()?.any { it.endsWith(".look") && waits(c, it.removeSuffix(".look")) } != true) emptyList() else clips(c).filter { waits(c, it.name) }
    }
}
