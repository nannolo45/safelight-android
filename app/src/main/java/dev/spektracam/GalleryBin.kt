package dev.spektracam

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 1.5.213: Android's own bin (files stay in it for 30 days). Safelight's files go in and out without a question; for
 * other apps' files Android asks, unless "manage media" is allowed. Create it with the activity (it registers for a result).
 */
class GalleryBin(private val a: ComponentActivity) {
    private var waiting: ((Boolean) -> Unit)? = null
    private val ask = a.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r -> waiting?.also { waiting = null }?.invoke(r.resultCode == android.app.Activity.RESULT_OK) }

    /** Into the bin ([into]) or back out of it. [done] gets the files that moved. */
    fun move(files: List<GalleryFile>, into: Boolean, done: (List<GalleryFile>) -> Unit) = run(files, done,
        { f -> update(f, into) }, { uris -> MediaStore.createTrashRequest(a.contentResolver, uris, into) })

    /** For good. */
    fun delete(files: List<GalleryFile>, done: (List<GalleryFile>) -> Unit) = run(files, done,
        { f -> uris(f).any { u -> attempt(f) { a.contentResolver.delete(u, trashedToo()) } } }, { uris -> MediaStore.createDeleteRequest(a.contentResolver, uris) })

    private fun run(files: List<GalleryFile>, done: (List<GalleryFile>) -> Unit, one: (GalleryFile) -> Boolean, request: (List<Uri>) -> android.app.PendingIntent) {
        a.lifecycleScope.launch {
            val moved = ArrayList<GalleryFile>()
            val rest = withContext(Dispatchers.IO) { files.filter { f -> !(f.own && (forTest?.invoke(f) ?: one(f))).also { if (it) moved += f } } }.filter { it.media }
            if (rest.isEmpty()) { done(moved); return@launch }
            waiting = { ok -> done(if (ok) moved + rest else moved) }
            try { ask.launch(IntentSenderRequest.Builder(request(rest.map { it.uri }).intentSender).build()) }
            catch (e: Exception) { Log.w(TAG, "request", e); waiting = null; done(moved) }
        }
    }

    private fun trashedToo() = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }

    private fun update(f: GalleryFile, into: Boolean): Boolean = uris(f).any { u ->
        attempt(f) { a.contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, if (into) 1 else 0) }, trashedToo()) }
    }

    /** RAWs lie in Documents, which Android's image list may refuse to change: then through the list of all files. */
    private fun uris(f: GalleryFile): List<Uri> = listOfNotNull(f.uri, f.uri.lastPathSegment?.toLongOrNull()?.let { MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL, it) }).distinct()

    private fun attempt(f: GalleryFile, what: () -> Int): Boolean = try { what() > 0 } catch (e: Exception) { Log.w(TAG, f.name, e); false }

    companion object {
        private const val TAG = "GalleryBin"
        /** Tests: in place of the media store. */
        var forTest: ((GalleryFile) -> Boolean)? = null

        /** Can "without asking" still be switched on? (Android 12 and later.) */
        fun canAskLess(c: Context) = Build.VERSION.SDK_INT >= 31 && !MediaStore.canManageMedia(c)
        fun askLess(c: Context) {
            if (Build.VERSION.SDK_INT < 31) return
            try { c.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:${c.packageName}"))) }
            catch (e: android.content.ActivityNotFoundException) { Tr.toast(c, "Not available on this phone", android.widget.Toast.LENGTH_SHORT).show() }
        }

        fun share(c: Context, files: List<GalleryFile>) {
            if (files.isEmpty()) return
            val uris = ArrayList(files.map { it.uri })
            val types = files.map { it.mime.ifEmpty { "*/*" } }.distinct()
            val type = types.singleOrNull() ?: types.map { it.substringBefore('/') }.distinct().singleOrNull()?.let { "$it/*" } ?: "*/*"
            val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]) else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            i.type = type
            i.clipData = android.content.ClipData(null, arrayOf(type), android.content.ClipData.Item(uris[0])).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } }
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try { c.startActivity(Intent.createChooser(i, null)) } catch (e: Exception) { Log.w(TAG, "share", e); Tr.toast(c, "Too many files to share at once", android.widget.Toast.LENGTH_SHORT).show() }
        }

        /** The lab, on these shots: a RAW photo's or a waiting photo's page, or a RAW video's. */
        fun develop(c: Context, shots: List<Shot>) {
            val videos = shots.mapNotNull { s -> s.files.firstOrNull { it.kind == GalleryFile.Kind.NEGATIVE } }
            val photos = shots.filter { s -> s.files.any { it.kind == GalleryFile.Kind.RAW } && s.waiting == null }
            val waiting = shots.filter { it.waiting != null }
            fun stamps(l: List<Shot>) = ArrayList(l.map { it.key.removePrefix("S:") })
            val lab = Intent(c, DevelopPhotosActivity::class.java)
            when {
                waiting.isNotEmpty() && waiting.size >= photos.size -> lab.putExtra(DevelopPhotosActivity.EXTRA_TAB, DevelopPhotosActivity.WAITING).putStringArrayListExtra(DevelopPhotosActivity.EXTRA_STAMPS, stamps(waiting))
                photos.isNotEmpty() -> lab.putExtra(DevelopPhotosActivity.EXTRA_TAB, DevelopPhotosActivity.DEVELOPED).putStringArrayListExtra(DevelopPhotosActivity.EXTRA_STAMPS, stamps(photos))
                videos.isNotEmpty() -> { c.startActivity(Intent(c, DevelopActivity::class.java).putExtra(DevelopActivity.EXTRA_CLIP, videos[0].name)); return }
                else -> { Tr.toast(c, "No RAW was kept, so there is nothing to develop again", android.widget.Toast.LENGTH_SHORT).show(); return }
            }
            c.startActivity(lab)
        }
        /** Can the lab do something with it? Other apps' RAWs aren't in the lab. */
        fun developable(s: Shot) = s.waiting != null || (s.key.startsWith("S:") && s.hasRaw)
    }
}
