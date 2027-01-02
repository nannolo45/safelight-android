package dev.spektracam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/**
 * 1.5.213: videos in the gallery's viewer: play, a seek bar, single frames back and forth, slower and faster, over and
 * over, and saving the frame shown as a picture. The moving picture lies over the still one in [photo] and takes its place.
 */
@SuppressLint("ViewConstructor")
class GalleryPlayer(private val c: Context, private val texture: TextureView, private val photo: GalleryPhotoView, private val saveFrame: (Long) -> Unit) {
    val view: LinearLayout
    private val play: ImageView
    private val seek: SeekBar
    private val time: TextView
    private val speedChip: TextView
    private val loopChip: TextView
    private var file: GalleryFile? = null
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var prepared = false
    private var startWhenReady = false
    private var w = 0; private var h = 0
    private var length = 0
    private var frameMs = 33.3
    private var speed = 1f
    private var loop = false
    /** Where a step or the seek bar went last; the player itself answers a little later. */
    private var target = -1.0

    private fun dp(v: Float) = Ui.dp(c, v)
    private fun icon(id: Int, what: String, onClick: () -> Unit) = ImageView(c).apply { set(id); scaleType = ImageView.ScaleType.CENTER; contentDescription = what; setOnClickListener { onClick() } }
    private fun ImageView.set(id: Int) = setImageDrawable(c.getDrawable(id)!!.mutate().apply { setTint(Ui.PAPER) })

