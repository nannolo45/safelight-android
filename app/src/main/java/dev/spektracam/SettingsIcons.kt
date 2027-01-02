package dev.spektracam

/**
 * 1.5.52 (Tom: settings aren't clear at a glance): one small line icon per kind of setting, looked up by the English
 * label it is built with, so the same item shows the same icon wherever it appears (Settings groups, rows, headings, chips).
 */
object SettingsIcons {
    /** Group headers, by card key. */
    val GROUP = mapOf(
        "screen" to R.drawable.ic_m_display, "gestures" to R.drawable.ic_swipe, "feel" to R.drawable.ic_tap,
        "quick" to R.drawable.ic_m_quick, "disp" to R.drawable.ic_m_display, "guide" to R.drawable.ic_m_thirds,
        "focusaids" to R.drawable.ic_m_single, "lab" to R.drawable.ic_s_lab, "global" to R.drawable.ic_s_controls,
        "library" to R.drawable.ic_folder, "swipeviews" to R.drawable.ic_m_looks, "processing" to R.drawable.ic_m_raw, "training" to R.drawable.ic_books,
        "exposure" to R.drawable.ic_m_exp, "files" to R.drawable.ic_s_files, "video" to R.drawable.ic_m_video,
        "creative" to R.drawable.ic_m_creative, "night" to R.drawable.ic_m_night, "about" to R.drawable.ic_info, "updates" to R.drawable.ic_update, "battery" to R.drawable.ic_c_battery, "computer" to R.drawable.ic_c_computer, "tutorial" to R.drawable.ic_info,
        "appearance" to R.drawable.ic_c_palette, "develop" to R.drawable.ic_s_develop,
    )

    /** Rows, headings and chips, by label. */
    private val ITEM = mapOf(
        "DNG + XMP" to R.drawable.ic_s_files, "Develop from RAW" to R.drawable.ic_m_raw, "Develop later" to R.drawable.ic_s_develop, "Zoom into the grain" to R.drawable.ic_m_grain, "Eye AF" to R.drawable.ic_m_eye,
        "Face AF" to R.drawable.ic_m_face, "Film grain in video" to R.drawable.ic_m_grain, "Focus peaking (manual focus)" to R.drawable.ic_m_peaking,
        "Haptic clicks" to R.drawable.ic_c_haptic, "High-speed clips play slowed down" to R.drawable.ic_m_slow,
        "Keep the single frames" to R.drawable.ic_m_burst, "Learn from new RAW photos" to R.drawable.ic_books,
        "Mirror" to R.drawable.ic_c_mirror, "Open by itself when switching to video" to R.drawable.ic_m_quick,
        "Photo / Video switch in the top bar" to R.drawable.ic_m_video, "Shrink the live view above open menus" to R.drawable.ic_m_frame,
        "Sound" to R.drawable.ic_m_sound, "Stabilisation" to R.drawable.ic_m_stab, "The phone's own JPEG" to R.drawable.ic_m_jpeg,
        "Accent colour" to R.drawable.ic_c_palette, "Auto white balance" to R.drawable.ic_m_wb, "Codec" to R.drawable.ic_m_codec,
        "Colour space" to R.drawable.ic_m_p3, "Dark theme" to R.drawable.ic_c_moon, "Light theme" to R.drawable.ic_c_sun,
        "Film border" to R.drawable.ic_m_square, "Film finish" to R.drawable.ic_c_film, "Format" to R.drawable.ic_m_format,
        "Frames per photo" to R.drawable.ic_m_burst, "In the gallery" to R.drawable.ic_m_jpeg, "Language" to R.drawable.ic_c_globe,
        "Lens colour correction" to R.drawable.ic_c_lens, "Quality" to R.drawable.ic_m_quality, "Sliders in Settings and the Look editor" to R.drawable.ic_s_controls, "Exposure, shutter and ISO" to R.drawable.ic_m_exp,
        "Min shutter speed (auto exposure)" to R.drawable.ic_m_exp,
        "Typeface" to R.drawable.ic_c_type, "Auto shutter speed" to R.drawable.ic_m_exp,
        // DISP overlays
        "Grid" to R.drawable.ic_m_thirds, "Level" to R.drawable.ic_m_level, "Histogram" to R.drawable.ic_m_histogram,
        "Clipping" to R.drawable.ic_m_clipping, "Badges" to R.drawable.ic_c_badge,
    )

    /** Labels that start with these words (they carry values or extra words after them). */
    private val PREFIX = listOf(
        "Slower live picture" to R.drawable.ic_c_heat, "Live picture without noise" to R.drawable.ic_m_nr, "Pause the camera" to R.drawable.ic_m_slow,
        "Pre-flash" to R.drawable.ic_m_flash, "Stop recording" to R.drawable.ic_c_heat, "Min shutter" to R.drawable.ic_m_exp,
        "Mains lights" to R.drawable.ic_m_torch, "Noise reduction" to R.drawable.ic_m_nr, "Focus stack" to R.drawable.ic_cr_stack,
        "HDR bracket" to R.drawable.ic_cr_hdr, "Graduated ND" to R.drawable.ic_cr_gnd, "Bloom filter" to R.drawable.ic_cr_bloom, "Mist filter" to R.drawable.ic_cr_mist, "Live ND" to R.drawable.ic_cr_nd,
        "Live composite" to R.drawable.ic_cr_comp, "Multiple exposure" to R.drawable.ic_cr_multi, "Multi exposure" to R.drawable.ic_cr_multi,
    )

    fun item(label: String): Int? = ITEM[label] ?: PREFIX.firstOrNull { label.startsWith(it.first) }?.second
}
