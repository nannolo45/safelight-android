package dev.spektracam

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 1.5.101 (Tom: develop older photos again with another look; picked mockup C, plus white balance and exposure):
 * the Develop page's Photos side. A grid of the RAW photos Safelight kept (newest first); tick one or many, pick a
 * look, white balance and exposure, and Develop saves a new JPEG for each next to the original. Tapping a photo shows
 * it big: as shot on the left, the new development on the right (drag the divider). Videos → [DevelopActivity].
 */
class DevelopPhotosActivity : ComponentActivity() {

    private class Choice(val name: String, val recipe: Recipe)

    private val prefs by lazy { getSharedPreferences("spektracam", MODE_PRIVATE) }
    private val store by lazy { Store(this) }
    private lateinit var split: SplitView
    private lateinit var info: TextView
    private lateinit var progress: ProgressBar
    private lateinit var lookRow: TextView
    private lateinit var lookList: LinearLayout
    private lateinit var wbRow: TextView
    private lateinit var wbList: LinearLayout
    private lateinit var kelvinBox: LinearLayout
    private lateinit var grid: LinearLayout
    private lateinit var devBtn: TextView
    private lateinit var allBtn: TextView

    private var items = listOf<PhotoRedevelop.Item>()
    private var choices = listOf<Choice>()
    private var choice = 0
    private var wbIndex = 0
    private var kelvin = 5500
    private var evThirds = 0
    /** 1.5.191: as bright as the original photo ([PhotoRedevelop.matchEv]); [evThirds] comes on top. */
    private var match = true
    private lateinit var matchRow: Switch
    /** The matched exposures found so far (null = no match), for the photo, look and white balance they belong to. */
    private val matches = java.util.concurrent.ConcurrentHashMap<Triple<PhotoRedevelop.Item, Recipe, PhotoRedevelop.Wb>, java.util.Optional<Float>>()
    private var current: PhotoRedevelop.Item? = null
    private val picked = LinkedHashSet<PhotoRedevelop.Item>()
    private val done = HashSet<PhotoRedevelop.Item>()
    private var shown = PAGE
    private val thumbs = HashMap<android.net.Uri, Bitmap?>()

    /** The DNG of the photo shown big (kept while it stays shown). */
    private var currentDng: Pair<PhotoRedevelop.Item, DngReader.Dng>? = null
    private var previewJob: Job? = null
    private var batch: Job? = null

