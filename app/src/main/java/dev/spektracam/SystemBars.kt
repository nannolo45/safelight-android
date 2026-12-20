package dev.spektracam

import android.app.Activity
import android.graphics.Color
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController

/**
 * The system bars (1.2.9). With 3-button navigation the button bar used to sit on top of the shutter row.
 * Every screen now draws edge to edge on every Android version and keeps its content inside the space the bars
 * leave: the window's content is padded by the navigation bar (bottom, or the side in landscape), the status bar
 * when shown, the camera cutout and the keyboard. With gesture navigation the bottom inset is just the thin
 * handle, so the layout barely moves.
 */
object SystemBars {
    private val TYPES = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()

    /** Call in onCreate (from [Themes.apply]); [onChange] runs when the padding changes. */
    fun apply(a: Activity, onChange: (() -> Unit)? = null) {
        val w = a.window
        w.setDecorFitsSystemWindows(false)
        @Suppress("DEPRECATION") run {
            w.navigationBarColor = Color.TRANSPARENT
            w.statusBarColor = Color.TRANSPARENT
        }
        w.isNavigationBarContrastEnforced = false
        // Dark button icons on the light themes (the shoot screen is always dark).
        val light = !Themes.current.dark
        w.insetsController?.setSystemBarsAppearance(
            if (light) WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS else 0, WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        val content = a.findViewById<View>(android.R.id.content) ?: return
        if (onChange != null) content.setTag(R.id.bars_attached, onChange)
        else if (content.getTag(R.id.bars_attached) == null) content.setTag(R.id.bars_attached, Unit)
        content.setOnApplyWindowInsetsListener { v, ins ->
            val b = ins.getInsets(TYPES)
            val ime = ins.getInsets(WindowInsets.Type.ime())
            val changed = v.paddingLeft != b.left || v.paddingTop != b.top || v.paddingRight != b.right || v.paddingBottom != maxOf(b.bottom, ime.bottom)
            v.setPadding(b.left, b.top, b.right, maxOf(b.bottom, ime.bottom))
            if (changed) @Suppress("UNCHECKED_CAST") (v.getTag(R.id.bars_attached) as? () -> Unit)?.let { cb -> v.post(cb) }
            WindowInsets.CONSUMED
        }
        content.requestApplyInsets()
    }

    /** Height left for the screen's content: the window minus the bars and cutout above and below it. */
    fun usableHeight(a: Activity): Int {
        val content = a.findViewById<View>(android.R.id.content)
        if (content != null && content.height > 0) return content.height - content.paddingTop - content.paddingBottom
        return try {
            val m = a.windowManager.currentWindowMetrics
            val b = m.windowInsets.getInsets(TYPES)
            m.bounds.height() - b.top - b.bottom
        } catch (e: Exception) { a.resources.displayMetrics.heightPixels }
    }
}
