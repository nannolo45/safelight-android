package dev.spektracam

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/**
 * 1.5.69 (Tom, 14 Dec: "a proper set up intro with screenshots and minimal animations when needed").
 *
 * Shown once before the shoot screen ([needed]) and again from Settings › App › "Show the intro again". Seven pages:
 * welcome + language, camera and microphone access, the shoot screen, gestures, looks and the Lab, exposure and
 * creative modes, and a few first choices (RAW files, theme). The pictures are Tom's own screenshots of the app
 * (assets/intro, status bar and gesture bar cropped off; 1.5.70: Tom's own photos inside them replaced by Kodak test images). Animation is kept to what explains something: a ring that
 * walks over the shoot-screen controls, a finger dot that draws each swipe, and a slow cross-fade between two screens.
 * Every page can be skipped; nothing here is the only place a setting lives (all of it is also in Settings).
 */
class IntroActivity : ComponentActivity() {

    private val prefs by lazy { getSharedPreferences("spektracam", MODE_PRIVATE) }
    private val store by lazy { Store(this) }
    private fun dp(v: Float) = Ui.dp(this, v)

    private var page = 0
    private lateinit var pageHost: FrameLayout
    private lateinit var dots: LinearLayout
    private lateinit var backBtn: TextView
    private lateinit var nextBtn: TextView
    private var refreshAccess: (() -> Unit)? = null

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) prefs.edit().putBoolean("introCamAsked", true).apply()
        refreshAccess?.invoke()
    }
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) prefs.edit().putBoolean("introMicAsked", true).apply()
        refreshAccess?.invoke()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Themes.apply(this)
        page = (savedInstanceState?.getInt("page") ?: intent.getIntExtra(EXTRA_PAGE, 0)).coerceIn(0, PAGES - 1)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.INK) }
        // Top: progress marks and Skip.
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20f), dp(14f), dp(8f), dp(4f)) }
        dots = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(dots, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(TextView(this).apply {
            text = "Skip"; textSize = 14f; setTextColor(Ui.SOFT); typeface = Fonts.sansMedium
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            setOnClickListener { finishIntro() }
        })
        root.addView(top)

        pageHost = FrameLayout(this)
        root.addView(pageHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Bottom: Back (plain) and Next (the one solid accent action).
        val bottom = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20f), dp(8f), dp(20f), dp(18f)) }
        backBtn = TextView(this).apply {
            text = "Back"; textSize = 15f; setTextColor(Ui.SOFT); typeface = Fonts.sansMedium; gravity = Gravity.CENTER
            setPadding(dp(6f), 0, dp(18f), 0)
            setOnClickListener { go(page - 1) }
        }
        bottom.addView(backBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48f)))
        bottom.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        nextBtn = TextView(this).apply {
            textSize = 15f; setTextColor(Ui.ON); typeface = Fonts.sansSemi; gravity = Gravity.CENTER
            setPadding(dp(26f), 0, dp(26f), 0)
            background = Ui.rounded(Ui.ACCENT, dp(Ui.R_CONTROL).toFloat())
            setOnClickListener { if (page == PAGES - 1) finishIntro() else go(page + 1) }
        }
        bottom.addView(nextBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48f)))
        root.addView(bottom)
        setContentView(root)

        // Swipe sideways anywhere to turn the page.
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null || Math.abs(vx) < Math.abs(vy) * 1.5f || Math.abs(e2.x - e1.x) < dp(60f)) return false
                if (vx < 0 && page < PAGES - 1) go(page + 1) else if (vx > 0 && page > 0) go(page - 1)
                return true
            }
        })
        swipe = gd
        show(page, 0)
    }

    private var swipe: GestureDetector? = null
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        swipe?.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putInt("page", page) }

    override fun onResume() {
        super.onResume()
        // Back from the phone's app settings: the camera may be allowed now.
        refreshAccess?.invoke()
    }

    @Deprecated("Back steps through the pages")
    override fun onBackPressed() { if (page > 0) go(page - 1) else { @Suppress("DEPRECATION") super.onBackPressed() } }

    private fun go(p: Int) {
        if (p < 0 || p >= PAGES || p == page) return
        val dir = if (p > page) 1 else -1
        page = p
        show(p, dir)
    }

    /** Builds page [p]; [dir] = slide in from the right (1), left (-1) or not at all (0). */
    private fun show(p: Int, dir: Int) {
        val old = (0 until pageHost.childCount).map { pageHost.getChildAt(it) }
        val v = build(p)
        pageHost.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (dir != 0 && ValueAnimator.areAnimatorsEnabled()) {
            v.alpha = 0f; v.translationX = dir * dp(36f).toFloat()
            v.animate().alpha(1f).translationX(0f).setDuration(220).setInterpolator(DecelerateInterpolator()).start()
            for (o in old) o.animate().alpha(0f).translationX(-dir * dp(36f).toFloat()).setDuration(160)
                .withEndAction { pageHost.removeView(o); stopAnimations(o) }.start()
        } else for (o in old) { pageHost.removeView(o); stopAnimations(o) }
        dots.removeAllViews()
        for (i in 0 until PAGES) dots.addView(View(this).apply {
            background = Ui.rounded(if (i == p) Ui.ACCENT else Ui.LINE, dp(2f).toFloat())
        }, LinearLayout.LayoutParams(dp(if (i == p) 22f else 10f), dp(4f)).apply { marginEnd = dp(5f) })
        backBtn.visibility = if (p == 0) View.INVISIBLE else View.VISIBLE
        nextBtn.text = when (p) { 0 -> "Set up"; PAGES - 1 -> "Start shooting"; else -> "Next" }
    }

    private fun stopAnimations(v: View) {
        if (v is ShotView) v.stop()
        if (v is ViewGroup) for (i in 0 until v.childCount) stopAnimations(v.getChildAt(i))
    }

    private fun finishIntro() {
        prefs.edit().putInt(PREF, VERSION).putBoolean("tutorial08", true).apply()
        // The shoot screen (or Settings) is underneath; it asks for the camera itself if it still isn't allowed.
        finish()
    }

    // ---------------------------------------------------------------- pages

    private fun build(p: Int): View = when (p) {
        0 -> welcome()
        1 -> access()
        2 -> cameras()
        3 -> shootScreen()
        4 -> gestures()
        5 -> filmStrip()
        6 -> looks()
        7 -> exposure()
        else -> choices()
    }

    /** A page with a title, a line of text, an optional picture that takes the free height, and rows under it. */
    private fun pageOf(title: String, body: String, picture: View?, vararg rows: View): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22f), dp(8f), dp(22f), 0) }
        col.addView(TextView(this).apply { text = title; textSize = 24f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi })
        col.addView(TextView(this).apply {
            text = body; textSize = 14.5f; setTextColor(Ui.SOFT); setLineSpacing(0f, 1.15f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f); bottomMargin = dp(12f) })
        if (picture != null) col.addView(picture, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(12f) })
        for (r in rows) col.addView(r, Ui.matchWrap().apply { bottomMargin = dp(8f) })
        if (picture != null) return col
        return ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(col) }
    }

    private fun welcome(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(26f), dp(24f), dp(26f), 0) }
        val icon = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            contentDescription = "Safelight"
        }
        col.addView(View(this), LinearLayout.LayoutParams(1, 0, 0.6f))
        col.addView(icon, LinearLayout.LayoutParams(dp(112f), dp(112f)))
        col.addView(TextView(this).apply {
            text = "Safelight"; textSize = 34f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi; gravity = Gravity.CENTER
        }, Ui.matchWrap().apply { topMargin = dp(18f) })
        col.addView(TextView(this).apply {
            text = "A film camera for your phone. Real film stocks developed from the sensor, a live view that matches the photo you keep, and controls you arrange yourself."
            textSize = 15.5f; setTextColor(Ui.SOFT); gravity = Gravity.CENTER; setLineSpacing(0f, 1.18f)
        }, Ui.matchWrap().apply { topMargin = dp(10f) })
        col.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        col.addView(Ui.caps(this, "Language"), Ui.matchWrap().apply { bottomMargin = dp(6f) })
        val lang = prefs.getString(Tr.PREF, "auto") ?: "auto"
        col.addView(Ui.segmented(this, Tr.CHOICES.map { it.second }, Tr.CHOICES.indexOfFirst { it.first == lang }.coerceAtLeast(0)) { i ->
            prefs.edit().putString(Tr.PREF, Tr.CHOICES[i].first).apply(); recreate()
        }, Ui.matchWrap())
        col.addView(View(this), LinearLayout.LayoutParams(1, dp(12f)))
        // The one entrance animation: the cassette settles in.
        if (ValueAnimator.areAnimatorsEnabled()) {
            icon.alpha = 0f; icon.scaleX = 0.86f; icon.scaleY = 0.86f; icon.translationY = dp(10f).toFloat()
            icon.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setStartDelay(120).setDuration(520).setInterpolator(DecelerateInterpolator()).start()
        }
        return col
    }

    private fun granted(perm: String) = ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun access(): View {
        val camRow = accessRow(R.drawable.ic_m_photo, "Camera", "Needed for photos and video.")
        val micRow = accessRow(R.drawable.ic_m_sound, "Microphone", "Sound for your videos. Leave it off if you only take photos.")
        val files = card().apply {
            addView(TextView(this@IntroActivity).apply { text = "Where your files go"; textSize = 15f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi })
            addView(TextView(this@IntroActivity).apply {
                text = "Photos: Pictures/Safelight\nRAW (DNG + XMP): Documents/Safelight\nVideos: Movies/Safelight\nNo storage permission is needed for these."
                textSize = 13.5f; setTextColor(Ui.SOFT); setLineSpacing(0f, 1.2f)
            }, Ui.matchWrap().apply { topMargin = dp(4f) })
        }
        fun wire(row: AccessRow, perm: String, askedKey: String, ask: () -> Unit) {
            val ok = granted(perm)
            row.state.text = when {
                ok -> "✓  Allowed"
                prefs.getBoolean(askedKey, false) && !shouldShowRequestPermissionRationale(perm) -> "Open app settings"
                else -> "Allow"
            }
            row.state.isEnabled = !ok
            row.state.setTextColor(if (ok) Ui.SOFT else Ui.PAPER)
            row.state.background = Ui.rounded(if (ok) Ui.CARD else Ui.SEL_FILL, dp(Ui.R_CONTROL).toFloat(), if (ok) Ui.LINE else Ui.ACCENT, dp(1f))
            row.state.setOnClickListener {
                if (row.state.text == Tr.t("Open app settings")) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                else ask()
            }
        }
        refreshAccess = {
            wire(camRow, Manifest.permission.CAMERA, "introCamAsked") { askCamera.launch(Manifest.permission.CAMERA) }
            wire(micRow, Manifest.permission.RECORD_AUDIO, "introMicAsked") { askMic.launch(Manifest.permission.RECORD_AUDIO) }
        }
        refreshAccess?.invoke()
        return pageOf("Access", "Safelight asks only for what it uses. You can change these later in the phone's settings.",
            null, camRow.view, micRow.view, files)
    }

    /**
     * 1.5.71 (Tom: friends with other phones): the cameras this phone lets Safelight use, side by side with what each
     * can do, and the lenses it keeps for its own camera app. Unlisted ids are tried once the camera is allowed
     * ([Lenses.verify]); the page fills in again when that is done.
     */
    private fun cameras(): View {
        val allowed = granted(Manifest.permission.CAMERA)
        val found = Lenses.get(this)
        if (allowed && !Lenses.isVerified(this)) Lenses.verify(this) { runOnUiThread { if (page == 2 && !isFinishing) { pageHost.removeAllViews(); show(2, 0) } } }
        val back = found.side(false); val frontSide = found.side(true)
        val many = back.size > 1 || frontSide.size > 1
        fun sideCard(title: String, lenses: List<Lenses.Lens>) = card().apply {
            addView(TextView(this@IntroActivity).apply { text = title; textSize = 15f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi })
            if (lenses.isEmpty()) addView(TextView(this@IntroActivity).apply { text = "None found"; textSize = 13f; setTextColor(Ui.SOFT) })
            for (l in lenses) {
                val row = LinearLayout(this@IntroActivity).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8f), 0, 0) }
                row.addView(TextView(this@IntroActivity).apply {
                    text = l.short; textSize = 13f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER); gravity = Gravity.CENTER
                    background = Ui.rounded(Ui.SEL_FILL, dp(16f).toFloat(), Ui.ACCENT, dp(1f))
                    Tr.skip(this)
                }, LinearLayout.LayoutParams(dp(58f), dp(32f)).apply { marginEnd = dp(12f) })
                val txt = LinearLayout(this@IntroActivity).apply { orientation = LinearLayout.VERTICAL }
                txt.addView(TextView(this@IntroActivity).apply { text = l.label; textSize = 14f; setTextColor(Ui.PAPER); typeface = Fonts.sansMedium })
                txt.addView(TextView(this@IntroActivity).apply { text = l.features(); textSize = 12.5f; setTextColor(Ui.SOFT); Tr.skip(this) })
                row.addView(txt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(row)
            }
        }
        val rows = ArrayList<View>()
        rows += sideCard("Back cameras", back)
        rows += sideCard("Front cameras", frontSide)
        if (found.locked.isNotEmpty()) rows += card().apply {
            addView(TextView(this@IntroActivity).apply { text = "Kept for the phone's own camera app"; textSize = 15f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi })
            addView(TextView(this@IntroActivity).apply {
                text = found.locked.joinToString(" · ") { Tr.t(it.substringBefore(' ')) + it.removePrefix(it.substringBefore(' ')) } + "\n" + Tr.t("This phone doesn't let other apps open these lenses.")
                textSize = 13f; setTextColor(Ui.SOFT); setLineSpacing(0f, 1.15f); Tr.skip(this)
            }, Ui.matchWrap().apply { topMargin = dp(4f) })
        }
        if (!allowed) rows += TextView(this).apply {
            text = "Allow the camera on the page before to also look for lenses the phone doesn't list."
            textSize = 13f; setTextColor(Ui.SOFT)
        }
        val body = if (many) "What this phone lets Safelight use. On the shoot screen, tap the 1× button next to the flip button for the next lens, or hold it to pick one. RAW, manual exposure, focus and flash follow each lens."
            else "This phone lets apps use one camera on each side, so there is no lens button. Flip between back and front with the button at the top or a two-finger sideways swipe."
        return pageOf("Your cameras", body, null, *rows.toTypedArray())
    }

    private class AccessRow(val view: View, val state: TextView)

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
        background = Ui.rounded(Ui.CARD, dp(Ui.R_CARD).toFloat(), Ui.LINE, dp(1f))
    }

    private fun accessRow(icon: Int, title: String, body: String): AccessRow {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(12f), dp(12f), dp(12f))
            background = Ui.rounded(Ui.CARD, dp(Ui.R_CARD).toFloat(), Ui.LINE, dp(1f))
        }
        row.addView(ImageView(this).apply { setImageResource(icon); imageTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT) },
            LinearLayout.LayoutParams(dp(24f), dp(24f)).apply { marginEnd = dp(12f) })
        val txt = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        txt.addView(TextView(this).apply { text = title; textSize = 15f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi })
        txt.addView(TextView(this).apply { text = body; textSize = 13f; setTextColor(Ui.SOFT) })
        row.addView(txt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val state = TextView(this).apply {
            textSize = 13.5f; typeface = Fonts.sansMedium; gravity = Gravity.CENTER
            setPadding(dp(14f), 0, dp(14f), 0)
        }
        row.addView(state, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40f)).apply { marginStart = dp(10f) })
        return AccessRow(row, state)
    }

    /**
     * The caption under a picture: only the one in step with the animation is shown (so the screenshot gets the room),
     * with "n / N" beside it. Tapping the caption or the picture moves on to the next one.
     */
    private fun captions(items: List<String>, shot: ShotView): View {
        val box = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            background = Ui.rounded(Ui.SEL_FILL, dp(Ui.R_CONTROL).toFloat(), Ui.ACCENT, dp(1f))
        }
        val text = TextView(this).apply { textSize = 14f; setTextColor(Ui.PAPER); setLines(3); ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL; setLineSpacing(0f, 1.1f) }
        val count = TextView(this).apply { textSize = 12f; setTextColor(Ui.SOFT); typeface = Fonts.mono; gravity = Gravity.END }
        box.addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(count, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10f) })
        var cur = 0
        fun light(k: Int) { cur = k; text.text = Tr.t(items[k]); count.text = "${k + 1} / ${items.size}" }
        val next = View.OnClickListener { shot.jumpTo((cur + 1) % items.size) }
        box.setOnClickListener(next); shot.setOnClickListener(next)
        shot.onStep = { light(it) }
        light(0)
        return box
    }

    private fun shootScreen(): View {
        val shot = ShotView(this, "shoot")
        val spots = listOf(
            Spot(RectF(40f, 160f, 360f, 280f), "The look in use. Tap it to pick another."),
            Spot(RectF(40f, 1750f, 1040f, 1890f), "Exposure boxes. A = automatic; tap one to set it by hand."),
            Spot(RectF(420f, 2010f, 660f, 2240f), "Shutter. The volume keys take a photo too.", round = true),
            Spot(RectF(215f, 2030f, 400f, 2210f), "DISP changes what is shown over the view."),
            Spot(RectF(680f, 2030f, 865f, 2210f), "Locks exposure and focus."),
            Spot(RectF(875f, 2030f, 1040f, 2210f), "Your quick menu of tiles."),
            Spot(RectF(505f, 165f, 755f, 290f), "Photo or video, front or back camera, Settings."),
        )
        shot.spots = spots
        return pageOf("The shoot screen", "Everything you need while shooting. Boxes, keys and tiles are yours to choose in Settings › Controls.",
            shot, captions(spots.map { it.caption }, shot))
    }

    private fun gestures(): View {
        store.syncControls()
        val shot = ShotView(this, "shoot", dim = true)
        val dirName = mapOf('u' to "up", 'r' to "right", 'd' to "down", 'l' to "left")
        val swipes = listOf('u', 'r', 'd', 'l').map { d ->
            Swipe(d, 1, "Swipe ${dirName[d]}: ${Controls.menuName(store.dpad(d))}")
        } + listOf(
            Swipe('r', 2, "Two fingers sideways: ${Controls.menuName(store.two('r'))}"),
            Swipe('u', 2, "Two fingers up or down: ${Controls.menuName(store.two('u'))}"),
            Swipe('t', 1, "Tap: focus and meter there · double-tap: ${Controls.menuName(store.doubleTap)}"),
        )
        shot.swipes = swipes
        return pageOf("Gestures", "Swipe on the live view to open menus. A second swipe or tap on the same button closes them. These are your current settings; change them in Settings › Controls › Gestures.",
            shot, captions(swipes.map { it.caption }, shot))
    }

    /** 1.5.111 (Tom: "add all the new stuff"): the film strip of 1.5.103–1.5.110, spot by spot. */
    private fun filmStrip(): View {
        val shot = ShotView(this, "strip")
        val spots = listOf(
            Spot(RectF(0f, 1477f, 1080f, 1725f), "Swipe sideways through your looks. The one that stops in the middle is on."),
            Spot(RectF(490f, 1477f, 698f, 1609f), "Hold a look to add it to Favourites, or to take it out."),
            Spot(RectF(54f, 1211f, 640f, 1325f), "The view: swipe up or down on the strip, or tap here, for the next. Hold for all views."),
            Spot(RectF(54f, 1343f, 1036f, 1457f), "Film types: all, negative, cine, slide or styled, in colour and B&W alike."),
            Spot(RectF(662f, 1211f, 774f, 1325f), "Sun: daylight looks only. Moon: tungsten looks only. Tap to change."),
            Spot(RectF(792f, 1211f, 904f, 1325f), "Colour looks, black-and-white looks, or both."),
            Spot(RectF(924f, 1211f, 1036f, 1325f), "A grid shows more looks at once."),
        )
        shot.spots = spots
        return pageOf("The film strip", "Tap the look's name to open your looks, sorted by film. Each one is a drawn canister or the look on a photo: choose in Settings › Looks, editor & develop › Library.",
            shot, captions(spots.map { it.caption }, shot))
    }

    private fun looks(): View {
        val shot = ShotView(this, "views", second = "lab")
        val steps = listOf(
            "In Settings › Swipe views, turn views on or off and drag ≡ to reorder them.",
            "+ Smart view: a saved filter (source, film type, light, colour) with its own colour.",
            "The Look editor: tune a look on a photo or live. Photos kept with RAW can take another look.",
        )
        shot.fadeSteps = steps.size
        shot.picFor = { if (it == 2) 1 else 0 }
        return pageOf("Views and the Look editor", "A look is one of 22 spektrafilm film stocks plus your own tone, colour and grain. Your folders show up as views too.",
            shot, captions(steps, shot))
    }

    private fun exposure(): View {
        val shot = ShotView(this, "exposure", second = "multi")
        val steps = listOf(
            "Auto exposure protects bright areas, like film does.",
            "Tap EV, Shutter speed or ISO to set it by hand. Min shutter keeps auto from going too slow.",
            "Creative modes: Live ND, graduated ND, multi exposure, live composite, HDR bracket, focus stack.",
        )
        shot.fadeSteps = steps.size
        shot.picFor = { if (it == 2) 1 else 0 }
        return pageOf("Exposure and creative modes", "Automatic when you want it, manual one box at a time.", shot, captions(steps, shot))
    }

    private fun choices(): View {
        val raw = card().apply {
            addView(TextView(this@IntroActivity).apply { text = "Keep RAW files"; textSize = 15f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi })
            addView(TextView(this@IntroActivity).apply {
                text = "A DNG with its XMP next to every photo, to develop again later. Takes about 25 MB a shot."
                textSize = 13f; setTextColor(Ui.SOFT)
            }, Ui.matchWrap().apply { topMargin = dp(2f); bottomMargin = dp(8f) })
            val on = prefs.getBoolean("keepDng", true) && prefs.getBoolean("useRaw", true)
            addView(Ui.segmented(this@IntroActivity, listOf("JPEG + RAW", "JPEG only"), if (on) 0 else 1) { i ->
                prefs.edit().putBoolean("keepDng", i == 0).apply { if (i == 0) putBoolean("useRaw", true) }.apply()
            })
        }
        val theme = card().apply {
            addView(TextView(this@IntroActivity).apply { text = "Theme"; textSize = 15f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi })
            addView(TextView(this@IntroActivity).apply {
                text = "For Settings and the Look editor. The shoot screen always stays dark."
                textSize = 13f; setTextColor(Ui.SOFT)
            }, Ui.matchWrap().apply { topMargin = dp(2f); bottomMargin = dp(8f) })
            val cur = Themes.selected(this@IntroActivity).family
            // 1.5.130: one chip per camera (its finishes are in Settings › Appearance).
            val all = Themes.ALL.distinctBy { it.family }
            // 1.5.127: nineteen themes now (camera bodies), so they wrap as chips.
            val rows = Ui.vstack(this@IntroActivity, 4f)
            var row: LinearLayout? = null; var used = 0
            val avail = resources.displayMetrics.widthPixels - dp(80f)
            for (t in all) {
                val ch = Ui.iconChip(this@IntroActivity, t.name, Themes.bodyIcon(t.family), t.family == cur, 34f) {
                    prefs.edit().putString("themeMode", if (t.dark) "dark" else "light")
                        .putString(if (t.dark) "darkTheme" else "lightTheme", t.id).putString(Themes.ACCENT_PREF, "theme")
                        .apply { if (t.fonts != null) putString(Fonts.PREF, "theme") }.apply()
                    recreate()
                }
                ch.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
                val w = ch.measuredWidth + dp(6f)
                if (row == null || used + w > avail) { row = LinearLayout(this@IntroActivity).apply { orientation = LinearLayout.HORIZONTAL }; rows.addView(row); used = 0 }
                row!!.addView(ch); used += w
            }
            addView(rows)
        }
        val settings = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = Ui.rounded(Ui.CARD, dp(Ui.R_CARD).toFloat(), Ui.LINE, dp(1f))
            addView(ShotView(this@IntroActivity, "settings", framed = true), LinearLayout.LayoutParams(dp(74f), dp(153f)).apply { marginEnd = dp(14f) })
            addView(TextView(this@IntroActivity).apply {
                text = "Everything else is in Settings, the gear at the top right: controls, display, looks and the Look editor, photo, video and the app. Search finds any setting.\n\nThis intro stays in Settings › App."
                textSize = 13.5f; setTextColor(Ui.SOFT); setLineSpacing(0f, 1.15f)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        return pageOf("A few choices", "You can change all of these later.", null, raw, theme, settings)
    }

    companion object {
        const val PREF = "introSeen"
        /** Raise to show a reworked intro once more to everyone. */
        const val VERSION = 1
        const val PAGES = 9
        const val EXTRA_FROM_SETTINGS = "fromSettings"
        const val EXTRA_PAGE = "page"

        fun needed(c: Context) = c.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getInt(PREF, 0) < VERSION
    }
}

/** A spot on a screenshot, in the original 1080 × 2400 screenshot's pixels. */
class Spot(val rect: RectF, val caption: String, val round: Boolean = false)

/** A finger gesture drawn over a screenshot: [dir] u r d l, or t = tap; [fingers] 1 or 2. */
class Swipe(val dir: Char, val fingers: Int, val caption: String)

/**
 * One of the intro's screenshots (assets/intro/<name>.jpg), drawn in a rounded frame with a hairline border.
 * At most one quiet animation runs, in steps that [onStep] reports to the captions: a ring that moves from one
 * [spots] entry to the next, a finger dot that draws each of [swipes], or a slow cross-fade to [second] and back.
 */
class ShotView(c: Context, name: String, private val second: String? = null, private val dim: Boolean = false,
               private val framed: Boolean = false) : View(c) {
    private val img: Bitmap? = load(c, name)
    private val img2: Bitmap? = second?.let { load(c, it) }
    var spots: List<Spot> = emptyList()
    var swipes: List<Swipe> = emptyList()
    var fadeSteps = 0
    /** Which picture (0 = the first, 1 = [second]) a fade step shows; default: they take turns. */
    var picFor: (Int) -> Int = { it % 2 }
    var onStep: ((Int) -> Unit)? = null

    private val density = c.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val frame = RectF()
    private val tmp = RectF()
    private var running = false
    private var t0 = 0L
    private var lastStep = -1
    private val animate = ValueAnimator.areAnimatorsEnabled()

    init { contentDescription = "Screenshot of Safelight" }

    private val steps get() = when { spots.isNotEmpty() -> spots.size; swipes.isNotEmpty() -> swipes.size; else -> fadeSteps }
    private val stepMs get() = when { spots.isNotEmpty() -> 2600L; swipes.isNotEmpty() -> 2400L; else -> 3600L }

    private var fixed = 0
    fun jumpTo(i: Int) { fixed = i; t0 = now() - i * stepMs; invalidate() }
    fun stop() { running = false }

    private fun now() = android.os.SystemClock.uptimeMillis()

    override fun onAttachedToWindow() { super.onAttachedToWindow(); t0 = now(); running = true; invalidate() }
    override fun onDetachedFromWindow() { running = false; super.onDetachedFromWindow() }

    /** Where the screenshot's pixel (x, y) of the original 1080 × 2400 capture lands on screen. */
    private fun mapX(x: Float) = frame.left + x * 0.5f * frame.width() / (img?.width ?: 540)
    private fun mapY(y: Float) = frame.top + (y - CROP_TOP) * 0.5f * frame.height() / (img?.height ?: 1118)

    override fun onDraw(canvas: Canvas) {
        val b = img ?: return
        // Fit the screenshot into the view, centred.
        val s = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * s; val h = b.height * s
        frame.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
        val r = (if (framed) 6f else 14f) * density
        clip.reset(); clip.addRoundRect(frame, r, r, Path.Direction.CW)

        val n = steps
        val el = if (animate && running) now() - t0 else fixed * stepMs + stepMs / 3
        val step = if (n > 0) ((el / stepMs) % n).toInt() else 0
        val f = if (n > 0) (el % stepMs) / stepMs.toFloat() else 0f
        if (n > 0 && step != lastStep) { lastStep = step; onStep?.invoke(step) }

        canvas.save(); canvas.clipPath(clip)
        paint.alpha = 255
        canvas.drawBitmap(b, null, frame, paint)
        val b2 = img2
        if (b2 != null && n > 0) {
            // Hold, then a slow fade to the next picture over the last 15 % of the step.
            val shown = picFor(step).toFloat()
            val toward = picFor((step + 1) % n).toFloat()
            val fade = ((f - 0.85f) / 0.15f).coerceIn(0f, 1f)
            val a = shown + (toward - shown) * fade
            if (a > 0f) { paint.alpha = (a * 255).toInt(); canvas.drawBitmap(b2, null, frame, paint); paint.alpha = 255 }
        }
        if (dim) { fill.color = 0x8C000000.toInt(); canvas.drawRect(frame, fill) }
        canvas.restore()
        stroke.color = Ui.LINE; stroke.strokeWidth = density
        canvas.drawRoundRect(frame, r, r, stroke)

        if (spots.isNotEmpty()) drawSpot(canvas, step, f)
        if (swipes.isNotEmpty()) drawSwipe(canvas, swipes[step], f)
        if (animate && running && n > 0) postInvalidateOnAnimation()
    }

    private fun spotRect(i: Int, out: RectF) {
        val q = spots[i].rect
        out.set(mapX(q.left), mapY(q.top), mapX(q.right), mapY(q.bottom))
    }

    private fun drawSpot(canvas: Canvas, step: Int, f: Float) {
        // The ring glides from the previous spot during the first 12 % of the step, then breathes gently.
        val prev = (step - 1 + spots.size) % spots.size
        val g = (f / 0.12f).coerceIn(0f, 1f).let { 1f - (1f - it) * (1f - it) }
        val a = RectF(); spotRect(prev, a)
        spotRect(step, tmp)
        tmp.set(a.left + (tmp.left - a.left) * g, a.top + (tmp.top - a.top) * g, a.right + (tmp.right - a.right) * g, a.bottom + (tmp.bottom - a.bottom) * g)
        val pulse = 0.5f + 0.5f * Math.cos(f * 2 * Math.PI * 2).toFloat()
        val grow = 3f * density * pulse
        tmp.inset(-grow, -grow)
        stroke.color = Ui.ACCENT; stroke.strokeWidth = 2.5f * density
        stroke.alpha = (170 + 85 * (1 - pulse)).toInt()
        val round = spots[step].round
        val rr = if (round) tmp.width() / 2f else 8f * density
        canvas.drawRoundRect(tmp, rr, rr, stroke)
        stroke.alpha = 255
    }

    private fun drawSwipe(canvas: Canvas, sw: Swipe, f: Float) {
        val cx = frame.centerX(); val cy = frame.top + frame.height() * 0.42f
        val len = minOf(frame.width(), frame.height()) * 0.32f
        fill.color = 0xFFFFFFFF.toInt()
        if (sw.dir == 't') {
            // Tap, and a ring opening out from it.
            val on = f in 0.15f..0.75f
            if (on) {
                val k = ((f - 0.15f) / 0.6f)
                fill.alpha = (230 * (1 - k * 0.6f)).toInt()
                canvas.drawCircle(cx, cy, 11f * density, fill)
                stroke.color = Ui.ACCENT; stroke.strokeWidth = 2f * density; stroke.alpha = (255 * (1 - k)).toInt()
                canvas.drawCircle(cx, cy, (14f + 30f * k) * density, stroke); stroke.alpha = 255
            }
            return
        }
        val (dx, dy) = when (sw.dir) { 'u' -> 0f to -1f; 'd' -> 0f to 1f; 'l' -> -1f to 0f; else -> 1f to 0f }
        // Move during 15–70 % of the step, ease out; fade in before and out after.
        val m = ((f - 0.15f) / 0.55f).coerceIn(0f, 1f).let { 1f - (1f - it) * (1f - it) }
        val alpha = when { f < 0.15f -> f / 0.15f; f > 0.8f -> ((1f - f) / 0.2f).coerceAtLeast(0f); else -> 1f }
        val sx = cx - dx * len / 2; val sy = cy - dy * len / 2
        val gap = 30f * density
        for (k in 0 until sw.fingers) {
            val ox = if (sw.fingers == 2) (if (k == 0) -gap / 2 else gap / 2) * (if (dx == 0f) 1f else 0f) else 0f
            val oy = if (sw.fingers == 2) (if (k == 0) -gap / 2 else gap / 2) * (if (dy == 0f) 1f else 0f) else 0f
            val x = sx + dx * len * m + ox; val y = sy + dy * len * m + oy
            // Trail.
            stroke.color = Ui.ACCENT; stroke.strokeWidth = 3f * density; stroke.alpha = (alpha * 200).toInt()
            stroke.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(sx + ox, sy + oy, x, y, stroke)
            fill.alpha = (alpha * 235).toInt()
            canvas.drawCircle(x, y, 11f * density, fill)
        }
        stroke.alpha = 255; stroke.strokeCap = Paint.Cap.BUTT
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val b = img
        if (b == null || MeasureSpec.getMode(hSpec) == MeasureSpec.EXACTLY) { super.onMeasure(wSpec, hSpec); return }
        val w = MeasureSpec.getSize(wSpec)
        setMeasuredDimension(w, resolveSize(w * b.height / b.width, hSpec))
    }

    companion object {
        /** The status bar cropped off the top of each 1080 × 2400 capture (the gesture bar off the bottom, at 2340). */
        const val CROP_TOP = 105f
        private val cache = HashMap<String, Bitmap?>()
        fun load(c: Context, name: String): Bitmap? = synchronized(cache) {
            cache.getOrPut(name) { try { c.assets.open("intro/$name.jpg").use { BitmapFactory.decodeStream(it) } } catch (e: Exception) { null } }
        }
    }
}