    init {
        play = icon(R.drawable.ic_g_play, "Play") { if (player?.isPlaying == true) pause() else start() }
        time = Ui.label(c, "0:00", 12f, Ui.PAPER).apply { typeface = Ui.mono }
        seek = SeekBar(c).apply {
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT); thumbTintList = progressTintList; progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Ui.SOFT)
            contentDescription = "Place in the video"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) to(p.toDouble()) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) { target = -1.0 }
            })
        }
        speedChip = Ui.chip(c, "1×", false) { speed = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.size]; chips(); if (player?.isPlaying == true) applySpeed() }
        loopChip = Ui.chip(c, "Repeat", false) { loop = !loop; if (prepared) player?.isLooping = loop; chips() }
        view = Ui.vstack(c).apply {
            visibility = View.GONE
            addView(LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; addView(play, LinearLayout.LayoutParams(dp(48f), dp(48f))); addView(seek, LinearLayout.LayoutParams(0, dp(48f), 1f)); addView(time) }, Ui.matchWrap())
            addView(FlowLayout(c, dp(6f), dp(6f)).apply {
                addView(icon(R.drawable.ic_a_prev, "One frame back") { step(-1) }.apply { layoutParams = ViewGroup.LayoutParams(dp(44f), dp(36f)) })
                addView(icon(R.drawable.ic_a_next, "One frame on") { step(1) }.apply { layoutParams = ViewGroup.LayoutParams(dp(44f), dp(36f)) })
                for (x in listOf(speedChip, loopChip, Ui.chip(c, "Save this frame", false) { pause(); saveFrame(now().toLong()) })) addView(x)
            }, Ui.matchWrap())
        }
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, a: Int, b: Int) { surface = Surface(s); player?.setSurface(surface); if (prepared && player?.isPlaying == false) to(now()) }
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, a: Int, b: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean { player?.setSurface(null); surface?.release(); surface = null; return true }
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
    }

    private fun chips() {
        speedChip.text = when (speed) { 0.25f -> "¼×"; 0.5f -> "½×"; 2f -> "2×"; else -> "1×" }
        for ((v, on) in listOf(speedChip to (speed != 1f), loopChip to loop)) { v.background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f)); v.isSelected = on }
    }

    /** Gets [f] ready; it begins when Play is tapped. */
    fun load(f: GalleryFile) {
        stop(); file = f; length = f.durationMs.toInt(); seek.max = maxOf(1, length); show(0.0); chips()
        val p = MediaPlayer(); player = p
        try {
            p.setDataSource(c, f.uri)
            surface?.let { p.setSurface(it) }
            p.setOnVideoSizeChangedListener { _, a, b -> w = a; h = b; place() }
            p.setOnPreparedListener {
                if (player !== p) return@setOnPreparedListener
                prepared = true; length = p.duration; seek.max = maxOf(1, length); p.isLooping = loop
                texture.visibility = View.VISIBLE; texture.alpha = 0.01f; show(0.0)
                if (startWhenReady) start()
            }
            // Fully transparent, Android might not draw it at all and no picture would ever arrive.
            // The still stays until there is something to see.
            p.setOnInfoListener { _, what, _ -> if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) texture.alpha = 1f; false }
            p.setOnSeekCompleteListener { if (surface != null && target >= 0) texture.alpha = 1f }
            p.setOnCompletionListener { play.set(R.drawable.ic_g_play); play.contentDescription = Tr.t("Play"); show(length.toDouble()) }
            p.setOnErrorListener { _, a, b -> Log.w(TAG, "player $a $b"); stop(); Tr.toast(c, "This video can't be played here", android.widget.Toast.LENGTH_SHORT).show(); true }
            p.prepareAsync()
        } catch (e: Exception) { Log.w(TAG, "load ${f.name}", e); stop() }
        Thread {
            val r = MediaMetadataRetriever()
            val ms = try { r.setDataSource(c, f.uri); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toDoubleOrNull()?.takeIf { it > 0 }?.let { f.durationMs / it } } catch (e: Exception) { null } finally { r.release() }
            view.post { if (file == f) frameMs = ms?.takeIf { it in 2.0..200.0 } ?: 33.3 }
        }.start()
    }

    private fun start() {
        val p = player ?: file?.let { startWhenReady = true; load2(it); return } ?: return
        if (!prepared) { startWhenReady = true; return }
        target = -1.0; p.start(); applySpeed()
        // Some phones don't tell when the first frame is there.
        texture.postDelayed({ if (player === p) texture.alpha = 1f }, 400)
        play.set(R.drawable.ic_g_pause); play.contentDescription = Tr.t("Pause")
        view.removeCallbacks(tick); view.post(tick)
    }
    private fun load2(f: GalleryFile) { load(f); startWhenReady = true }

    private fun applySpeed() = try { player?.let { it.playbackParams = it.playbackParams.setSpeed(speed) } } catch (e: Exception) { Log.w(TAG, "speed", e) }

    private val tick = object : Runnable { override fun run() { val p = player ?: return; if (!prepared) return; if (target < 0) show(p.currentPosition.toDouble()); if (p.isPlaying) view.postDelayed(this, 100) } }

    fun pause() {
        startWhenReady = false
        player?.takeIf { prepared && it.isPlaying }?.pause()
        play.set(R.drawable.ic_g_play); play.contentDescription = Tr.t("Play")
    }

    private fun now(): Double = if (target >= 0) target else if (prepared) player?.currentPosition?.toDouble() ?: 0.0 else 0.0

    private fun to(ms: Double) { target = ms.coerceIn(0.0, length.toDouble()); if (prepared) player?.seekTo(target.toLong(), MediaPlayer.SEEK_CLOSEST); show(target) }

    private fun step(n: Int) { pause(); to(now() + n * frameMs) }

    private fun show(ms: Double) { seek.progress = ms.toInt(); time.text = GalleryShots.clock(ms.toLong()) + " / " + GalleryShots.clock(length.toLong()) }

    /** Puts the moving picture exactly where the still one is. */
    fun place() {
        if (w <= 0 || h <= 0 || photo.width == 0) return
        val r = photo.place(w, h)
        val lw = r.width().toInt(); val lh = r.height().toInt()
        val lp = texture.layoutParams as FrameLayout.LayoutParams
        if (lp.width != lw || lp.height != lh) { lp.width = lw; lp.height = lh; texture.layoutParams = lp }
        texture.translationX = r.left; texture.translationY = r.top
    }

    fun stop() {
        view.removeCallbacks(tick)
        player?.let { it.setOnErrorListener(null); it.release() }
        player = null; prepared = false; startWhenReady = false; target = -1.0; w = 0; h = 0; file = null
        texture.visibility = View.GONE
        play.set(R.drawable.ic_g_play)
    }
    fun release() = stop()

    companion object { private const val TAG = "GalleryPlayer"; private val SPEEDS = listOf(1f, 0.5f, 0.25f, 2f) }
}
