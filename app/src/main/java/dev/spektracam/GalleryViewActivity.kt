package dev.spektracam

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * 1.5.213 (Tom picked mockup A): one shot, big, with the strip of its looks. Opened from [GalleryActivity], from the last
 * photo on the shoot screen, or by another app that opens a photo or video.
 */
class GalleryViewActivity : ComponentActivity() {
    private lateinit var mover: GalleryBin
    private lateinit var thumbs: GalleryThumbs
    private lateinit var root: FrameLayout
    private lateinit var photo: GalleryPhotoView
    private lateinit var texture: TextureView
    private lateinit var top: LinearLayout
    private lateinit var title: TextView
    private lateinit var facts: TextView
    private lateinit var bottom: LinearLayout
    private lateinit var named: TextView
    private lateinit var compare: TextView
    private lateinit var strip: LinearLayout
    private lateinit var stripRow: LinearLayout
    private lateinit var controls: GalleryPlayer
    private lateinit var actions: LinearLayout
    private lateinit var wait: TextView
    private lateinit var undo: LinearLayout
    private var sheet: GalleryFilesSheet? = null

    private var shots = listOf<Shot>()
    private var at = 0
    private var look = 0
    /** The look on the right of the divider; -1 = not comparing. */
    private var against = -1
    /** Only these shots are swiped through (the gallery's filter); null = decided by what was opened. */
    private var keys: Set<String>? = null
    private var bars = true
    private var pictureJob: Job? = null
    private var factsJob: Job? = null
    private var loadJob: Job? = null
    private var fine = false
    private val shot get() = shots[at]
    private val file get() = shot.versions[look]
    private fun dp(v: Float) = Ui.dp(this, v)

