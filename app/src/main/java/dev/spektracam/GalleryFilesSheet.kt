package dev.spektracam

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** 1.5.213 (mockup A3): every file of a shot, to share, keep or bin one by one. */
@SuppressLint("ViewConstructor")
class GalleryFilesSheet(c: Context, private val shot: Shot, thumbs: GalleryThumbs, private val close: () -> Unit,
                        private val share: (List<GalleryFile>) -> Unit, private val cover: (GalleryFile) -> Unit, private val bin: (List<GalleryFile>) -> Unit) : FrameLayout(c) {
    /** The single frames of a merged photo count as one. */
    private val frames = shot.files.filter { it.kind == GalleryFile.Kind.FRAME }
    private val picked = LinkedHashSet<GalleryFile>()
    private val foot = Ui.vstack(c, 8f)
    private val ticks = HashMap<GalleryFile, TextView>()
    private fun dp(v: Float) = Ui.dp(context, v)

    init {
        setBackgroundColor(0xB3000000.toInt()); setOnClickListener { close() }
        val rows = Ui.vstack(c)
        for (f in shot.versions + frames.take(1)) rows.addView(row(f, thumbs), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(66f)))
        addView(Ui.vstack(c).apply {
            background = Ui.rounded(Ui.CARD, 0f, Ui.LINE, dp(1f)); isClickable = true; setPadding(dp(16f), dp(8f), dp(16f), dp(14f))
            addView(LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(Ui.vstack(c).apply {
                    addView(Ui.label(c, "Files of this shot", 18f, Ui.PAPER).apply { typeface = Fonts.sansSemi })
                    addView(Ui.label(c, countText(shot.files), 13f))
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(ImageView(c).apply { setImageDrawable(c.getDrawable(R.drawable.ic_close_x)!!.mutate().apply { setTint(Ui.PAPER) }); scaleType = ImageView.ScaleType.CENTER; contentDescription = "Close"; setOnClickListener { close() } }, LinearLayout.LayoutParams(dp(48f), dp(48f)))
            }, Ui.matchWrap())
            addView(object : ScrollView(c) {
                // Never so tall that the buttons leave the screen.
                override fun onMeasure(ws: Int, hs: Int) = super.onMeasure(ws, MeasureSpec.makeMeasureSpec((resources.displayMetrics.heightPixels * 0.5f).toInt(), MeasureSpec.AT_MOST))
            }.apply { addView(rows) }, Ui.matchWrap())
            addView(foot, Ui.matchWrap().apply { topMargin = dp(10f) })
        }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        update()
    }

    private fun countText(l: List<GalleryFile>) = (if (l.size == 1) Tr.t("1 file") else Tr.t("${l.size} files")) + ", " + GalleryActivity.sizeText(l.sumOf { it.size })

    private fun row(f: GalleryFile, thumbs: GalleryThumbs) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        val many = f.kind == GalleryFile.Kind.FRAME
        addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Ui.CHIP); if (!many) thumbs.into(this, f, dp(66f)) }, LinearLayout.LayoutParams(dp(44f), dp(54f)).apply { marginEnd = dp(12f) })
        addView(Ui.vstack(context).apply {
            addView(Ui.label(context, GalleryShots.label(f), 15f, Ui.PAPER).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            addView(Ui.label(context, if (many) countText(frames) else GalleryViewActivity.formatOf(f) + ", " + GalleryActivity.sizeText(f.size) + when (f.kind) {
                GalleryFile.Kind.RAW, GalleryFile.Kind.NEGATIVE -> " · " + Tr.t("needed for new looks"); else -> "" }, 12f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (f == shot.versions.firstOrNull() && shot.versions.size > 1) addView(Ui.label(context, "Cover", 12f, Ui.PAPER).apply { setPadding(dp(8f), dp(3f), dp(8f), dp(3f)); background = Ui.rounded(0, dp(3f).toFloat(), Ui.LINE, dp(1f)) })
        addView(TextView(context).apply { gravity = Gravity.CENTER; textSize = 13f; ticks[f] = this }, LinearLayout.LayoutParams(dp(24f), dp(24f)).apply { marginStart = dp(12f); marginEnd = dp(4f) })
        contentDescription = GalleryShots.label(f)
        setOnClickListener { if (!picked.remove(f)) picked += f; update() }
    }

    /** What is ticked, with the small files that belong to it. */
    private fun chosen(): List<GalleryFile> {
        if (picked.containsAll(shot.versions) && (frames.isEmpty() || picked.any { it.kind == GalleryFile.Kind.FRAME })) return shot.files
        return picked.flatMap { f -> if (f.kind == GalleryFile.Kind.FRAME) frames else listOf(f) + GalleryShots.sidesOf(shot, f) }.distinct()
    }

    private fun update() {
        for ((f, t) in ticks) { val on = f in picked; t.text = if (on) "✓" else ""; t.setTextColor(Ui.ON); t.background = Ui.rounded(if (on) Ui.ACCENT else 0, dp(12f).toFloat(), if (on) Ui.ACCENT else Ui.SOFT, dp(1.5f)); t.contentDescription = if (on) "Ticked" else "Not ticked" }
        foot.removeAllViews()
        if (picked.isEmpty()) { foot.addView(Ui.label(context, "Tick files to share them or move them to the bin.", 13f).apply { setPadding(0, dp(6f), 0, dp(6f)) }); return }
        val one = picked.singleOrNull()?.takeIf { it.viewable && it != shot.versions[0] }
        foot.addView(LinearLayout(context).apply {
            addView(Ui.chip(context, "Share", false, 44f) { share(picked.flatMap { if (it.kind == GalleryFile.Kind.FRAME) frames else listOf(it) }) }, LinearLayout.LayoutParams(0, dp(44f), 1f))
            if (one != null) addView(Ui.chip(context, "Use as cover", false, 44f) { cover(one) }, LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginStart = dp(8f) })
        }, Ui.matchWrap())
        if (shot.waiting != null) return
        val all = chosen()
        foot.addView(TextView(context).apply {
            text = Tr.t("Move to the bin: {0}").replace("{0}", countText(all)); gravity = Gravity.CENTER; textSize = 15f; typeface = Fonts.sansSemi; setTextColor(Ui.ON)
            background = Ui.rounded(Ui.ACCENT, dp(Ui.R_CONTROL).toFloat()); setOnClickListener { bin(all) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply { topMargin = dp(8f) })
        if (picked.any { it.kind == GalleryFile.Kind.RAW || it.kind == GalleryFile.Kind.NEGATIVE } && all.size < shot.files.size)
            foot.addView(Ui.label(context, "Without the RAW no new look can be developed from this shot.", 12f).apply { gravity = Gravity.CENTER; setPadding(0, dp(6f), 0, 0) }, Ui.matchWrap())
    }
}
