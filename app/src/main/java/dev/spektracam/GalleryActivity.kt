package dev.spektracam

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 1.5.213 (Tom picked mockup A): the gallery. One tile per shot, by day; its tags say what is behind it. Hold a tile to
 * choose several. With [EXTRA_BIN]: what is in Android's bin.
 */
class GalleryActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("spektracam", MODE_PRIVATE) }
    private val bin by lazy { intent.getBooleanExtra(EXTRA_BIN, false) }
    private lateinit var mover: GalleryBin
    private lateinit var thumbs: GalleryThumbs
    private var all = listOf<Shot>()
    private var shown = listOf<Shot>()
    private var rows = listOf<Row>()
    private var loaded = false
    private var filter = ALL
    private var folder: String? = null
    private var query = ""
    private val picked = LinkedHashSet<String>()
    private var choosing = false
    private var loadJob: Job? = null

    private lateinit var head: LinearLayout
    private lateinit var chips: FlowLayout
    private lateinit var search: EditText
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private lateinit var allow: TextView
    private lateinit var bar: LinearLayout
    private lateinit var undo: LinearLayout
    private val adapter = Rows()

    private class Row(val day: String?, val count: Int, val shots: List<Shot>)
    private fun dp(v: Float) = Ui.dp(this, v)

    private val back = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { if (choosing) choose(false) else { search.setText(""); showSearch(false) } }
    }
    private val askMedia = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (GalleryShots.seesOthers(this)) reload()
        // Refused before: Android doesn't ask again, only its settings help.
        else if (GalleryShots.permissions().none { shouldShowRequestPermissionRationale(it) })
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")))
    }
    private val watcher by lazy { object : android.database.ContentObserver(android.os.Handler(mainLooper)) { override fun onChange(self: Boolean) = reload(700) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mover = GalleryBin(this)
        thumbs = GalleryThumbs(this, lifecycleScope)
        Themes.apply(this)
        filter = if (bin) ALL else prefs.getString(FILTER, ALL) ?: ALL
        head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16f), dp(6f), dp(4f), 0) }
        chips = FlowLayout(this, dp(6f), dp(6f)).apply { setPadding(0, 0, 0, 0) }
        search = EditText(this).apply {
            hint = "Look, folder or date"; textSize = 15f; setTextColor(Ui.PAPER); setHintTextColor(Ui.MUTED); isSingleLine = true; visibility = View.GONE
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), 0, dp(12f), 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { query = s.toString(); rebuild() }
            })
        }
        list = ListView(this).apply {
            divider = null; selector = android.graphics.drawable.ColorDrawable(0); adapter = this@GalleryActivity.adapter
            scrollBarStyle = View.SCROLLBARS_OUTSIDE_OVERLAY; isFastScrollEnabled = true; clipToPadding = false; setPadding(dp(16f), 0, dp(16f), dp(12f))
        }
        empty = Ui.label(this, "", 15f, Ui.SOFT).apply { gravity = Gravity.CENTER; setPadding(dp(32f), 0, dp(32f), 0) }
        allow = Ui.chip(this, "Allow", true, 46f) { askMedia.launch(GalleryShots.permissions()) }.apply { visibility = View.GONE; minWidth = dp(160f) }
        bar = LinearLayout(this).apply { setBackgroundColor(Ui.CARD); setPadding(dp(8f), dp(6f), dp(8f), dp(6f)) }
        undo = undoBar(this)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58f)))
            addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)).apply { setMargins(dp(16f), 0, dp(16f), dp(8f)) })
            addView(chips, Ui.matchWrap().apply { setMargins(dp(16f), 0, dp(16f), dp(8f)) })
            addView(FrameLayout(context).apply {
                addView(list)
                addView(Ui.vstack(context, 0f).apply { gravity = Gravity.CENTER; addView(empty); addView(allow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(46f)).apply { gravity = Gravity.CENTER; topMargin = dp(16f) }) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
                addView(undo, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50f), Gravity.BOTTOM).apply { setMargins(dp(16f), 0, dp(16f), dp(10f)) })
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(66f)))
        })
        onBackPressedDispatcher.addCallback(this, back)
        buildHead(); buildChips(); buildBar()
    }

    override fun onResume() {
        super.onResume(); reload()
        contentResolver.registerContentObserver(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), true, watcher)
    }
    override fun onPause() { contentResolver.unregisterContentObserver(watcher); super.onPause() }

    private fun reload(after: Long = 0) {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            delay(after)
            val l = withContext(Dispatchers.IO) { GalleryShots.load(this@GalleryActivity, bin) }
            all = l; loaded = true
            picked.retainAll(l.map { it.key }.toSet())
            buildHead(); buildChips(); rebuild(); buildBar()
        }
    }

    // ---------- what is shown ----------

    private fun rebuild() {
        val day = Days(this)
        shown = all.filter { s ->
            when (filter) { RAW -> s.hasRaw; VIDEO -> s.video != null; OTHER -> !s.own && (folder == null || folderOf(s) == folder); else -> true } &&
                (query.isBlank() || GalleryShots.matches(s, query) { day.of(it) })
        }
        rows = shown.groupBy { day.of(it.takenAt) }.flatMap { (d, l) ->
            listOf(Row(d, l.size, emptyList())) + l.chunked(COLS).map { Row(null, 0, it) }
        }.let { r -> if (filter == OTHER && !GalleryShots.seesOthers(this)) emptyList() else r }
        adapter.notifyDataSetChanged()
        val needs = filter == OTHER && !GalleryShots.seesOthers(this)
        empty.visibility = if (rows.isEmpty() && loaded) View.VISIBLE else View.GONE
        empty.text = when {
            needs -> Tr.t("Photos and videos from other apps show here once you allow it.")
            query.isNotBlank() -> "Nothing found"
            bin -> "The bin is empty"
            filter == RAW -> "No shots with a RAW yet"
            filter == VIDEO -> "No videos yet"
            else -> "No photos yet"
        }
        allow.visibility = if (needs && loaded) View.VISIBLE else View.GONE
    }

    private fun folderOf(s: Shot) = s.files.firstOrNull()?.path?.trimEnd('/')?.substringAfterLast('/').orEmpty()

    private fun iconButton(icon: Int, what: String, tint: Int = Ui.PAPER, onClick: (View) -> Unit) = ImageView(this).apply {
        setImageDrawable(getDrawable(icon)!!.mutate().apply { setTint(tint) }); scaleType = ImageView.ScaleType.CENTER; contentDescription = what
        setOnClickListener(onClick); layoutParams = LinearLayout.LayoutParams(dp(48f), dp(48f))
    }

    private fun buildHead() {
        head.removeAllViews()
        fun title(t: String) = head.addView(Ui.label(this, t, 24f, Ui.PAPER).apply { typeface = Fonts.sansSemi; maxLines = 1 }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (choosing) {
            title(if (picked.size == 1) Tr.t("1 chosen") else Tr.t("${picked.size} chosen"))
            val every = picked.size == shown.size
            head.addView(Ui.chip(this, if (every) "Clear" else "Select all", false) { if (every) picked.clear() else picked.addAll(shown.map { it.key }); changed() })
            head.addView(iconButton(R.drawable.ic_close_x, "Stop choosing") { choose(false) })
            return
        }
        if (bin) head.addView(iconButton(R.drawable.ic_back, "Back") { finish() })
        title(if (bin) "Bin" else "Gallery")
        if (!bin) head.addView(iconButton(R.drawable.ic_c_search, "Search") { showSearch(search.visibility != View.VISIBLE) })
        if (all.isNotEmpty()) head.addView(Ui.chip(this, "Choose", false) { choose(true) })
        if (!bin) head.addView(iconButton(R.drawable.ic_g_more, "More") { v ->
            ThemedPopup(this, v).apply {
                menu.add(0, 1, 0, "Bin")
                if (GalleryBin.canAskLess(this@GalleryActivity)) menu.add(0, 2, 1, "Delete without Android asking")
                setOnMenuItemClickListener { m ->
                    when (m.itemId) { 1 -> startActivity(Intent(this@GalleryActivity, GalleryActivity::class.java).putExtra(EXTRA_BIN, true)); 2 -> GalleryBin.askLess(this@GalleryActivity) }
                    true
                }
            }.show()
        })
    }

    private fun showSearch(on: Boolean) {
        search.visibility = if (on) View.VISIBLE else View.GONE
        val im = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        if (on) { search.requestFocus(); im.showSoftInput(search, 0) } else { im.hideSoftInputFromWindow(search.windowToken, 0); if (search.text.isNotEmpty()) search.setText("") }
        back.isEnabled = on || choosing
    }

    private fun buildChips() {
        chips.removeAllViews()
        chips.visibility = if (bin) View.GONE else View.VISIBLE
        for ((id, name) in listOf(ALL to "All", RAW to "RAW kept", VIDEO to "Videos", OTHER to "Other apps")) chips.addView(Ui.chip(this, name, filter == id) {
            filter = id; folder = null; prefs.edit().putString(FILTER, id).apply(); picked.clear(); changed(); buildChips(); rebuild(); list.setSelection(0)
        })
        if (filter == OTHER) {
            val folders = all.filter { !it.own }.groupingBy { folderOf(it) }.eachCount().entries.sortedByDescending { it.value }
            if (folders.size > 1) chips.addView(Ui.chip(this, (folder ?: Tr.t("All folders")) + "  ▾", folder != null) {}.apply {
                setOnClickListener {
                    ThemedPopup(this@GalleryActivity, this).apply {
                        menu.add(0, 0, 0, "All folders")
                        folders.forEachIndexed { i, f -> menu.add(1, i + 1, i + 1, "${f.key}  ${f.value}") }
                        setOnMenuItemClickListener { m -> folder = folders.getOrNull(m.itemId - 1)?.key; buildChips(); rebuild(); list.setSelection(0); true }
                    }.show()
                }
            })
        }
    }

    // ---------- choosing ----------

    private fun choose(on: Boolean, first: Shot? = null) {
        choosing = on; picked.clear(); first?.let { picked += it.key }
        back.isEnabled = on || search.visibility == View.VISIBLE
        changed()
    }
    private fun changed() { buildHead(); buildBar(); adapter.notifyDataSetChanged() }
    private fun chosen() = shown.filter { it.key in picked }

    private fun tap(s: Shot) {
        if (choosing) { if (!picked.remove(s.key)) picked += s.key; changed(); return }
        if (bin) { choose(true, s); return }
        if (s.versions.isEmpty()) { GalleryBin.develop(this, listOf(s)); return }
        GalleryShots.session = shown
        startActivity(Intent(this, GalleryViewActivity::class.java).setData(s.versions[0].uri).putExtra(GalleryViewActivity.EXTRA_SHOT, s.key))
    }

    private fun barButton(icon: Int, name: String, on: Boolean, enabled: Boolean = true, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        val c = if (on) Ui.ACCENT_TEXT else Ui.PAPER
        addView(ImageView(context).apply { setImageDrawable(getDrawable(icon)!!.mutate().apply { setTint(c) }); scaleType = ImageView.ScaleType.FIT_CENTER }, LinearLayout.LayoutParams(dp(24f), dp(24f)))
        addView(Ui.label(context, name, 12f, c).apply { maxLines = 1; gravity = Gravity.CENTER; setPadding(0, dp(3f), 0, 0) })
        alpha = if (enabled) 1f else 0.4f; isSelected = on
        if (enabled) setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
    }

    private fun buildBar() {
        bar.removeAllViews()
        bar.visibility = if (bin && !choosing) View.GONE else View.VISIBLE
        val some = picked.isNotEmpty()
        when {
            bin -> {
                bar.addView(barButton(R.drawable.ic_a_reset, "Put back", false, some) {
                    val f = chosen().flatMap { it.files }
                    mover.move(f, false) { m -> choose(false); if (m.isNotEmpty()) Tr.toast(this, "Back in the gallery", android.widget.Toast.LENGTH_SHORT).show(); reload() }
                })
                bar.addView(barButton(R.drawable.ic_g_bin, "Delete for good", false, some) { deleteForGood(chosen()) })
            }
            choosing -> {
                bar.addView(barButton(R.drawable.ic_g_share, "Share", false, some) { GalleryBin.share(this, chosen().mapNotNull { it.versions.firstOrNull() }) })
                bar.addView(barButton(R.drawable.ic_s_develop, "Develop", false, chosen().any { GalleryBin.developable(it) }) { GalleryBin.develop(this, chosen().filter { GalleryBin.developable(it) }) })
                bar.addView(barButton(R.drawable.ic_g_bin, "Delete", false, some) { toBin(chosen()) })
            }
            else -> {
                bar.addView(barButton(R.drawable.ic_m_photo, "Camera", false) { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)) })
                bar.addView(barButton(R.drawable.ic_view_grid, "Gallery", true) { list.smoothScrollToPosition(0) })
                bar.addView(barButton(R.drawable.ic_s_lab, "Lab", false) { startActivity(Intent(this, DevelopPhotosActivity::class.java)) })
            }
        }
    }

    private fun toBin(shots: List<Shot>) {
        val (waiting, rest) = shots.partition { it.waiting != null }
        if (rest.isEmpty()) { Tr.toast(this, "Photos still to be developed can't be deleted here", android.widget.Toast.LENGTH_SHORT).show(); return }
        mover.move(rest.flatMap { it.files }, true) { m ->
            choose(false); reload()
            if (m.isNotEmpty()) offerUndo(undo, if (waiting.isEmpty()) Tr.t("Moved to the bin") else Tr.t("Moved to the bin, except photos still to be developed")) { mover.move(m, false) { reload() } }
        }
    }

    private fun deleteForGood(shots: List<Shot>) {
        val files = shots.flatMap { it.files }
        TrAlert(this).setTitle("Delete for good?")
            .setMessage(Tr.t("${files.size} files, ${sizeText(files.sumOf { it.size })}. They can't be brought back."))
            .setPositiveButton("Delete") { _, _ -> mover.delete(files) { choose(false); reload() } }.setNegativeButton("Cancel", null).show()
    }

    // ---------- the grid ----------

    private inner class Rows : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(i: Int) = rows[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(i: Int) = if (rows[i].day != null) 0 else 1
        override fun isEnabled(i: Int) = false
        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val r = rows[i]
            if (r.day != null) return ((old as? LinearLayout) ?: LinearLayout(this@GalleryActivity).apply {
                gravity = Gravity.BOTTOM; setPadding(0, dp(14f), 0, dp(10f))
                addView(Ui.label(context, "", 16f, Ui.PAPER).apply { typeface = Fonts.sansSemi }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)); addView(Ui.label(context, "", 13f))
            }).apply {
                (getChildAt(0) as TextView).text = r.day
                (getChildAt(1) as TextView).text = if (r.count == 1) Tr.t("1 shot") else Tr.t("${r.count} shots")
            }
            val w = (parent.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) - dp(32f)
            val size = (w - dp(GAP) * (COLS - 1)) / COLS
            val row = (old as? LinearLayout) ?: LinearLayout(this@GalleryActivity).apply {
                setPadding(0, 0, 0, dp(10f))
                for (k in 0 until COLS) addView(GalleryTile(context), LinearLayout.LayoutParams(size, size + dp(14f)).apply { if (k > 0) marginStart = dp(GAP) })
            }
            for (k in 0 until COLS) (row.getChildAt(k) as GalleryTile).let { t ->
                val s = r.shots.getOrNull(k)
                t.visibility = if (s == null) View.INVISIBLE else View.VISIBLE
                if (s == null) { t.job?.cancel(); t.shot = null; return@let }
                t.bind(s, choosing, s.key in picked, bin)
                thumbs.into(t, s, size)
                t.setOnClickListener { tap(s) }
                t.setOnLongClickListener { if (choosing) tap(s) else choose(true, s); true }
            }
            return row
        }
    }

    /** Day headings in the app's language. */
    class Days(c: Context) {
        private val loc = locale()
        private val today = start(System.currentTimeMillis())
        private val near = SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(loc, "dMMMM"), loc)
        private val far = SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(loc, "dMMMMyyyy"), loc)
        private val year = Calendar.getInstance().get(Calendar.YEAR)
        private val known = HashMap<Long, String>()
        private fun start(t: Long) = Calendar.getInstance().apply { timeInMillis = t; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
        fun of(t: Long): String = start(t).let { d ->
            known.getOrPut(d) {
                when {
                    d == today -> Tr.t("Today")
                    d == start(today - 1) -> Tr.t("Yesterday")
                    Calendar.getInstance().apply { timeInMillis = d }.get(Calendar.YEAR) == year -> near.format(Date(d))
                    else -> far.format(Date(d))
                }
            }
        }
    }

    companion object {
        const val EXTRA_BIN = "bin"
        private const val FILTER = "galleryFilter"
        const val ALL = "all"; const val RAW = "raw"; const val VIDEO = "video"; const val OTHER = "other"
        private const val COLS = 3
        private const val GAP = 6f

        fun locale(): Locale = Locale.forLanguageTag(Tr.lang)
        fun sizeText(b: Long): String = when {
            b >= 1_000_000_000 -> String.format(locale(), "%.1f GB", b / 1e9)
            b >= 10_000_000 -> "${Math.round(b / 1e6)} MB"
            b >= 100_000 -> String.format(locale(), "%.1f MB", b / 1e6)
            else -> "${maxOf(1, b / 1000)} KB"
        }

        /** "Moved to the bin · Undo", for a few seconds. */
        fun undoBar(c: Context) = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE; setPadding(Ui.dp(c, 14f), 0, Ui.dp(c, 4f), 0); elevation = Ui.dp(c, 6f).toFloat()
            background = Ui.rounded(Ui.C3, Ui.dp(c, Ui.R_CARD).toFloat(), Ui.LINE, Ui.dp(c, 1f)); isClickable = true
            addView(Ui.label(c, "", 14f, Ui.PAPER), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.label(c, "Undo", 15f, Ui.ACCENT_TEXT).apply { typeface = Fonts.sansSemi; gravity = Gravity.CENTER; setPadding(Ui.dp(c, 14f), 0, Ui.dp(c, 14f), 0) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        fun offerUndo(bar: LinearLayout, text: String, undo: () -> Unit) {
            (bar.getChildAt(0) as TextView).text = text
            bar.visibility = View.VISIBLE
            (bar.tag as? Runnable)?.let { bar.removeCallbacks(it) }
            val hide = Runnable { bar.visibility = View.GONE }
            bar.tag = hide; bar.postDelayed(hide, 7000)
            bar.getChildAt(1).setOnClickListener { bar.removeCallbacks(hide); bar.visibility = View.GONE; undo() }
        }
    }
}

/** A shot in the grid: its cover, the edges of more pictures behind it, and its tags. */
@SuppressLint("ViewConstructor")
class GalleryTile(c: Context) : View(c) {
    var shot: Shot? = null
    var job: Job? = null
    var picture: Bitmap? = null
        set(v) { field = v; invalidate() }
    private var tags = listOf<Pair<String, Boolean>>()
    private var choosing = false
    private var on = false
    private val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = dp(11f); typeface = Fonts.sansSemi }
    private fun dp(v: Float) = Ui.dp(context, v).toFloat()

    fun bind(s: Shot, choosing: Boolean, on: Boolean, bin: Boolean) {
        if (shot?.key != s.key) picture = null
        shot = s; this.choosing = choosing; this.on = on
        val v = s.video
        tags = listOfNotNull(
            if (bin) s.files.maxOf { it.expires }.takeIf { it > 0 }?.let { e -> maxOf(1, ((e - System.currentTimeMillis()) / 86_400_000L)).let { d -> if (d == 1L) Tr.t("1 day left") else Tr.t("$d days left") } to false } else null,
            v?.let { GalleryShots.clock(it.durationMs) to false },
            if (s.hasRaw) "RAW" to false else null,
            if (s.looks > 1) Tr.t("${s.looks} looks") to false else null,
            if (s.waiting != null) Tr.t("To develop") to true else null)
        contentDescription = (listOf(s.versions.firstOrNull()?.let { GalleryShots.label(it) } ?: Tr.t("Photo")) + tags.map { it.first } + listOfNotNull(Tr.t("chosen").takeIf { on })).joinToString(", ")
        isSelected = on; invalidate()
    }

    override fun onDraw(cv: Canvas) {
        val s = shot ?: return
        val top = dp(8f); val w = width.toFloat(); val h = height.toFloat()
        if (s.versions.size > 1) {
            p.color = Ui.LINE; cv.drawRect(dp(10f), 0f, w - dp(10f), dp(2f), p)
            p.color = Ui.blend(Ui.LINE, Ui.SOFT, 0.6f); cv.drawRect(dp(5f), dp(4f), w - dp(5f), dp(6f), p)
        }
        val r = RectF(0f, top, w, h)
        p.color = Ui.CARD; cv.drawRect(r, p)
        picture?.let { b ->
            val k = minOf(b.width / r.width(), b.height / r.height()); val bw = (r.width() * k).toInt(); val bh = (r.height() * k).toInt()
            val x = (b.width - bw) / 2; val y = (b.height - bh) / 2
            cv.drawBitmap(b, Rect(x, y, x + bw, y + bh), r, p)
        }
        // Tags from the bottom left; on a new line above when they don't fit.
        val pad = dp(5f); val th = dp(18f); var x = dp(4f); var y = h - dp(4f) - th
        for ((t, strong) in tags) {
            val tw = text.measureText(t) + pad * 2
            if (x > dp(4f) && x + tw > w - dp(4f)) { x = dp(4f); y -= th + dp(3f) }
            p.color = if (strong) Ui.ACCENT else 0xD9151515.toInt()
            cv.drawRoundRect(x, y, x + tw, y + th, dp(2f), dp(2f), p)
            text.color = if (strong) Ui.ON else 0xFFF2EDE4.toInt()
            cv.drawText(t, x + pad, y + th - dp(5f), text); x += tw + dp(3f)
        }
        if (choosing) {
            if (on) { p.style = Paint.Style.STROKE; p.strokeWidth = dp(3f); p.color = Ui.ACCENT; cv.drawRect(dp(1.5f), top + dp(1.5f), w - dp(1.5f), h - dp(1.5f), p); p.style = Paint.Style.FILL }
            val cx = w - dp(16f); val cy = top + dp(16f)
            p.color = if (on) Ui.ACCENT else 0x99151515.toInt(); cv.drawCircle(cx, cy, dp(10f), p)
            p.style = Paint.Style.STROKE; p.strokeWidth = dp(1.5f); p.color = if (on) Ui.ON else 0xFFF2EDE4.toInt()
            if (on) { cv.drawLine(cx - dp(4f), cy, cx - dp(1f), cy + dp(3.5f), p); cv.drawLine(cx - dp(1f), cy + dp(3.5f), cx + dp(4.5f), cy - dp(3.5f), p) } else cv.drawCircle(cx, cy, dp(10f), p)
            p.style = Paint.Style.FILL
        }
    }
}

