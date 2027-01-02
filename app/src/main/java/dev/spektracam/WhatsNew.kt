package dev.spektracam

import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/**
 * 1.5.161 (Tom, 23 Dec: "for each new features for which a tutorial hasnt been run it should run (a notification in
 * the phone should prompt you)").
 *
 * Every step of the walk ([ShootTour]) has a key, and [STEPS] says from which version (versionCode) that step exists.
 * The walk remembers each step it has shown. After an update, steps newer than the person's [baseline] that they have
 * never seen count as new: one notification per version offers them, and tapping it walks through only those steps
 * (the shoot screen's first, then the ones in Settings). Settings › App has "What's new" for the same walk.
 *
 * Adding a feature to the walk: add its step with a new key in MainActivity.startTour or SettingsActivity.startTour,
 * and the key here with the versionCode it ships in. Steps of the first walk (1.5.134/1.5.135) are 221 or less.
 */
object WhatsNew {
    private const val SEEN = "tourSeen"
    private const val BASELINE = "tourBaseline"
    private const val NOTED = "tourNewNoted"
    const val PENDING = "tourNewPending"
    const val EXTRA = "whatsNew"
    /** Prefix of the Settings walk's step keys ("settings:<group>"). */
    const val SETTINGS = "settings:"
    /** The walk as it was when it was first shipped (1.5.135): anyone who had set up by then has seen that much. */
    private const val FIRST_WALK = 221
    private const val NOTE_ID = 7110

    /** Prefix of a new look's step key ("look:<name>"). */
    const val LOOK = "look:"
    /**
     * 1.5.187 (Tom: "when new stocks are added they should be shown in the looks tab in the viewfinder during the short
     * onboarding"): look name → the versionCode it came with and one line about it. The walk of new steps opens the looks
     * and points at its tile. EVERY look added to a bundled pack ([Store.ADDED_LOOKS]) needs its line here.
     */
    private val LOOKS_SINCE: Map<String, Pair<Int, String>> = mapOf(
        "Redscale 3900K" to (273 to "Film loaded back to front. Lamplight comes out red, green light all green, daylight yellow. Made for neon at night."),
    )
    val NEW_LOOKS: Map<String, String> = LOOKS_SINCE.mapValues { it.value.second }

    /** Step key → the versionCode from which the step is in the walk. Keys not listed count as part of the first walk. */
    val STEPS: Map<String, Int> = mapOf(
        "favourites" to 244, "standard" to 244,
        // 1.5.162: one camera picker plus Dark / Light / Auto; every camera in both.
        "settings:appearance" to 249,   // 1.5.163: Dark = the black body, Light = the chrome / titanium one
        // 1.5.164: night and the creative modes with Standard camera, and on every lens.
        "phoneModes" to 250,
        // 1.5.181: Aerochrome and the other odd films, and the Infrared filter.
        "infrared" to 267,
        // 1.5.186: the develop strip and Develop later.
        "developStrip" to 272,
        // 1.5.188: from a photo to its crystals (off by default).
        "grainZoom" to 274,
        // 1.5.189: twelve films with their own data.
        "films15189" to 275,
        // 1.5.190: Frontier and Noritsu style scans.
        "labScans" to 276,
        // 1.5.191: redeveloped photos as bright as the original.
        "matchBrightness" to 277,
        // 1.5.203: the battery saving measures.
        "settings:battery" to 289,
        // 1.5.205: two fingers up / down = front or back camera, sideways = photo or video.
        "twoFingers" to 291,
        // 1.5.207: the waiting photos in the lab.
        "photoLab" to 293,
        // 1.5.211: RAW videos developed from the shoot screen.
        "quickVideo" to 297,
        // 1.5.213: Safelight's own gallery.
        "gallery" to 299,
        // 1.5.214: photos developed by Safelight for computers.
        "settings:computer" to 300,
    ) + LOOKS_SINCE.map { (name, l) -> LOOK + name to l.first }

    fun since(key: String) = STEPS[key] ?: 0

    private fun prefs(c: Context) = c.getSharedPreferences("spektracam", Context.MODE_PRIVATE)

    fun code(c: Context): Int = runCatching {
        @Suppress("DEPRECATION") c.packageManager.getPackageInfo(c.packageName, 0).versionCode
    }.getOrDefault(0)

    /**
     * Steps from versions up to this one count as seen. Set once: a new install gets its own version (setup leads into
     * the whole walk); an install from before this version had the first walk at most.
     */
    fun baseline(c: Context): Int {
        val p = prefs(c)
        if (!p.contains(BASELINE)) p.edit().putInt(BASELINE, if (setupDue(c)) code(c) else FIRST_WALK).apply()
        return p.getInt(BASELINE, FIRST_WALK)
    }

    /** Setup still to come. Never throws (an old pref of another type counts as set up), since Settings asks it too. */
    private fun setupDue(c: Context) = runCatching { IntroActivity.needed(c) }.getOrDefault(false)

    fun seen(c: Context): Set<String> = prefs(c).getStringSet(SEEN, null).orEmpty()

    fun markSeen(c: Context, key: String) {
        if (key.isEmpty()) return
        val s = seen(c)
        if (key !in s) prefs(c).edit().putStringSet(SEEN, s + key).apply()
    }

    fun isNew(c: Context, key: String) = since(key) > baseline(c) && key !in seen(c)

    /** The new steps' keys, oldest feature first. */
    fun unseen(c: Context): List<String> = STEPS.entries.filter { isNew(c, it.key) }.sortedBy { it.value }.map { it.key }

    /**
     * Once per version, when there is something new to show: a notification that opens the shoot screen on the walk of
     * new steps. Not while setup is still to come (it leads into the whole walk anyway).
     */
    fun maybeNotify(c: Context) {
        if (setupDue(c)) return
        val v = code(c)
        val p = prefs(c)
        if (p.getInt(NOTED, 0) >= v) return
        val new = unseen(c)
        p.edit().putInt(NOTED, v).apply()
        if (new.isEmpty() || Updater.needsNotificationPermission(c)) return
        val tap = PendingIntent.getActivity(c, NOTE_ID, Intent(c, MainActivity::class.java).putExtra(EXTRA, true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = if (new.size == 1) Tr.t("One new thing to show you. Tap for a short tour.")
            else Tr.t("{0} new things to show you. Tap for a short tour.").replace("{0}", new.size.toString())
        Updater.note(c, NOTE_ID, Tr.t("New in Safelight"), text, tap)
    }

    /** The person asked for the walk of new steps (notification or Settings): the shoot screen starts it. */
    fun request(c: Context) = prefs(c).edit().putBoolean(PENDING, true).apply()
}
