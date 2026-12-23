package dev.spektracam

import android.app.Activity
import android.content.Context
import android.text.Spanned
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/**
 * The app's languages: Italian (1.2.9), German and Russian (1.5.160).
 *
 * The screens are built in code with English text, so instead of rewriting every string the app translates what it is
 * about to draw: [attach] hooks each window, and before a frame is drawn every TextView whose text changed since the
 * last pass gets the translation from assets/i18n/<language>.tsv. Text drawn on a canvas, toasts and popup menus go through [t].
 *
 * Lookup order for a string: exact entry · ALL-CAPS form of an entry · line by line · templates ("Moved {0} to {1}",
 * the captured parts translated in turn) · parts around " · ", " › " and " + " · the words inside leading/trailing symbols
 * ("‹  Looks", "Sort: Name  ✓") · long fragments inside text joined at runtime. Anything else (look, film stock and
 * folder names, numbers) stays as it is.
 *
 * Russian needs three forms of a counted word: "{0#стиль|стиля|стилей}" in a template picks the one for the number in {0}.
 *
 * To add a language: one line in [CHOICES] and an assets/i18n/<code>.tsv with the same English keys as the others.
 */
object Tr {
    const val PREF = "language"            // "auto" · "en" · a code below
    val CHOICES = listOf("auto" to "Automatic", "en" to "English", "it" to "Italiano", "de" to "Deutsch", "ru" to "Русский")