    private fun dp(v: Float) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Themes.apply(this)
        MainActivity.applyProcessingPrefs(prefs)
        val lib = store.loadLibrary()
        choices = listOf(Choice(Tr.t("Shoot screen's look") + (lib.active?.name?.let { " ($it)" } ?: ""), lib.working)) +
            lib.looks.map { Choice(it.name, it.recipe) } + LookLibrary.FILM_LOOKS.mapNotNull { f -> lib.byId(f.id)?.let { Choice(it.name, it.recipe) } }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.INK)
            setPadding(dp(16f), dp(8f), dp(16f), dp(12f))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(Ui.label(this, "Develop", 20f, Ui.PAPER), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // 1.5.188: the grain zoom, when it is switched on.
        if (GrainZoomActivity.on(this)) header.addView(Ui.chip(this, "Grain", false, 36f) {
            current?.jpeg?.let { GrainZoomActivity.open(this, it) } ?: Tr.toast(this, "This photo has no saved picture", android.widget.Toast.LENGTH_SHORT).show()
        }.apply { contentDescription = Tr.t("Zoom into the grain") }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36f)).apply { marginEnd = dp(4f) })
        header.addView(TextView(this).apply {
            text = "✕"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER)
            contentDescription = Tr.t("Close")
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(44f), dp(44f)))
        root.addView(header)
        root.addView(Ui.segmented(this, listOf("Photos", "Videos"), 0) {
            if (it == 1) { startActivity(Intent(this, DevelopActivity::class.java)); overridePendingTransition(0, 0); finish() }
        }, Ui.matchWrap().apply { bottomMargin = dp(8f) })

        split = SplitView(this).apply { setMessage("Pick a RAW photo below") }
        root.addView(split, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f))
        info = Ui.label(this, "", 12f, Ui.SOFT).apply { typeface = Ui.mono; setPadding(0, dp(6f), 0, dp(4f)) }
        root.addView(info)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE; max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Ui.LINE)
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
        }
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8f)).apply { bottomMargin = dp(4f) })

        val col = Ui.vstack(this)
        lookRow = dropRow("Look") { toggle(lookList) }
        col.addView(lookRow, rowLp())
        lookList = Ui.vstack(this).apply { visibility = View.GONE }
        col.addView(lookList, Ui.matchWrap())
        wbRow = dropRow("White balance") { toggle(wbList) }
        col.addView(wbRow, rowLp())
        wbList = Ui.vstack(this).apply { visibility = View.GONE }
        col.addView(wbList, Ui.matchWrap())
        kelvinBox = Ui.vstack(this)
        col.addView(kelvinBox, Ui.matchWrap())
        col.addView(Ui.slider(this, "Exposure", -6, 6, 0, 0, fmt = { Look.evLabel(it / 3f) }, step = 1, onDone = { refreshPreview() }) { evThirds = it },
            Ui.matchWrap().apply { topMargin = dp(2f); bottomMargin = dp(6f) })
        match = prefs.getBoolean("developMatch", true)
        matchRow = Switch(this).apply {
            text = Tr.t("As bright as the original photo"); setTextColor(Ui.PAPER); textSize = 14f; isChecked = match
            val st = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = android.content.res.ColorStateList(st, intArrayOf(Ui.ACCENT, Ui.SOFT))
            trackTintList = android.content.res.ColorStateList(st, intArrayOf((Ui.ACCENT and 0x00FFFFFF) or 0x88000000.toInt(), Ui.C3))
            setOnCheckedChangeListener { _, on -> match = on; prefs.edit().putBoolean("developMatch", on).apply(); refreshPreview() }
        }
        col.addView(matchRow, rowLp())

        val gridHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        gridHead.addView(Ui.caps(this, "RAW photos · tick to develop several"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        allBtn = Ui.label(this, "Select all", 13f, Ui.SOFT).apply {
            gravity = Gravity.CENTER; setPadding(dp(8f), 0, 0, 0)
            setOnClickListener {
                if (batch != null) return@setOnClickListener
                if (picked.size >= items.size) picked.clear() else picked.addAll(items)
                buildGrid(); updateButtons()
            }
        }
        gridHead.addView(allBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40f)))
        col.addView(gridHead, Ui.matchWrap())
        grid = Ui.vstack(this, 4f)
        col.addView(grid, Ui.matchWrap())
        root.addView(ScrollView(this).apply { addView(col) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        devBtn = TextView(this).apply {
            gravity = Gravity.CENTER; textSize = 15f; typeface = Fonts.sansSemi; setTextColor(Ui.ON)
            background = Ui.rounded(Ui.ACCENT, dp(Ui.R_CONTROL).toFloat())
            setOnClickListener { if (batch != null) stopBatch() else startBatch() }
        }
        root.addView(devBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply { topMargin = dp(8f) })
        setContentView(root)

        buildLookList(""); buildWbList(); updateRows()
        loadItems()
    }

    override fun onDestroy() { batch?.cancel(); previewJob?.cancel(); super.onDestroy() }

    private fun rowLp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)).apply { bottomMargin = dp(6f) }

    /** 1.5.89 pattern: one row with the current choice and ▾; tap opens the list under it. */
    private fun dropRow(name: String, onClick: () -> Unit) = TextView(this).apply {
        textSize = 15f; setTextColor(Ui.PAPER); gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12f), 0, dp(12f), 0)
        background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
        tag = name
        setOnClickListener { onClick() }
    }

    private fun toggle(list: LinearLayout) {
        val open = list.visibility != View.VISIBLE
        lookList.visibility = View.GONE; wbList.visibility = View.GONE
        if (open) list.visibility = View.VISIBLE
    }

    private fun updateRows() {
        lookRow.text = Tr.t("Look") + "   " + choices[choice].name + "  ▾"
        val (wbName, wb) = PhotoRedevelop.WB_CHOICES[wbIndex]
        // As shot shows the Kelvin of the DNG's own light; Auto is measured when developing.
        val k = when (wb.mode) {
            PhotoRedevelop.Wb.KELVIN -> if (wbName == "Custom") kelvin else wb.kelvin
            PhotoRedevelop.Wb.AS_SHOT -> currentDng?.second?.let { d -> d.kelvinOf(d.neutral).takeIf { !it.isNaN() }?.toInt() }
            else -> null
        }
        wbRow.text = Tr.t("White balance") + "   " + Tr.t(wbName) + (k?.let { "  ${(it / 50) * 50} K" } ?: "") + "  ▾"
        kelvinBox.removeAllViews()
        if (wbName == "Custom") kelvinBox.addView(Ui.slider(this, "Kelvin", 2500, 10000, kelvin, 5500, fmt = { "$it K" }, step = 100,
            onDone = { refreshPreview() }) { kelvin = it; wbRow.text = Tr.t("White balance") + "   " + Tr.t("Custom") + "  $it K  ▾" }, Ui.matchWrap().apply { bottomMargin = dp(4f) })
    }

    private fun buildLookList(q: String) {
        lookList.removeAllViews()
        lookList.addView(EditText(this).apply {
            setSingleLine(); hint = Tr.t("Search looks"); textSize = 16f; setText(q); setSelection(q.length)
            setTextColor(Ui.PAPER); setHintTextColor(Ui.MUTED)
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), 0, dp(12f), 0)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) {
                    val t = e?.toString().orEmpty().lowercase()
                    for (i in 1 until lookList.childCount) (lookList.getChildAt(i) as? ScrollView)?.let { sv ->
                        val inner = sv.getChildAt(0) as LinearLayout
                        for (j in 0 until inner.childCount) inner.getChildAt(j).let { it.visibility = if (t.isEmpty() || (it.tag as? String)?.lowercase()?.contains(t) == true) View.VISIBLE else View.GONE }
                    }
                }
            })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)).apply { bottomMargin = dp(4f) })
        val inner = Ui.vstack(this, 4f)
        choices.forEachIndexed { i, c ->
            inner.addView(Ui.chip(this, c.name, i == choice) {
                choice = i; lookList.visibility = View.GONE; updateRows(); restyle(inner, i); refreshPreview()
            }.apply { tag = c.name; gravity = Gravity.CENTER_VERTICAL or Gravity.START; setPadding(dp(12f), 0, dp(12f), 0) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)))
        }
        lookList.addView(ScrollView(this).apply { addView(inner) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240f)).apply { bottomMargin = dp(6f) })
    }

    private fun restyle(inner: LinearLayout, sel: Int) {
        for (j in 0 until inner.childCount) inner.getChildAt(j).background =
            Ui.rounded(if (j == sel) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (j == sel) Ui.ACCENT else Ui.LINE, dp(1f))
    }

    private fun buildWbList() {
        wbList.removeAllViews()
        PhotoRedevelop.WB_CHOICES.forEachIndexed { i, (name, wb) ->
            val k = if (wb.mode == PhotoRedevelop.Wb.KELVIN && name != "Custom") "  ${wb.kelvin} K" else ""
            wbList.addView(Ui.chip(this, Tr.t(name) + k, i == wbIndex) {
                wbIndex = i; wbList.visibility = View.GONE; buildWbList(); updateRows(); refreshPreview()
            }.apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START; setPadding(dp(12f), 0, dp(12f), 0) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)).apply { bottomMargin = dp(4f) })
        }
    }

    private fun wb(): PhotoRedevelop.Wb {
        val (name, w) = PhotoRedevelop.WB_CHOICES[wbIndex]
        return if (name == "Custom") w.copy(kelvin = kelvin) else w
    }

    private fun wbName(): String = PhotoRedevelop.WB_CHOICES[wbIndex].first.let { if (it == "Custom") "$kelvin K" else it }

    // ---------- photos ----------

    private fun loadItems() {
        lifecycleScope.launch {
            items = withContext(Dispatchers.IO) { PhotoRedevelop.list(this@DevelopPhotosActivity) }
            if (items.isEmpty()) {
                split.setMessage("No RAW photos yet")
                info.text = Tr.t("Turn on Settings › Photo › Files › DNG + XMP; photos taken with it can be developed again here.")
            } else {
                picked.add(items[0])
                show(items[0])
            }
            buildGrid(); updateButtons()
        }
    }

    private fun buildGrid() {
        grid.removeAllViews()
        val cols = 4
        val list = items.take(shown)
        val size = (resources.displayMetrics.widthPixels - dp(32f) - dp(4f) * (cols - 1)) / cols
        for (r in list.indices step cols) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until cols) {
                val it = list.getOrNull(r + c)
                val lp = LinearLayout.LayoutParams(0, size, 1f).apply { if (c > 0) marginStart = dp(4f) }
                row.addView(if (it == null) View(this) else tile(it), lp)
            }
            grid.addView(row, Ui.matchWrap())
        }
        allBtn.text = Tr.t(if (items.isNotEmpty() && picked.size >= items.size) "Clear" else "Select all")
        if (items.size > shown) grid.addView(Ui.chip(this, Tr.t("Show more") + " (${items.size - shown})", false) { shown += PAGE; buildGrid() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)).apply { topMargin = dp(4f) })
    }

    private fun tile(item: PhotoRedevelop.Item): View {
        val f = FrameLayout(this)
        val isCur = item == current
        f.background = Ui.rounded(Ui.CHIP, dp(3f).toFloat(), if (isCur) Ui.ACCENT else Ui.LINE, dp(if (isCur) 2f else 1f))
        f.setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        f.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val tagView = TextView(this).apply { textSize = 9f; setTextColor(Ui.PAPER); setBackgroundColor(0xBF0E0D0C.toInt()); setPadding(dp(3f), 0, dp(3f), 0); maxLines = 1 }
        f.addView(tagView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
        if (item in done) f.addView(TextView(this).apply { text = Tr.t("new"); textSize = 9f; setTextColor(Ui.ON); setBackgroundColor(Ui.ACCENT); setPadding(dp(3f), 0, dp(3f), 0) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
        val on = item in picked
        val tick = TextView(this).apply {
            text = if (on) "✓" else ""; textSize = 12f; gravity = Gravity.CENTER; setTextColor(Ui.ON)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(if (on) Ui.ACCENT else 0x660E0D0C); setStroke(dp(1.5f), if (on) Ui.ACCENT else Ui.PAPER)
            }
            contentDescription = Tr.t(if (on) "Untick" else "Tick")
            setOnClickListener {
                if (batch != null) return@setOnClickListener
                if (!picked.remove(item)) picked.add(item)
                buildGrid(); updateButtons()
            }
        }
        // A 44 dp touch area around the 22 dp circle.
        f.addView(FrameLayout(this).apply {
            addView(tick, FrameLayout.LayoutParams(dp(22f), dp(22f), Gravity.TOP or Gravity.END).apply { topMargin = dp(3f); marginEnd = dp(3f) })
            setOnClickListener { tick.performClick() }
        }, FrameLayout.LayoutParams(dp(44f), dp(44f), Gravity.TOP or Gravity.END))
        f.contentDescription = item.name
        f.setOnClickListener { if (current != item) show(item) }
        // Thumbnail (the photo saved at capture) and the look it was shot with, off the main thread.
        val key = item.dng
        if (thumbs.containsKey(key)) img.setImageBitmap(thumbs[key]) else lifecycleScope.launch {
            val bm = withContext(Dispatchers.IO) {
                item.jpeg?.let { u -> try { contentResolver.loadThumbnail(u, Size(240, 240), null) } catch (e: Exception) { null } }
            }
            thumbs[key] = bm
            img.setImageBitmap(bm)
        }
        item.shotLook?.let { tagView.text = it } ?: run {
            tagView.text = item.stamp.takeLast(6).let { "${it.take(2)}:${it.substring(2, 4)}" }
            lifecycleScope.launch {
                val n = withContext(Dispatchers.IO) { PhotoRedevelop.shotLook(this@DevelopPhotosActivity, item) }
                if (n != null) tagView.text = n
            }
        }
        return f
    }

    private fun updateButtons() {
        if (batch != null) return
        val n = picked.size
        devBtn.text = when (n) { 0 -> Tr.t("Develop"); 1 -> Tr.t("Develop 1 photo"); else -> Tr.t("Develop {0} photos").replace("{0}", n.toString()) }
        devBtn.alpha = if (n > 0) 1f else 0.5f
    }

    /** Shows [item] big: as shot (its saved photo) against the new development. */
    private fun show(item: PhotoRedevelop.Item) {
        current = item
        if (currentDng?.first != item) currentDng = null
        split.before = null; split.after = null; split.setMessage("Reading the RAW…")
        buildGrid()
        info.text = Tr.t("Reading the RAW…")
        lifecycleScope.launch {
            val before = withContext(Dispatchers.IO) { item.jpeg?.let { u -> decodeScaled(u, 1600) } }
            if (current == item) split.before = before
        }
        refreshPreview()
    }

    private fun decodeScaled(u: android.net.Uri, max: Int): Bitmap? = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, o) }
        var s = 1
        while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= max) s *= 2
        contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s }) }
    } catch (e: Exception) { null }

    /** The exposure that matches the original's brightness, or null (off, no original, or no match). Remembered. */
    private suspend fun matched(item: PhotoRedevelop.Item, dng: DngReader.Dng, r: Recipe, wb: PhotoRedevelop.Wb): Float? {
        if (!match) return null
        val key = Triple(item, r, wb)
        matches[key]?.let { return it.orElse(null) }
        val ev = PhotoRedevelop.matchEv(this, item, dng, r, wb)
        matches[key] = java.util.Optional.ofNullable(ev)
        return ev
    }

    /** A quick development (RAW binned to half size) of the photo shown big, with the current settings. */
    private fun refreshPreview() {
        val item = current ?: return
        val ch = choices.getOrNull(choice) ?: return
        val wb = wb(); val ev = evThirds
        previewJob?.cancel()
        previewJob = lifecycleScope.launch {
            delay(120)
            try {
                val dng = currentDng?.takeIf { it.first == item }?.second ?: withContext(Dispatchers.IO) { PhotoRedevelop.readDng(this@DevelopPhotosActivity, item) }
                    .also { currentDng = item to it }
                if (!isActive) return@launch
                info.text = describe(item, dng)
                updateRows()
                val m = withContext(Dispatchers.Default) { matched(item, dng, ch.recipe, wb) }
                if (!isActive) return@launch
                if (match) info.text = describe(item, dng) + " · " + (m?.let { Tr.t("matched") + " ${Look.evLabel(it)}" } ?: Tr.t("no match"))
                val bm = withContext(Dispatchers.Default) {
                    PhotoRedevelop.develop(this@DevelopPhotosActivity, dng, ch.recipe, ev / 3f + (m ?: 0f), wb, 2, PhotoRedevelop.ratioOf(item),
                        false, prefs.getInt("bloomSize", 1).coerceIn(0, 2), prefs.getInt("mistSize", 1).coerceIn(0, 2), false)
                }
                if (isActive && current == item) split.after = bm
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: DngReader.Unsupported) { split.setMessage(e.message ?: "Can't read this DNG"); info.text = item.name
            } catch (e: Throwable) {
                Log.w(TAG, "preview", e)
                split.setMessage("Can't develop this DNG"); info.text = item.name
            }
        }
    }

    private fun describe(item: PhotoRedevelop.Item, d: DngReader.Dng): String {
        val parts = ArrayList<String>()
        parts += SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(item.takenAt))
        d.iso?.let { parts += "ISO $it" }
        d.exposureNs?.let { parts += Creative.shutterLabel(it) }
        item.shotLook?.let { parts += Tr.t("shot with") + " $it" }
        return parts.joinToString(" · ")
    }

    // ---------- develop ----------

    private fun startBatch() {
        val list = items.filter { it in picked }
        if (list.isEmpty()) { Tr.toast(this, "Tick a photo first", android.widget.Toast.LENGTH_SHORT).show(); return }
        val ch = choices.getOrNull(choice) ?: return
        val wb = wb(); val wbName = wbName(); val ev = evThirds
        val p3 = prefs.getString("colorSpace", "srgb") == "p3"
        val quality = prefs.getInt("jpegQuality", 95)
        val crystal = store.crystalGrain(ch.recipe)
        // The shoot screen's look is saved under its own name.
        val lookName = if (choice == 0) store.loadLibrary().active?.name ?: "Look" else ch.name
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        devBtn.text = Tr.t("Stop")
        progress.visibility = View.VISIBLE; progress.isIndeterminate = false; progress.progress = 0
        var failed = 0
        batch = lifecycleScope.launch {
            for ((i, item) in list.withIndex()) {
                if (!isActive) break
                info.text = Tr.t("Developing {0} of {1}").replace("{0}", "${i + 1}").replace("{1}", "${list.size}") + " · ${item.name}"
                progress.progress = (1000 * i / list.size)
                try {
                    withContext(Dispatchers.Default) {
                        val dng = currentDng?.takeIf { it.first == item }?.second ?: PhotoRedevelop.readDng(this@DevelopPhotosActivity, item)
                        val m = matched(item, dng, ch.recipe, wb)
                        val bm = PhotoRedevelop.develop(this@DevelopPhotosActivity, dng, ch.recipe, ev / 3f + (m ?: 0f), wb, 1, PhotoRedevelop.ratioOf(item), p3,
                            prefs.getInt("bloomSize", 1).coerceIn(0, 2), prefs.getInt("mistSize", 1).coerceIn(0, 2), crystal) { f ->
                            runOnUiThread { progress.progress = (1000 * (i + f) / list.size).toInt() }
                        }
                        try { PhotoRedevelop.save(this@DevelopPhotosActivity, item, dng, bm, lookName, ch.recipe, wbName, ev, quality, m) } finally { bm.recycle() }
                    }
                    done += item
                    buildGrid()
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Throwable) {
                    failed++
                    Log.w(TAG, "develop ${item.name}", e)
                }
            }
            progress.progress = 1000
        }
        batch!!.invokeOnCompletion { cause ->
            runOnUiThread {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                progress.visibility = View.GONE
                batch = null
                val n = list.count { it in done }
                info.text = (if (cause != null) Tr.t("Stopped") + " · " else "") +
                    (if (n == 1) Tr.t("1 photo saved to Pictures/Safelight") else Tr.t("{0} photos saved to Pictures/Safelight").replace("{0}", "$n")) +
                    (if (failed > 0) " · " + Tr.t("{0} failed").replace("{0}", "$failed") else "")
                updateButtons()
            }
        }
    }

    private fun stopBatch() { batch?.cancel() }

    companion object {
        private const val TAG = "DevelopPhotos"
        /** Photos in the grid before "Show more". */
        const val PAGE = 60
    }
}
