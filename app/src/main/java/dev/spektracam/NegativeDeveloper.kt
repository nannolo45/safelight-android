package dev.spektracam

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.opengl.GLSurfaceView
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

/**
 * 1.5.211 (moved out of [DevelopActivity]): plays or develops RAW video negatives through [renderer]. Every frame is
 * decoded into [texture], metered and exposed with its own recorded shutter and ISO, drawn with the renderer's look on
 * [view] (which must be on screen) and, when encoding, into a new film video with the negative's sound. One clip at a time.
 */
class NegativeDeveloper(private val context: Context, private val view: GLSurfaceView, private val renderer: FilmRenderer, private val texture: SurfaceTexture) {
    /** [uri]: the saved video (null when only played, not kept, or failed); [stopped]: [cancel] ended it early. */
    class Result(val uri: Uri?, val frames: Int, val stopped: Boolean, val error: String?) { val done get() = !stopped && error == null }

    private val drawLock = Object()
    @Volatile private var lastDrawn = Long.MIN_VALUE
    @Volatile private var cancelled = false

    init { renderer.onDrawn = { ts -> synchronized(drawLock) { lastDrawn = ts; drawLock.notifyAll() } } }

    /** Ends [run] after the frame it is at. */
    fun cancel() { cancelled = true }

    /** The look clips are drawn with, its table loaded before this returns. */
    suspend fun setLook(l: NegativeLook) {
        val lut = Luts.get(context, l.recipe.base, paper = l.recipe.paper)
        renderer.look = l.look(); renderer.diffuse = l.diffuse; renderer.setLut(lut)
    }

