package dev.spektracam

/**
 * 1.5.61 (Tom: "SCREEN A" → icons, retro, for both flashes): one icon per flash state.
 * Back flash = a bolt; front screen flash = a phone with a bolt on its screen.
 * Off = struck through, Auto = engraved "A" beside it (like the marks on an old film camera's top plate),
 * On = bolt with sparks, Torch / continuous light = a flashbulb (back) or a lit screen (front).
 * Badges built from these carry [BADGE_PREFIX] + the mode, drawn by OverlayView as icons.
 */
object FlashIcons {
    const val BADGE_PREFIX = "ic:"

    fun back(mode: String): Int = when (mode) {
        "auto" -> R.drawable.ic_fl_auto; "on" -> R.drawable.ic_fl_on; "torch" -> R.drawable.ic_fl_torch; else -> R.drawable.ic_fl_off
    }

    fun screen(mode: String): Int = when (mode) {
        "auto" -> R.drawable.ic_sf_auto; "on" -> R.drawable.ic_sf_on; "torch" -> R.drawable.ic_sf_torch; else -> R.drawable.ic_sf_off
    }

    /** Badge labels: "ic:fl_auto", "ic:sf_torch", ... */
    fun backBadge(mode: String) = BADGE_PREFIX + "fl_" + mode
    fun screenBadge(mode: String) = BADGE_PREFIX + "sf_" + mode

    /** The drawable for an icon badge label, or null for a text badge. */
    fun forBadge(label: String): Int? {
        if (!label.startsWith(BADGE_PREFIX)) return null
        val k = label.removePrefix(BADGE_PREFIX)
        return when {
            k.startsWith("fl_") -> back(k.removePrefix("fl_"))
            k.startsWith("sf_") -> screen(k.removePrefix("sf_"))
            else -> null
        }
    }
}
