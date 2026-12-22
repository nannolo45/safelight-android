package dev.spektracam

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
 * 1.5.134 (Tom, 20 Dec: "update and refine the tutorial and first setup flow, take inspiration from the other app how it
 * checks for cameras, phone capabilities etc and guides the user after the setup to show them around the app"):
 * setup is now four pages: welcome + language, access, a check of this phone ([PhoneCheck]: every camera's RAW, RAW
 * stream speed, manual ranges, focus, colour data, flash, stabilisation; chip, memory, graphics, space, video) that
 * also sets the RAW viewfinder, RAW photos and film video to what the phone can do, and a few first choices. The
 * screenshot pages of 1.5.69–1.5.111 are gone: "Show me around" ends setup and [ShootTour] walks over the real shoot
 * screen instead, with the person's own boxes, gestures and lenses.
 *
 * Earlier history (1.5.69, Tom, 14 Dec: "a proper set up intro with screenshots and minimal animations when needed"):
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
    private lateinit var skipBtn: TextView
    private val fromSettings get() = intent.getBooleanExtra(EXTRA_FROM_SETTINGS, false)
    private var refreshAccess: (() -> Unit)? = null

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) prefs.edit().putBoolean("introCamAsked", true).apply()
        // Colour data needs the camera allowed: read the phone again.
        PhoneCheck.forget()
        refreshAccess?.invoke()
    }
    private val askNotes = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) prefs.edit().putBoolean("introNotesAsked", true).apply()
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
        skipBtn = TextView(this).apply {
            text = "Skip"; textSize = 14f; setTextColor(Ui.SOFT); typeface = Fonts.sansMedium
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            setOnClickListener { finishIntro(tour = false) }
        }
        top.addView(skipBtn)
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
            setOnClickListener { if (page == PAGES - 1) finishIntro(tour = true) else go(page + 1) }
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
        nextBtn.text = when (p) { 0 -> "Set up"; PAGES - 1 -> "Show me around"; else -> "Next" }
        // The last page has its own "Skip the tour" under the choices.
        skipBtn.visibility = if (p == PAGES - 1) View.INVISIBLE else View.VISIBLE
    }

    private fun stopAnimations(v: View) {
        v.animate().cancel()
        if (v is ViewGroup) for (i in 0 until v.childCount) stopAnimations(v.getChildAt(i))
    }

    /** [tour]: the shoot screen walks through itself next ([ShootTour]); Skip and "Skip the tour" leave it out. */
    private fun finishIntro(tour: Boolean) {
        prefs.edit().putInt(PREF, VERSION).putBoolean("tutorial08", true).putBoolean(ShootTour.PREF_PENDING, tour).apply()
        // The shoot screen (or Settings) is underneath; it asks for the camera itself if it still isn't allowed.
        // 1.5.135 (Tom: from Settings "Show me around" stayed in Settings): go back to the shoot screen, which starts it.
        if (tour && fromSettings) startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    // ---------------------------------------------------------------- pages

    private fun build(p: Int): View = when (p) {
        0 -> welcome()
        1 -> access()
        2 -> phoneCheck()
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
        // 1.5.157: since 1.5.143 a new version is announced with a notification, which Android 13+ asks for.
        val notesRow = if (android.os.Build.VERSION.SDK_INT >= 33)
            accessRow(R.drawable.ic_update, "Notifications", "Tells you when a new version is ready, with what's new. Optional.") else null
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
            if (notesRow != null && android.os.Build.VERSION.SDK_INT >= 33)
                wire(notesRow, Manifest.permission.POST_NOTIFICATIONS, "introNotesAsked") { askNotes.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
        refreshAccess?.invoke()
        return pageOf("Access", "Safelight asks only for what it uses. You can change these later in the phone's settings.",
            null, *listOfNotNull(camRow.view, micRow.view, notesRow?.view, files).toTypedArray())
    }

    /**
     * 1.5.134 (Tom: "how [the other app] checks for cameras, phone capabilities"): what this phone gives Safelight,
     * camera by camera, and what setup chose from it. The cards come in one after another the first time, as the
     * check reads them. Unlisted camera ids are tried once the camera is allowed ([Lenses.verify]); the page fills in
     * again when that is done.
     */
    private var checkShown = false
    private fun phoneCheck(): View {
        val allowed = granted(Manifest.permission.CAMERA)
        val verifying = allowed && !Lenses.isVerified(this)
        if (verifying) Lenses.verify(this) { runOnUiThread {
            PhoneCheck.forget()
            if (page == 2 && !isFinishing) { pageHost.removeAllViews(); show(2, 0) }
        } }
        val report = PhoneCheck.run(this)
        if (!fromSettings) PhoneCheck.apply(this, report)
        val rows = ArrayList<View>()
        rows += LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = Ui.rounded(Ui.SEL_FILL, dp(Ui.R_CARD).toFloat(), Ui.ACCENT, dp(1f))
            addView(TextView(this@IntroActivity).apply { text = if (fromSettings) "How Safelight works on this phone" else "Set up for this phone"; textSize = 15f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi })
            for (c in report.choices) addView(TextView(this@IntroActivity).apply {
                text = c; textSize = 13f; setTextColor(Ui.PAPER); setLineSpacing(0f, 1.12f)
            }, Ui.matchWrap().apply { topMargin = dp(6f) })
        }
        for (g in report.groups) rows += card().apply {
            val head = LinearLayout(this@IntroActivity).apply { gravity = Gravity.CENTER_VERTICAL }
            head.addView(TextView(this@IntroActivity).apply { text = g.title; textSize = 15f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (g.tag != null) head.addView(TextView(this@IntroActivity).apply {
                text = g.tag; textSize = 12f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER); gravity = Gravity.CENTER
                setPadding(dp(10f), 0, dp(10f), 0)
                background = Ui.rounded(Ui.SEL_FILL, dp(14f).toFloat(), Ui.ACCENT, dp(1f)); Tr.skip(this)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26f)))
            addView(head)
            for (it in g.items) addView(checkRow(it), Ui.matchWrap().apply { topMargin = dp(7f) })
        }
        if (verifying) rows.add(1, TextView(this).apply {
            text = "Looking for lenses the phone doesn't list…"; textSize = 13f; setTextColor(Ui.SOFT)
        })
        if (!allowed) rows.add(1, TextView(this).apply {
            text = "Allow the camera on the page before for the full check: colour data and lenses the phone doesn't list need it."
            textSize = 13f; setTextColor(Ui.SOFT)
        })
        rows += LinearLayout(this).apply {
            addView(Ui.chip(this@IntroActivity, "Full camera info", false) { startActivity(Intent(this@IntroActivity, CapabilitiesActivity::class.java)) })
        }
        val body = "What this phone lets Safelight use, read from each camera. Where something is missing, Safelight uses the next best way."
        val v = pageOf("Your phone", body, null, *rows.toTypedArray())
        if (!checkShown && ValueAnimator.areAnimatorsEnabled()) {
            checkShown = true
            rows.forEachIndexed { i, r ->
                r.alpha = 0f; r.translationY = dp(12f).toFloat()
                r.animate().alpha(1f).translationY(0f).setStartDelay(180L + i * 90L).setDuration(260).setInterpolator(DecelerateInterpolator()).start()
            }
        }
        return v
    }

    /** One fact: a mark (✓ works · ! with a limit · ✕ not offered · • for information), its name and its value. */
    private fun checkRow(it: PhoneCheck.Item): View {
        val row = LinearLayout(this).apply { gravity = Gravity.TOP }
        val (mark, col) = when (it.level) {
            PhoneCheck.Level.OK -> "✓" to Ui.ACCENT
            PhoneCheck.Level.PART -> "!" to Ui.PAPER
            PhoneCheck.Level.NO -> "✕" to Ui.MUTED
            PhoneCheck.Level.INFO -> "•" to Ui.MUTED
        }
        row.addView(TextView(this).apply { text = mark; textSize = 13.5f; setTextColor(col); typeface = Fonts.sansSemi; gravity = Gravity.CENTER; Tr.skip(this) },
            LinearLayout.LayoutParams(dp(18f), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8f) })
        row.addView(TextView(this).apply { text = it.label; textSize = 13.5f; setTextColor(Ui.PAPER) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.45f))
        row.addView(TextView(this).apply {
            text = it.value; textSize = 13f; setTextColor(if (it.level == PhoneCheck.Level.NO) Ui.MUTED else Ui.SOFT); gravity = Gravity.END
            setLineSpacing(0f, 1.1f); Tr.skip(this)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.55f).apply { marginStart = dp(8f) })
        return row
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

    private fun choices(): View {
        val raw = card().apply {
            addView(TextView(this@IntroActivity).apply { text = "Keep RAW files"; textSize = 15f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi })
            addView(TextView(this@IntroActivity).apply {
                text = "A DNG with its XMP next to every photo, to develop again later. Takes about 25 MB a shot."
                textSize = 13f; setTextColor(Ui.SOFT)
            }, Ui.matchWrap().apply { topMargin = dp(2f); bottomMargin = dp(8f) })
            val on = prefs.getBoolean("keepDng", true) && prefs.getBoolean("useRaw", true)
            // 1.5.134: a phone that gives apps no sensor data gets no choice, only the reason.
            if (!PhoneCheck.run(this@IntroActivity).raw) addView(TextView(this@IntroActivity).apply {
                text = "This phone gives apps no sensor data, so photos are JPEG, developed from the phone's image."
                textSize = 13f; setTextColor(Ui.PAPER)
            })
            else addView(Ui.segmented(this@IntroActivity, listOf("JPEG + RAW", "JPEG only"), if (on) 0 else 1) { i ->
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
        // 1.5.134: what comes next, and the way out of it.
        val tour = card().apply {
            addView(TextView(this@IntroActivity).apply { text = "Next: a walk around the camera"; textSize = 15f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi })
            addView(TextView(this@IntroActivity).apply {
                text = "Show me around opens the camera and points at its controls one by one, with your own boxes, gestures and lenses. About a minute; leave it at any step. Setup and the walk are both in Settings › App."
                textSize = 13f; setTextColor(Ui.SOFT); setLineSpacing(0f, 1.15f)
            }, Ui.matchWrap().apply { topMargin = dp(2f) })
        }
        val skipTour = TextView(this).apply {
            text = "Skip the tour and start shooting"; textSize = 14f; setTextColor(Ui.SOFT); typeface = Fonts.sansMedium
            gravity = Gravity.CENTER; setPadding(0, dp(12f), 0, dp(12f))
            setOnClickListener { finishIntro(tour = false) }
        }
        return pageOf("A few choices", "You can change all of these later.", null, raw, theme, tour, skipTour)
    }

    companion object {
        const val PREF = "introSeen"
        /** Raise to show a reworked intro once more to everyone. */
        const val VERSION = 1
        const val PAGES = 4
        const val EXTRA_FROM_SETTINGS = "fromSettings"
        const val EXTRA_PAGE = "page"

        fun needed(c: Context) = c.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getInt(PREF, 0) < VERSION
    }
}