    private val back = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { if (sheet != null) closeSheet() else if (against >= 0) compareWith(-1); isEnabled = sheet != null || against >= 0 }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mover = GalleryBin(this); thumbs = GalleryThumbs(this, lifecycleScope)
        Themes.apply(this)
        if (!open()) { Tr.toast(this, "This file can't be opened", Toast.LENGTH_SHORT).show(); finish(); return }
        build()
        show(null)
    }

    /** What to begin with: the gallery's list, or the one file until the store is read. */
    private fun open(): Boolean {
        val key = intent.getStringExtra(EXTRA_SHOT)
        val list = GalleryShots.session
        if (key != null && list.any { it.key == key }) {
            shots = list.filter { it.versions.isNotEmpty() }; keys = list.map { it.key }.toSet(); at = shots.indexOfFirst { it.key == key }
            if (at >= 0) return true
        }
        val u = intent.data ?: return false
        var name = u.lastPathSegment ?: "?"; var size = 0L
        try {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { q -> if (q.moveToFirst()) { name = q.getString(0) ?: name; size = q.getLong(1) } }
        } catch (e: Exception) { Log.w(TAG, "name of the opened file", e) }
        val mime = (try { contentResolver.getType(u) } catch (e: Exception) { null }) ?: intent.type ?: ""
        val kind = GalleryShots.kindOf(name, "", mime).takeIf { it != GalleryFile.Kind.SIDE && it != GalleryFile.Kind.FRAME } ?: GalleryFile.Kind.LOOK
        val taken = GalleryShots.STAMP.find(name)?.let { GalleryShots.stampTime(it.groupValues[2]) } ?: 0L
        shots = listOf(Shot(ALONE, taken, listOf(GalleryFile(u, name, "", mime, kind, taken, size, own = false, media = u.authority == MediaStore.AUTHORITY)))); at = 0
        return true
    }

    override fun onResume() { super.onResume(); if (shots.isNotEmpty()) reload() }
    override fun onPause() { if (::controls.isInitialized) controls.pause(); super.onPause() }
    override fun onDestroy() { if (::controls.isInitialized) controls.release(); super.onDestroy() }

    /** Reads the store again and stays on the file shown, if it is still there. */
    private fun reload() {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) { GalleryShots.load(this@GalleryViewActivity) }.filter { it.versions.isNotEmpty() }
            val now = file; val alone = shot.key == ALONE
            val s = all.firstOrNull { s -> s.versions.any { GalleryShots.same(it.uri, now.uri) } }
            if (s == null) {
                // Not in the store (a file of another app that may not be read), or deleted meanwhile.
                if (!alone) { val l = all.filter { it.key in keys.orEmpty() }; if (l.isEmpty()) finish() else { shots = l; at = at.coerceAtMost(l.lastIndex); look = 0; show(null) } }
                return@launch
            }
            val k = keys ?: all.filter { if (s.own) it.own else it.files.firstOrNull()?.path == s.files[0].path }.map { it.key }.toSet().also { keys = it }
            val before = shot
            shots = all.filter { it.key in k || it.key == s.key }; at = shots.indexOf(s)
            look = s.versions.indexOfFirst { GalleryShots.same(it.uri, now.uri) }
            if (alone || before.files.map { it.uri } != s.files.map { it.uri }) { against = -1; photo.other = null; labels(); buildStrip(); buildActions() }
        }
    }

    // ---------- the page ----------

    private fun icon(id: Int, what: String, onClick: (View) -> Unit) = ImageView(this).apply {
        setImageDrawable(getDrawable(id)!!.mutate().apply { setTint(Ui.PAPER) }); scaleType = ImageView.ScaleType.CENTER; contentDescription = what; setOnClickListener(onClick)
        layoutParams = LinearLayout.LayoutParams(dp(48f), dp(48f))
    }

    private fun build() {
        photo = GalleryPhotoView(this).apply {
            setBackgroundColor(Ui.INK)
            onTap = { if (sheet == null) showBars(!bars) }
            onSwipe = { w -> when (w) {
                GalleryPhotoView.Way.NEXT -> go(at + 1, 0, w); GalleryPhotoView.Way.PREVIOUS -> go(at - 1, 0, w)
                GalleryPhotoView.Way.UP -> go(at, look + 1, w); GalleryPhotoView.Way.DOWN -> go(at, look - 1, w)
            } }
            onZoom = { if (!fine && sharpness() < 1f) finer() }
            onMoved = { controls.place() }
        }
        texture = TextureView(this).apply { visibility = View.GONE; isClickable = false; isFocusable = false }
        controls = GalleryPlayer(this, texture, photo) { ms -> saveFrame(ms) }
        title = Ui.label(this, "", 16f, Ui.PAPER).apply { typeface = Fonts.sansSemi; maxLines = 1 }
        facts = Ui.label(this, "", 12f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Ui.INK); isClickable = true
            addView(icon(R.drawable.ic_back, "Back") { finish() })
            addView(Ui.vstack(context).apply { addView(title); addView(facts) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(icon(R.drawable.ic_view_grid, "All photos") { allPhotos() })
            addView(icon(R.drawable.ic_g_more, "More") { more(it) })
        }
        named = Ui.label(this, "", 13f, Ui.PAPER).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        compare = Ui.chip(this, "Compare", false) { compareWith(if (against >= 0) -1 else (1 until shot.versions.size).map { (look + it) % shot.versions.size }.first { !shot.versions[it].isVideo }) }
        strip = LinearLayout(this)
        stripRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(strip) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        actions = LinearLayout(this)
        bottom = Ui.vstack(this).apply {
            setBackgroundColor(Ui.INK); isClickable = true; setPadding(dp(12f), dp(6f), dp(12f), dp(4f))
            addView(LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; addView(named, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) }); addView(compare) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)))
            addView(controls.view, Ui.matchWrap())
            addView(stripRow, Ui.matchWrap().apply { topMargin = dp(6f) })
            addView(actions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(62f)).apply { topMargin = dp(4f) })
        }
        wait = Ui.label(this, "", 14f, Ui.PAPER).apply { visibility = View.GONE; background = Ui.rounded(0xCC151515.toInt(), dp(4f).toFloat()); setTextColor(0xFFF2EDE4.toInt()); setPadding(dp(12f), dp(8f), dp(12f), dp(8f)) }
        undo = GalleryActivity.undoBar(this)
        root = FrameLayout(this).apply {
            addView(photo); addView(texture, FrameLayout.LayoutParams(1, 1))
            addView(this@GalleryViewActivity.top, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56f), Gravity.TOP))
            addView(this@GalleryViewActivity.bottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            addView(wait, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(undo, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50f), Gravity.TOP).apply { setMargins(dp(12f), dp(64f), dp(12f), 0) })
        }
        setContentView(root)
        bottom.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> insets() }
        onBackPressedDispatcher.addCallback(this, back)
        turned(resources.configuration)
    }

    private fun insets() = photo.insets(if (bars) top.height else 0, if (bars) bottom.height else 0)

    private fun showBars(on: Boolean) {
        bars = on
        top.visibility = if (on) View.VISIBLE else View.GONE; bottom.visibility = if (on) View.VISIBLE else View.GONE
        root.post { insets() }
    }

    override fun onConfigurationChanged(c: Configuration) { super.onConfigurationChanged(c); if (::root.isInitialized) turned(c) }

    /** Held sideways the picture gets the height: only the line with the name and the player stay. */
    private fun turned(c: Configuration) {
        val flat = c.orientation == Configuration.ORIENTATION_LANDSCAPE
        stripRow.visibility = if (flat) View.GONE else View.VISIBLE; actions.visibility = if (flat) View.GONE else View.VISIBLE
        photo.show(photo.bitmap)
    }

    // ---------- going from one to the next ----------

    private fun go(s: Int, l: Int, from: GalleryPhotoView.Way?) {
        if (s !in shots.indices || l !in shots[s].versions.indices) return
        if (s == at && l == look) return
        val same = s == at
        at = s; look = l
        if (against == look) against = -1
        show(from, same)
    }

    /** [keepZoom]: another look of the same photo, to compare a detail. */
    private fun show(from: GalleryPhotoView.Way?, keepZoom: Boolean = false) {
        closeSheet(); controls.stop()
        val f = file
        if (against < 0) photo.other = null
        photo.zoomable = !f.isVideo; fine = false
        labels(); buildStrip(); buildActions(); loadFacts()
        pictureJob?.cancel(); wait.visibility = View.GONE
        val k = f.uri
        mids.get(k)?.let { photo.show(it, from, keepZoom && !f.isVideo); ready(f); return }
        // The old picture doesn't stand in for the new one.
        photo.show(null, null, keepZoom)
        pictureJob = lifecycleScope.launch {
            val small = withContext(Dispatchers.IO) { GalleryShots.thumb(this@GalleryViewActivity, f, 640) }
            if (small != null) photo.show(small, from, keepZoom)
            if (f.kind == GalleryFile.Kind.RAW) { wait.text = Tr.t("Reading the RAW…"); wait.visibility = View.VISIBLE }
            val b = GalleryShots.picture(this@GalleryViewActivity, f, MID)
            wait.visibility = View.GONE
            if (b != null) { mids.put(k, b); photo.show(b, if (small == null) from else null, true) }
            else if (small == null) { wait.text = Tr.t("This file can't be shown"); wait.visibility = View.VISIBLE }
            ready(f)
        }
    }

    private fun ready(f: GalleryFile) {
        if (f.isVideo) controls.load(f)
        // The next shot, so that a swipe finds it ready.
        val n = shots.getOrNull(at + 1)?.versions?.firstOrNull()?.takeIf { it.kind == GalleryFile.Kind.LOOK && mids.get(it.uri) == null } ?: return
        pictureJob = lifecycleScope.launch { GalleryShots.picture(this@GalleryViewActivity, n, MID)?.let { mids.put(n.uri, it) } }
    }

    /** Zoomed in: the picture in its full size. */
    private fun finer() {
        val f = file
        if (f.isVideo || f.kind == GalleryFile.Kind.RAW) return
        fine = true
        pictureJob?.cancel()
        pictureJob = lifecycleScope.launch { GalleryShots.picture(this@GalleryViewActivity, f, FULL)?.let { if (file == f) photo.show(it, null, true) } }
    }

    private fun labels() {
        val s = shot; val f = file
        title.text = if (s.takenAt > 0) GalleryActivity.Days(this).of(s.takenAt) + ", " + DateFormat.getTimeInstance(DateFormat.SHORT, GalleryActivity.locale()).format(Date(s.takenAt)) else f.name
        val r = s.versions.getOrNull(against)
        named.text = if (r != null) GalleryShots.label(f) + "  |  " + GalleryShots.label(r)
            else listOfNotNull(GalleryShots.label(f), formatOf(f).takeIf { it != GalleryShots.label(f) }, f.size.takeIf { it > 0 }?.let { GalleryActivity.sizeText(it) }).joinToString(" · ")
        compare.visibility = if (!f.isVideo && s.versions.count { !it.isVideo } > 1) View.VISIBLE else View.GONE
        val on = against >= 0
        compare.background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f)); compare.isSelected = on
        controls.view.visibility = if (f.isVideo) View.VISIBLE else View.GONE
        texture.visibility = View.GONE
    }

    private fun loadFacts() {
        val f = file; val s = shot
        facts.text = if (f.isVideo && f.w > 0) "${f.w} × ${f.h}, ${GalleryShots.clock(f.durationMs)}" else ""
        factsJob?.cancel()
        factsJob = lifecycleScope.launch {
            val line = withContext(Dispatchers.IO) {
                s.versions.forEach { GalleryShots.readTitle(this@GalleryViewActivity, it) }
                if (f.isVideo) null else exif(f)?.let { shotLine(it) }
            }
            if (line != null) facts.text = line
            labels(); if (against >= 0) photo.names(GalleryShots.label(f), GalleryShots.label(s.versions[against]))
        }
    }

    private fun exif(f: GalleryFile): ExifInterface? = try { contentResolver.openInputStream(f.uri)?.use { ExifInterface(it) } } catch (e: Exception) { null }

    private fun shotLine(x: ExifInterface) = listOfNotNull(
        x.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0).takeIf { it > 0 }?.let { "ISO $it" },
        x.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0).takeIf { it > 0 }?.let { if (it >= 0.4) "%.1f s".format(GalleryActivity.locale(), it) else "1/${Math.round(1 / it)} s" },
        x.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0).takeIf { it > 0 }?.let { "f/%.1f".format(GalleryActivity.locale(), it) }).joinToString(", ")

    private fun buildStrip() {
        strip.removeAllViews(); while (stripRow.childCount > 1) stripRow.removeViewAt(1)
        val s = shot
        s.versions.forEachIndexed { i, f ->
            val edge = when (i) { look -> Ui.ACCENT; against -> Ui.PAPER; else -> 0 }
            strip.addView(ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Ui.CARD); contentDescription = GalleryShots.label(f); isSelected = i == look
                if (edge != 0) { foreground = Ui.rounded(0, 0f, edge, dp(2.5f)) }
                thumbs.into(this, f, dp(66f))
                setOnClickListener { if (against >= 0) { if (i != look && !f.isVideo) compareWith(i) } else go(at, i, null) }
            }, LinearLayout.LayoutParams(dp(54f), dp(66f)).apply { marginEnd = dp(6f) })
        }
        strip.post { strip.getChildAt(look)?.let { it.requestRectangleOnScreen(android.graphics.Rect(0, 0, it.width, it.height)) } }
        if (GalleryBin.developable(s)) stripRow.addView(Ui.label(this, if (s.waiting != null) "Develop it now" else "Develop new look", 12f, Ui.PAPER).apply {
            gravity = Gravity.CENTER; typeface = Fonts.sansSemi; setPadding(dp(6f), 0, dp(6f), 0)
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
            setOnClickListener { GalleryBin.develop(context, listOf(shot)) }
        }, LinearLayout.LayoutParams(dp(78f), dp(66f)).apply { marginStart = dp(8f) })
    }

    private fun compareWith(i: Int) {
        against = i; back.isEnabled = i >= 0 || sheet != null
        labels(); buildStrip()
        if (i < 0) { photo.other = null; return }
        val f = shot.versions[i]; val l = file
        lifecycleScope.launch {
            val b = mids.get(f.uri) ?: run {
                wait.text = Tr.t("One moment…"); wait.visibility = View.VISIBLE
                GalleryShots.picture(this@GalleryViewActivity, f, MID)?.also { mids.put(f.uri, it) }.also { wait.visibility = View.GONE }
            }
            if (against == i && file == l) { photo.other = b; photo.names(GalleryShots.label(l), GalleryShots.label(f)) }
        }
    }

    // ---------- what can be done with it ----------

    private fun buildActions() {
        actions.removeAllViews()
        fun add(icon: Int, name: String, onClick: (View) -> Unit) = actions.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            addView(ImageView(context).apply { setImageDrawable(getDrawable(icon)!!.mutate().apply { setTint(Ui.PAPER) }); scaleType = ImageView.ScaleType.FIT_CENTER }, LinearLayout.LayoutParams(dp(23f), dp(23f)))
            addView(Ui.label(context, name, 12f, Ui.PAPER).apply { maxLines = 1; gravity = Gravity.CENTER; setPadding(0, dp(4f), 0, 0) })
            setOnClickListener(onClick)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        add(R.drawable.ic_g_share, "Share") { GalleryBin.share(this, listOf(file)) }
        add(R.drawable.ic_info, "Details") { details() }
        if (shot.key != ALONE) add(R.drawable.ic_g_files, "Files") { openSheet() }
        if (file.media) add(R.drawable.ic_g_bin, "Delete") { delete(it) }
    }

    private fun allPhotos() {
        // From the gallery: back to it, where it was.
        if (intent.hasExtra(EXTRA_SHOT)) finish() else startActivity(Intent(this, GalleryActivity::class.java))
    }

    private fun more(v: View) {
        val f = file
        ThemedPopup(this, v).apply {
            menu.add(0, 1, 0, "Open in another app")
            if (shot.key != ALONE && look > 0) menu.add(0, 2, 1, "Use as cover")
            if (f.kind == GalleryFile.Kind.LOOK && GrainZoomActivity.on(this@GalleryViewActivity)) menu.add(0, 3, 2, "Zoom into the grain")
            setOnMenuItemClickListener { m ->
                when (m.itemId) {
                    1 -> otherApp(f)
                    2 -> { GalleryShots.setCover(this@GalleryViewActivity, shot, f); reload(); Tr.toast(this@GalleryViewActivity, "This is now the shot's cover", Toast.LENGTH_SHORT).show() }
                    3 -> GrainZoomActivity.open(this@GalleryViewActivity, f.uri)
                }
                true
            }
        }.show()
    }

    private fun otherApp(f: GalleryFile) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(f.uri, f.mime.ifEmpty { "image/*" }).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(i, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(componentName))) }
        catch (e: Exception) { Log.w(TAG, "open elsewhere", e); Tr.toast(this, "No app can open this file", Toast.LENGTH_SHORT).show() }
    }

    private fun details() {
        val f = file; val s = shot
        lifecycleScope.launch {
            val x = if (f.isVideo) null else withContext(Dispatchers.IO) { exif(f) }
            val w = f.w.takeIf { it > 0 } ?: x?.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0) ?: 0; val h = f.h.takeIf { it > 0 } ?: x?.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0) ?: 0
            val loc = GalleryActivity.locale()
            val lines = listOfNotNull(
                "Look" to GalleryShots.label(f),
                s.takenAt.takeIf { it > 0 }?.let { "Taken" to DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT, loc).format(Date(it)) },
                x?.let { shotLine(it) }?.takeIf { it.isNotEmpty() }?.let { "Exposure" to it },
                x?.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0)?.takeIf { it > 0 }?.let { "Focal length" to "%.1f mm".format(loc, it) },
                x?.let { listOfNotNull(it.getAttribute(ExifInterface.TAG_MAKE), it.getAttribute(ExifInterface.TAG_MODEL)).joinToString(" ") }?.takeIf { it.isNotBlank() }?.let { "Camera" to it },
                f.durationMs.takeIf { it > 0 }?.let { "Length" to GalleryShots.clock(it) },
                if (w > 0 && h > 0) "Size" to "$w × $h" + (if (f.isVideo) "" else String.format(loc, ", %.1f MP", w * h / 1e6)) else null,
                "File" to f.name + "\n" + listOfNotNull(f.path.trimEnd('/').takeIf { it.isNotEmpty() }, formatOf(f), f.size.takeIf { it > 0 }?.let { GalleryActivity.sizeText(it) }).joinToString(", "),
                x?.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION)?.takeIf { " · base " in it }?.let { "How it was developed" to it })
            TrAlert(this@GalleryViewActivity).setTitle("Details").setView(ScrollView(this@GalleryViewActivity).apply {
                addView(Ui.vstack(context).apply {
                    setPadding(dp(24f), dp(8f), dp(24f), dp(8f))
                    for ((k, v) in lines) { addView(Ui.label(context, Tr.t(k), 12f)); addView(Ui.label(context, v, 15f, Ui.PAPER).apply { setTextIsSelectable(true); setPadding(0, dp(1f), 0, dp(10f)); Tr.skip(this) }) }
                })
            }).setPositiveButton("Close", null).show()
        }
    }

    private fun delete(v: View) {
        val s = shot; val f = file
        if (s.waiting != null) { Tr.toast(this, "Photos still to be developed can't be deleted here", Toast.LENGTH_SHORT).show(); return }
        val one = listOf(f) + GalleryShots.sidesOf(s, f)
        if (s.versions.size == 1) { toBin(s.files); return }
        ThemedPopup(this, v).apply {
            menu.add(0, 1, 0, Tr.t("Delete only this one: {0}").replace("{0}", GalleryShots.label(f)))
            menu.add(0, 2, 1, Tr.t("Delete the whole shot, ${s.files.size} files"))
            setOnMenuItemClickListener { m -> toBin(if (m.itemId == 1) one else s.files); true }
        }.show()
    }

    fun toBin(files: List<GalleryFile>) = mover.move(files, true) { moved ->
        if (moved.isEmpty()) return@move
        val old = shots; val oldAt = at; val oldLook = look
        val gone = moved.toSet(); val key = shot.key
        val left = shots.map { s -> if (s.files.none { it in gone }) s else Shot(s.key, s.takenAt, s.files - gone, s.waiting) }.filter { it.versions.isNotEmpty() }
        GalleryActivity.offerUndo(undo, Tr.t("Moved to the bin")) {
            mover.move(moved, false) { shots = old; at = oldAt; look = oldLook; against = -1; show(null); reload() }
        }
        closeSheet(); against = -1
        if (left.isEmpty()) { finish(); return@move }
        shots = left
        val still = left.indexOfFirst { it.key == key }
        if (still >= 0) { at = still; look = look.coerceAtMost(left[still].versions.lastIndex) } else { at = oldAt.coerceAtMost(left.lastIndex); look = 0 }
        show(null)
    }

    private fun openSheet() {
        val s = shot
        sheet = GalleryFilesSheet(this, s, thumbs, { closeSheet() }, { GalleryBin.share(this, it) }, { f -> GalleryShots.setCover(this, s, f); closeSheet(); reload() }, { toBin(it) }).also { root.addView(it) }
        back.isEnabled = true
    }
    private fun closeSheet() { sheet?.let { root.removeView(it) }; sheet = null; back.isEnabled = against >= 0 }

    /** A still from the video, in full size, beside it in the gallery. */
    private fun saveFrame(ms: Long) {
        val f = file; val taken = shot.takenAt
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                var u: Uri? = null
                try {
                    val r = android.media.MediaMetadataRetriever()
                    val b = try { r.setDataSource(this@GalleryViewActivity, f.uri); r.getFrameAtTime(ms * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST) } finally { r.release() } ?: error("no picture at $ms ms")
                    u = contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), android.content.ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, GalleryShots.frameName(f, ms)); put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg"); put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Safelight")
                        put(MediaStore.MediaColumns.DATE_TAKEN, (if (taken > 0) taken else System.currentTimeMillis()) + ms); put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }) ?: error("insert failed")
                    contentResolver.openOutputStream(u)!!.use { o -> check(b.compress(Bitmap.CompressFormat.JPEG, 95, o)) }
                    contentResolver.update(u, android.content.ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null); true
                } catch (e: Exception) { Log.w(TAG, "frame", e); u?.let { contentResolver.delete(it, null, null) }; false }
            }
            Tr.toast(this@GalleryViewActivity, if (ok) "Picture saved to Pictures/Safelight" else "The picture couldn't be saved", Toast.LENGTH_SHORT).show()
            if (ok) reload()
        }
    }

    companion object {
        private const val TAG = "GalleryView"
        /** The shot's key in [GalleryShots.session]. */
        const val EXTRA_SHOT = "shot"
        /** The opened file before (or without) its shot. */
        private const val ALONE = "alone"
        private const val MID = 4_000_000L
        private const val FULL = 16_500_000L
        /** The last few pictures in screen size. */
        private val mids = LruCache<Uri, Bitmap>(5)

        fun formatOf(f: GalleryFile): String = when (val e = f.name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "JPEG"; "mp4", "mov" -> "MP4"; "" -> f.mime.substringAfter('/').uppercase(); else -> e.uppercase()
        }
    }
}