    /** The language shown now: "en", or the code of a dictionary in assets/i18n. */
    @Volatile var lang = "en"
        private set
    val active get() = lang != "en"
    private var dict: Dict? = null
    private val cache = object : LinkedHashMap<String, String>(512, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>?) = size > 4096
    }

    /** Reads the language setting; call before a screen builds its views. */
    fun init(c: Context) {
        val p = c.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getString(PREF, "auto") ?: "auto"
        val want = pick(p, Locale.getDefault().language)
        if (want == lang) return
        val d = if (want == "en") null
            else try { c.assets.open("i18n/$want.tsv").bufferedReader().use { r -> Dict.parse(r.readText(), Locale.forLanguageTag(want)) } } catch (e: Exception) { null }
        use(d, want)
    }

    /** The language for the setting [pref] on a phone set to [phone]; English when the app doesn't have it. */
    fun pick(pref: String, phone: String): String =
        (if (pref == "auto") phone else pref).takeIf { l -> l != "auto" && CHOICES.any { it.first == l } } ?: "en"

    private fun use(d: Dict?, code: String) = synchronized(cache) { dict = d; lang = if (d == null) "en" else code; cache.clear() }

    /** For tests: turn [code] on with a dictionary read from [tsv] (null = off). */
    fun useForTest(tsv: String?, code: String = "it") = use(tsv?.let { Dict.parse(it, Locale.forLanguageTag(code)) }, code)

    /** [s] in the app's language. */
    fun t(s: String): String {
        val d = dict ?: return s
        if (s.isEmpty() || s.none { it.isLetter() }) return s
        synchronized(cache) { cache[s]?.let { return it } }
        val out = d.translate(s, 0)
        synchronized(cache) { cache[s] = out }
        return out
    }

    fun t(s: CharSequence?): CharSequence? = if (s == null || s is Spanned) s else t(s.toString())

    /** A word that means different things in different places ("Light" = the theme vs the video light): entry "<ctx>|<s>". */
    fun t(s: String, ctx: String): String = dict?.exact?.get("$ctx|$s") ?: t(s)

    fun toast(c: Context, s: CharSequence, length: Int): Toast = Toast.makeText(c, t(s) ?: s, length)

    fun menu(m: Menu) {
        if (!active) return
        for (i in 0 until m.size()) m.getItem(i).let { it.title = t(it.title) }
    }

    /** Never translate inside [v] (camera reports, crash text, user codes). */
    fun skip(v: View) = v.setTag(R.id.tr_skip, true)

    fun attach(a: Activity) { init(a); attach(a.window.decorView) }

    fun attach(root: View) {
        if (root.getTag(R.id.tr_attached) != null) return
        root.setTag(R.id.tr_attached, true)
        var cancelled = 0
        root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!active) return true
                val changed = walk(root)
                // A changed text re-measures: skip this frame once so the old wording is never drawn (never twice in a row).
                return if (changed && cancelled < 2) { cancelled++; false } else { cancelled = 0; true }
            }
        })
    }

    /** Translates [root]'s tree now (tests, and views measured before they are shown). Returns true if anything changed. */
    fun walk(root: View): Boolean {
        if (root.getTag(R.id.tr_skip) == true) return false
        var changed = false
        if (root is TextView) {
            if (root is EditText) fixHint(root) else changed = fixText(root)
            if (root.hint != null && root !is EditText) fixHint(root)
        }
        fixDesc(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) if (walk(root.getChildAt(i))) changed = true
        return changed
    }

    private fun fixText(tv: TextView): Boolean {
        val cur = tv.text ?: return false
        if (cur.isEmpty() || tv.getTag(R.id.tr_text) === cur) return false
        if (cur is Spanned) { tv.setTag(R.id.tr_text, cur); return false }
        val s = cur.toString()
        val out = t(s)
        if (out == s) { tv.setTag(R.id.tr_text, cur); return false }
        tv.text = out
        tv.setTag(R.id.tr_text, tv.text)
        return true
    }

    private fun fixHint(tv: TextView) {
        val cur = tv.hint ?: return
        if (tv.getTag(R.id.tr_hint) === cur || cur is Spanned) return
        val out = t(cur.toString())
        if (out != cur.toString()) tv.hint = out
        tv.setTag(R.id.tr_hint, tv.hint)
    }

    private fun fixDesc(v: View) {
        val cur = v.contentDescription ?: return
        if (v.getTag(R.id.tr_desc) === cur || cur is Spanned) return
        val out = t(cur.toString())
        if (out != cur.toString()) v.contentDescription = out
        v.setTag(R.id.tr_desc, v.contentDescription)
    }

    // ---------- the dictionary ----------

    class Template(val key: String, val value: String) {
        val regex: Regex
        val anchor: String
        val literal: Int
        /** Placeholder number of each capture group, in order. */
        val slots: List<String>
        init {
            slots = Regex("\\{(\\d+)\\}").findAll(key).map { it.groupValues[1] }.toList()
            val parts = Regex("\\{\\d+\\}").split(key)
            anchor = parts.maxByOrNull { it.length } ?: ""
            literal = parts.sumOf { it.length }
            val sb = StringBuilder("^")
            var last = 0
            for (m in Regex("\\{(\\d+)\\}").findAll(key)) {
                sb.append(Regex.escape(key.substring(last, m.range.first)))
                sb.append("(.+?)")
                last = m.range.last + 1
            }
            sb.append(Regex.escape(key.substring(last))).append("$")
            regex = Regex(sb.toString(), RegexOption.DOT_MATCHES_ALL)
        }
    }

    class Dict(val exact: Map<String, String>, private val upper: Map<String, String>, private val templates: List<Template>, private val fragments: List<Pair<String, String>>) {
        companion object {
            private val SEPARATORS = listOf(" · ", " › ", " + ", "  •", " — ")
            private val AFFIX = Regex("^([^\\p{L}\\p{N}“]*)(.*?)([^\\p{L}\\p{N}”)]*)$", RegexOption.DOT_MATCHES_ALL)

            private val COUNTED = Regex("\\{(\\d+)#([^|}]*)\\|([^|}]*)\\|([^}]*)\\}")

            /** The Russian form of a counted word for the count [s]: 1 → 0, 2..4 → 1, the rest → 2 (11..14 too). */
            fun form(s: String): Int {
                val n = s.takeLastWhile { it.isDigit() }.toLongOrNull() ?: return 2
                return if (n % 100 in 11..14) 2 else when (n % 10) { 1L -> 0; in 2L..4L -> 1; else -> 2 }
            }

            fun parse(tsv: String, locale: Locale = Locale.ITALIAN): Dict {
                val exact = HashMap<String, String>(); val upper = HashMap<String, String>()
                val templates = ArrayList<Template>(); val fragments = ArrayList<Pair<String, String>>()
                for (line in tsv.split('\n')) {
                    if (line.isBlank() || line.startsWith("#")) continue
                    val tab = line.indexOf('\t'); if (tab < 0) continue
                    val k = line.substring(0, tab).replace("\\n", "\n"); val v = line.substring(tab + 1).trimEnd('\r').replace("\\n", "\n")
                    if (Regex("\\{\\d+\\}").containsMatchIn(k)) { templates += Template(k, v); continue }
                    exact[k] = v
                    if (!k.contains('|')) upper.putIfAbsent(k.uppercase(Locale.ROOT), v.uppercase(locale))
                    if (k.length >= 14 && k.contains(' ')) fragments += k to v
                }
                templates.sortByDescending { it.literal }
                fragments.sortByDescending { it.first.length }
                return Dict(exact, upper, templates, fragments)
            }
        }

        fun translate(s: String, depth: Int): String {
            if (depth > 4 || s.isBlank() || s.none { it.isLetter() }) return s
            exact[s]?.let { return it }
            if (s == s.uppercase(Locale.ROOT)) upper[s]?.let { return it }
            if (s.contains('\n')) {
                val lines = s.split('\n')
                val out = lines.map { translate(it, depth + 1) }
                if (out != lines) return out.joinToString("\n")
            }
            for (tp in templates) {
                if (tp.anchor.isNotEmpty() && !s.contains(tp.anchor)) continue
                val m = tp.regex.matchEntire(s) ?: continue
                var v = tp.value
                if ('#' in v) v = COUNTED.replace(v) { c ->
                    c.groupValues[2 + form(m.groupValues[1 + tp.slots.indexOf(c.groupValues[1])])]
                }
                tp.slots.forEachIndexed { i, g -> v = v.replace("{$g}", translate(m.groupValues[i + 1], depth + 1)) }
                return v
            }
            for (sep in SEPARATORS) if (s.contains(sep)) {
                val parts = s.split(sep)
                val out = parts.map { if (it.isEmpty()) it else translate(it, depth + 1) }
                if (out != parts) return out.joinToString(sep)
            }
            AFFIX.matchEntire(s)?.let { m ->
                val (pre, core, post) = m.destructured
                if ((pre.isNotEmpty() || post.isNotEmpty()) && core.isNotEmpty()) {
                    val tc = translate(core, depth + 1)
                    if (tc != core) return pre + tc + post
                }
            }
            if (s.length >= 14) {
                var out = s
                for ((k, v) in fragments) if (out.contains(k)) out = out.replace(k, v)
                if (out != s) return out
            }
            return s
        }
    }
}

/** AlertDialog.Builder whose dialogs are translated like the screens. */
class TrAlert(c: Context) : android.app.AlertDialog.Builder(c) {
    // 1.4.5: and dressed in the app theme (ThemedPopup.style) instead of the platform's dark dialog.
    override fun create(): android.app.AlertDialog = super.create().also { d ->
        d.window?.decorView?.let { Tr.attach(it) }
        d.setOnShowListener { ThemedPopup.style(d) }
    }
}