/** Small pictures for the gallery's grid and strip, a few at a time, the latest kept. */
class GalleryThumbs(private val c: Context, private val scope: CoroutineScope) {
    private val io = Dispatchers.IO.limitedParallelism(4)

    fun into(t: GalleryTile, s: Shot, px: Int) {
        t.job?.cancel()
        // A new cover, or a photo that is developed now, has another picture.
        val k = (s.versions.firstOrNull()?.let { "${it.uri}|${it.size}" } ?: s.key) + "|$px"
        cache.get(k)?.let { t.picture = it; return }
        t.job = scope.launch { val b = withContext(io) { GalleryShots.thumb(c, s, px) } ?: return@launch; cache.put(k, b); if (t.shot?.key == s.key) t.picture = b }
    }

    fun into(v: ImageView, f: GalleryFile, px: Int) {
        val k = "${f.uri}|${f.size}|$px"
        cache.get(k)?.let { v.setImageBitmap(it); return }
        scope.launch { val b = withContext(io) { GalleryShots.thumb(c, f, px) } ?: return@launch; cache.put(k, b); v.setImageBitmap(b) }
    }

    companion object {
        private val cache = object : LruCache<String, Bitmap>(48 shl 20) { override fun sizeOf(k: String, b: Bitmap) = b.allocationByteCount }
    }
}