    /**
     * Plays [clip] at its own speed, or with [encode] develops it as fast as it goes into SFL_…_[title].mp4; with [keep]
     * false that file is deleted again (a measurement). A stopped development's half file stays in the gallery: its [Result.uri]
     * says which. [name]: the negative's display name, for its exposure file. [onProgress] (frames, total or 0) comes on a
     * worker thread. Returns once the file is finished.
     */
    suspend fun run(clip: Uri, name: String, title: String, encode: Boolean, keep: Boolean = true, onProgress: (Int, Int) -> Unit = { _, _ -> }): Result {
        cancelled = false
        // Once begun it always cleans up after itself, also when the page goes away ([cancel] is what ends it).
        return withContext(NonCancellable + Dispatchers.IO) {
            val saved = CompletableDeferred<Pair<Uri?, String?>>()
            var ex: MediaExtractor? = null
            var dec: MediaCodec? = null
            var surface: Surface? = null
            var rec: VideoRecorder? = null
            var error: String? = null
            var n = 0
            view.queueEvent { renderer.resetTemporal() }
            try {
                val exps = Exposures.load(File(NegativeLook.dir(context), "$name.txt"))
                val x = MediaExtractor().also { ex = it }
                x.setDataSource(context, clip, null)
                var vt = -1; var at = -1
                for (i in 0 until x.trackCount) {
                    val m = x.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (vt < 0 && m.startsWith("video/")) vt = i
                    if (at < 0 && m.startsWith("audio/")) at = i
                }
                check(vt >= 0) { "no video in the file" }
                val fmt = x.getTrackFormat(vt)
                val w = fmt.getInteger(MediaFormat.KEY_WIDTH); val h = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                val rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 90
                val fps = if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) fmt.getInteger(MediaFormat.KEY_FRAME_RATE) else 30
                val total = if (fmt.containsKey(MediaFormat.KEY_DURATION)) (fmt.getLong(MediaFormat.KEY_DURATION) * fps / 1_000_000L).toInt() else 0
                x.selectTrack(vt)
                val firstPts = x.sampleTime.coerceAtLeast(0L)
                renderer.setBufferSize(w, h)

                if (encode) {
                    val suffix = "_" + title.replace(Regex("[^A-Za-z0-9]+"), "").take(24)
                    val audio = if (at >= 0) VideoRecorder.AudioCopy(x.getTrackFormat(at)) { write -> copyAudio(clip, at, firstPts, write) } else null
                    val r = VideoRecorder(context, VideoMode(w, h, fps), Store(context).videoCodec == "hevc", "max",
                        false, false, rot, prefix = "SFL_", suffix = suffix, audioCopy = audio, keep = keep) { uri, err -> saved.complete(uri to err) }
                    r.start()
                    rec = r
                    val attached = java.util.concurrent.CountDownLatch(1)
                    var ok = false
                    view.queueEvent { ok = renderer.attachRecorder(r); attached.countDown() }
                    attached.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    check(ok) { "the encoder refused the surface" }
                }

                val d = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!).also { dec = it }
                surface = Surface(texture)
                d.configure(fmt, surface, null, 0)
                d.start()
                val info = MediaCodec.BufferInfo()
                val base = System.nanoTime()
                val wall0 = System.nanoTime()
                var inEos = false
                while (!cancelled) {
                    if (!inEos) {
                        val ii = d.dequeueInputBuffer(5_000)
                        if (ii >= 0) {
                            val buf = d.getInputBuffer(ii)!!
                            val sz = x.readSampleData(buf, 0)
                            if (sz < 0) { d.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true }
                            else { d.queueInputBuffer(ii, 0, sz, x.sampleTime, 0); x.advance() }
                        }
                    }
                    val oi = d.dequeueOutputBuffer(info, 5_000)
                    if (oi < 0) continue
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (info.size > 0 || !eos) {
                        val pts = info.presentationTimeUs
                        val ts = base + (pts - firstPts) * 1000
                        val k = exps.at(pts - firstPts)
                        if (k >= 0) {
                            renderer.noteFrame(ts, exps.exp[k].toDouble() * exps.iso[k], CamDecode.NEGATIVE)
                            renderer.sceneEv = AutoExposure.sceneEv(exps.exp[k], exps.iso[k], exps.f)
                            renderer.frameIso = exps.iso[k]
                        } else renderer.noteFrame(ts, 0.0, CamDecode.NEGATIVE)
                        if (!encode) {
                            val due = wall0 + (pts - firstPts) * 1000
                            val wait = (due - System.nanoTime()) / 1_000_000
                            if (wait > 0) Thread.sleep(minOf(wait, 200))
                        }
                        d.releaseOutputBuffer(oi, ts)
                        // Wait for this frame to be drawn (and, when encoding, encoded) before handing over the next.
                        synchronized(drawLock) {
                            val until = System.currentTimeMillis() + 600
                            while (lastDrawn != ts && System.currentTimeMillis() < until && !cancelled) drawLock.wait(50)
                        }
                        n++
                        if (n % 5 == 0) onProgress(n, total)
                    } else d.releaseOutputBuffer(oi, false)
                    if (eos) break
                }
            } catch (t: Throwable) {
                Log.e(TAG, "develop", t)
                error = t.message ?: t.toString()
            } finally {
                try { dec?.stop() } catch (_: Exception) {}
                try { dec?.release() } catch (_: Exception) {}
                try { ex?.release() } catch (_: Exception) {}
                rec?.let { r ->
                    val done = java.util.concurrent.CountDownLatch(1)
                    view.queueEvent { try { renderer.detachRecorder() } catch (_: Exception) {}; done.countDown() }
                    done.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    r.stop()
                }
                surface?.release()
            }
            val stopped = cancelled && error == null
            if (rec == null) return@withContext Result(null, n, stopped, error)
            val (uri, err) = saved.await()
            Result(uri, n, stopped, error ?: err.takeIf { uri == null && keep })
        }
    }

    /** Exposure per frame from the negative's side file: pts (µs) → exposure ns, ISO. */
    private class Exposures(val f: Float, val pts: LongArray, val exp: LongArray, val iso: IntArray) {
        fun at(ptsUs: Long): Int {
            if (pts.isEmpty()) return -1
            var lo = 0; var hi = pts.size - 1
            while (lo < hi) { val m = (lo + hi) / 2; if (pts[m] < ptsUs) lo = m + 1 else hi = m }
            return if (lo > 0 && kotlin.math.abs(pts[lo - 1] - ptsUs) < kotlin.math.abs(pts[lo] - ptsUs)) lo - 1 else lo
        }
        companion object {
            fun load(file: File): Exposures {
                val p = ArrayList<Long>(); val e = ArrayList<Long>(); val i = ArrayList<Int>()
                var f = 1.8f
                if (file.exists()) file.forEachLine { line ->
                    val t = line.trim().split(' ')
                    if (t[0] == "neg1") t.firstOrNull { it.startsWith("f=") }?.substring(2)?.toFloatOrNull()?.let { f = it }
                    else if (t.size >= 3) { p += t[0].toLong(); e += t[1].toLong(); i += t[2].toInt() }
                }
                return Exposures(f, p.toLongArray(), e.toLongArray(), i.toIntArray())
            }
        }
    }

    /** Every sound sample of [uri]'s track [track], timed from the first video frame. */
    private fun copyAudio(uri: Uri, track: Int, firstPts: Long, write: (ByteBuffer, MediaCodec.BufferInfo) -> Unit) {
        val ax = MediaExtractor()
        try {
            ax.setDataSource(context, uri, null)
            ax.selectTrack(track)
            val buf = ByteBuffer.allocateDirect(1 shl 20)
            while (true) {
                buf.clear()
                val n = ax.readSampleData(buf, 0)
                if (n < 0) break
                val t = ax.sampleTime - firstPts
                if (t >= 0) {
                    val flags = if (ax.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    write(buf, MediaCodec.BufferInfo().apply { set(0, n, t, flags) })
                }
                ax.advance()
            }
        } finally { ax.release() }
    }

    companion object { private const val TAG = "NegativeDeveloper" }
}
