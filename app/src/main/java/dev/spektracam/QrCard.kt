package dev.spektracam

import android.annotation.SuppressLint
import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 1.5.155 (Tom: "the qr code interface is very crude", no way to open or copy the link, the prompt belongs at the bottom of
 * the viewfinder): what a QR code holds, on one card at the bottom of the viewfinder. The site (or name, number…) and
 * what can be done with it are there at once; a tap on the text unfolds everything the code says. Nothing opens by itself.
 */
@SuppressLint("ViewConstructor")
class QrCard(
    c: Context, val code: QrCodes.Code,
    private val onAct: (QrCodes.Act) -> Boolean, private val onClose: () -> Unit,
) : LinearLayout(c) {
    /** The whole text is unfolded: the card stays until it is closed. */
    var unfolded = false
        private set
    private val full: View
    private val more: TextView

    init {
        orientation = VERTICAL
        isClickable = true  // taps beside the buttons don't reach the picture (focus, gestures)
        elevation = dp(6f).toFloat()
        background = Ui.rounded((Ui.CARD and 0xFFFFFF) or 0xF5000000.toInt(), dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
        setPadding(dp(14f), dp(4f), dp(12f), dp(12f))

        val several = code.links.size > 1
        // Nothing to unfold when the first line says it all.
        val hasMore = several || code.details().substringAfter("tel:") != code.title
        val head = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(ImageView(c).apply {
            setImageDrawable(c.getDrawable(R.drawable.ic_qr)?.mutate()?.apply { setTint(Ui.ACCENT) })
        }, LayoutParams(dp(24f), dp(24f)).apply { marginEnd = dp(12f) })
        val words = LinearLayout(c).apply { orientation = VERTICAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(52f) }
        words.addView(line(if (several) Tr.t("{0} links").replace("{0}", "${code.links.size}") else code.title, 16f, Ui.PAPER, code.links.size == 1).apply { typeface = Fonts.sansSemi })
        words.addView(LinearLayout(c).apply {
            addView(line(Tr.t(code.label), 12.5f, Ui.SOFT, false), LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            more = line("", 12.5f, Ui.ACCENT, false)
            if (hasMore) addView(more, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        })
        if (hasMore) words.setOnClickListener { unfold(!unfolded) }
        head.addView(words, LayoutParams(0, WRAP_CONTENT, 1f))
        head.addView(ImageView(c).apply {
            setImageDrawable(c.getDrawable(R.drawable.ic_close_x)?.mutate()?.apply { setTint(Ui.SOFT) })
            scaleType = ImageView.ScaleType.CENTER_INSIDE; setPadding(dp(13f), dp(13f), dp(13f), dp(13f))
            contentDescription = Tr.t("Close"); setOnClickListener { onClose() }
        }, LayoutParams(dp(48f), dp(48f)).apply { marginEnd = -dp(8f) })
        addView(head)

        full = MaxScroll(c, dp(132f)).apply {
            addView(TextView(c).apply { text = code.details(); textSize = 13f; setTextColor(Ui.SOFT); setTextIsSelectable(true); setPadding(0, 0, 0, dp(10f)) })
            visibility = View.GONE
        }
        addView(full, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Several links: a line for each, with its own buttons.
        if (several) for (l in code.links) addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(line(QrCodes.site(l), 14f, Ui.PAPER, true), LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) })
            addView(button(QrCodes.Act("Copy", l, false), false), LayoutParams(WRAP_CONTENT, dp(40f)).apply { marginEnd = dp(6f) })
            addView(button(QrCodes.Act("Open", l, true), true), LayoutParams(WRAP_CONTENT, dp(40f)))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8f) })
        val acts = code.acts
        if (acts.isNotEmpty()) addView(LinearLayout(c).apply {
            for ((i, a) in acts.withIndex()) addView(button(a, a.open), LayoutParams(0, dp(44f), 1f).apply { if (i < acts.lastIndex) marginEnd = dp(8f) })
        })
        unfold(false)
    }

    private fun unfold(on: Boolean) {
        unfolded = on
        full.visibility = if (on) View.VISIBLE else View.GONE
        more.text = "  ·  " + Tr.t(if (on) "Show less" else "Show all")
    }

    /** [siteName]: a web address, cut at its start when too long, so the part that says whose site it is stays. */
    private fun line(s: String, size: Float, color: Int, siteName: Boolean) = TextView(context).apply {
        text = s; textSize = size; setTextColor(color); setSingleLine()
        ellipsize = if (siteName) TextUtils.TruncateAt.START else TextUtils.TruncateAt.END
    }

    private fun button(a: QrCodes.Act, main: Boolean) = Ui.chip(context, Tr.t(a.label), main, 44f) {}.apply {
        textSize = 14f; isSelected = false
        setOnClickListener {
            if (!onAct(a) || a.open) return@setOnClickListener
            text = Tr.t("Copied") + " ✓"
            postDelayed({ text = Tr.t(a.label) }, 1500)
        }
    }

    private fun dp(v: Float) = Ui.dp(context, v)

    /** Scrolls once its text is higher than [max] px. */
    private class MaxScroll(c: Context, private val max: Int) : android.widget.ScrollView(c) {
        override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST))
    }
}
