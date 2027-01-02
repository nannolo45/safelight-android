package dev.spektracam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * One recording: a hardware video encoder whose input surface the film renderer draws into, AAC sound from the
 * microphones, and an MP4 in Movies/Safelight. Timestamps: the camera's frame times and the microphone's are both
 * brought to CLOCK_MONOTONIC, so sound stays in sync whichever clock the camera uses.
 */
class VideoRecorder(
    private val context: Context,
    val mode: VideoMode,
    wantHevc: Boolean,
    quality: String,
    withAudio: Boolean,
    /** High-speed modes: play back at 30 fps (slowed down) instead of in real time. */
    val slowMo: Boolean,
    private val orientationHint: Int,
    /** 1.5.27: file name start (SFL_ = film video, SFN_ = RAW video negative) and an optional ending (the look). */
    private val prefix: String = "SFL_",
    private val suffix: String = "",
    /** 1.5.27: sound copied from another file (a developed negative keeps its own sound) instead of the microphones. */
    private val audioCopy: AudioCopy? = null,
    /** 1.5.122: frame averaging: this many camera frames blended into each recorded one (60 fps → 30). */
    val blend: Int = 1,
    /** 1.5.208: false = the battery test's clip: it is deleted once finished and never shows in the gallery. */
    private val keep: Boolean = true,
    private val onDone: (uri: Uri?, error: String?) -> Unit,
) {
    /** Sound to copy: its format, and a function that hands every sample (time from the clip's start) to a writer. */
    class AudioCopy(val format: MediaFormat, val copy: (write: (ByteBuffer, MediaCodec.BufferInfo) -> Unit) -> Unit)
    /** Display name of the file, once started. */
    var displayName = ""
        private set
    val playFps = if (slowMo && mode.highSpeed) 30 else mode.fps / blend.coerceAtLeast(1)
    lateinit var mime: String
        private set
    var bitrate = 0
        private set
    lateinit var inputSurface: Surface
        private set
    /** Which encoder and settings were tried, and what each answered (shown in Camera info). */
    var diag = ""
        private set
    private val wantHevc = wantHevc
    private val quality = quality

    private lateinit var codec: MediaCodec
    private val thread = HandlerThread("video-enc").also { it.start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(context.mainLooper)

    private var uri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null
    private var muxer: MediaMuxer? = null
    private val lock = Object()
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxing = false
    private var videoDone = false
    private var withAudio = withAudio
    private var audioDone = !withAudio
    private var finished = false
    private var samples = 0
    private var error: String? = null
    /** Audio samples that arrived before the muxer started: (data, info). */
    private val early = ArrayList<Pair<ByteArray, MediaCodec.BufferInfo>>()
    /**
     * 1.5.99 (Tom: a "+ RAW" film clip showed a still and wouldn't play): video that the encoder made before the muxer
     * could start (it waits for the sound's format, slow when two recorders share the microphone) was dropped, so the
     * file's video began 0.86 s late behind an empty edit, which the phone's player won't play. Kept here instead.
     */
    private val earlyVideo = ArrayList<Pair<ByteArray, MediaCodec.BufferInfo>>()

    /** First video frame, CLOCK_MONOTONIC ns; −1 until the first frame. */
    @Volatile private var t0 = -1L
    /** 1.5.124: the first frame's time (CLOCK_MONOTONIC ns), −1 before it; the Gyroflow log starts there. */
    val clipStartMono: Long get() = t0
    /** camera clock − monotonic clock, decided at the first frame. */
    @Volatile private var camToMono = 0L
    private var lastPts = -1L
    @Volatile var frames = 0
        private set

    @Volatile private var audioRun = false
    private var audioThread: Thread? = null

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) {}
        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, bi: MediaCodec.BufferInfo) {
            try {
                val buf = c.getOutputBuffer(index)
                if (buf != null && bi.size > 0 && bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    synchronized(lock) {
                        if (muxing) { muxer!!.writeSampleData(videoTrack, buf, bi); samples++; note(bi) }
                        else if (earlyVideo.size < 240) {
                            val b = ByteArray(bi.size); buf.position(bi.offset); buf.get(b)
                            earlyVideo += b to MediaCodec.BufferInfo().apply { set(0, bi.size, bi.presentationTimeUs, bi.flags) }
                        }
                    }
                }
                c.releaseOutputBuffer(index, false)
            } catch (e: Exception) { Log.e(TAG, "video write", e); error = error ?: e.message }
            if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { synchronized(lock) { videoDone = true }; maybeFinish() }
        }
        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "encoder error", e); error = "Encoder error: ${e.diagnosticInfo}"
            synchronized(lock) { videoDone = true }; maybeFinish()
        }
        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
            synchronized(lock) { videoTrack = muxer?.addTrack(format) ?: -1; maybeStartMuxer() }
        }
    }

    /**
     * The encoder settings, richest first. Phones refuse different keys (the Find X3 Neo answered 0x80001001 to the
     * first build's single attempt), so each encoder is tried with fewer and fewer of the optional ones.
     * 0 = everything; 1 = no profile, no colour description; 2 = also no priority / operating rate / bitrate mode.
     */
    private fun format(mimeType: String, info: MediaCodecInfo, bps: Int, level: Int) = MediaFormat.createVideoFormat(mimeType, mode.w, mode.h).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bps)
        setInteger(MediaFormat.KEY_FRAME_RATE, playFps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        if (level <= 1) {
            if (info.getCapabilitiesForType(mimeType).encoderCapabilities?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            // Real-time priority, clocked for the capture rate (needed for 60 fps and above).
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, mode.fps)
        }
        if (level == 0) {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
    }

    /** Try every suitable encoder with every settings level until one configures and starts. */
    private fun openEncoder() {
        val hevc = MediaFormat.MIMETYPE_VIDEO_HEVC
        val avc = MediaFormat.MIMETYPE_VIDEO_AVC
        val candidates = (if (wantHevc) VideoCaps.encodersFor(hevc, mode.w, mode.h, mode.fps).map { hevc to it } else emptyList()) +
            VideoCaps.encodersFor(avc, mode.w, mode.h, mode.fps).map { avc to it }
        if (candidates.isEmpty()) throw IllegalStateException("No encoder for ${mode.label}")
        val log = StringBuilder()
        for ((m, info) in candidates) {
            val maxBps = info.getCapabilitiesForType(m).videoCapabilities?.bitrateRange?.upper ?: Int.MAX_VALUE
            val bps = VideoPlan.bitrate(mode.w, mode.h, playFps, m == hevc, quality, maxBps)
            for (level in 0..2) {
                var c: MediaCodec? = null
                var surf: Surface? = null
                var step = "create"
                try {
                    c = MediaCodec.createByCodecName(info.name)
                    c.setCallback(callback, handler)
                    step = "configure"
                    c.configure(format(m, info, bps, level), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    step = "surface"
                    surf = c.createInputSurface()
                    step = "start"
                    c.start()
                    codec = c; inputSurface = surf; mime = m; bitrate = bps
                    log.append("${info.name} settings $level: ok, ${bps / 1_000_000} Mbit/s")
                    diag = log.toString()
                    return
                } catch (e: Exception) {
                    val why = (e as? MediaCodec.CodecException)?.diagnosticInfo ?: e.message
                    Log.w(TAG, "${info.name} level $level failed at $step", e)
                    log.append("${info.name} settings $level: $step failed ($why)\n")
                    try { surf?.release() } catch (_: Exception) {}
                    try { c?.release() } catch (_: Exception) {}
                }
            }
        }
        diag = log.toString().trim()
        throw IllegalStateException("no encoder accepted ${mode.label}")
    }

    /** Create the file, start the encoder (and the microphones). Throws if no encoder takes this mode; [diag] says why. */
    fun start() {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            displayName = "$prefix$stamp$suffix.mp4"
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Safelight")
            put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val u = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException("Couldn't create the video file")
        uri = u
        try {
            pfd = context.contentResolver.openFileDescriptor(u, "rw")
            muxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply { setOrientationHint(orientationHint) }
            audioCopy?.let { audioTrack = muxer!!.addTrack(it.format) }
            openEncoder()
        } catch (e: Exception) {
            // Leave nothing behind: no half-made file, no thread.
            try { muxer?.release() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            try { context.contentResolver.delete(u, null, null) } catch (_: Exception) {}
            thread.quitSafely()
            throw e
        }
        if (withAudio) startAudio()
    }

    /**
     * Presentation time (ns, for eglPresentationTimeANDROID) of a camera frame with timestamp [camTs], or −1 to skip it
     * (the same frame drawn again, or time going backwards). Called on the GL thread.
     */
    @Volatile private var clockCheck = false
    /** 1.5.76: the camera was switched mid-clip: check the new camera's clock on its first frame (the clip's start stays). */
    fun newCamera() { clockCheck = true }

    fun frameTime(camTs: Long): Long {
        if (clockCheck && t0 >= 0) {
            clockCheck = false
            val mono = System.nanoTime()
            val boot = SystemClock.elapsedRealtimeNanos()
            camToMono = if (abs(camTs - boot) < abs(camTs - mono)) boot - mono else 0L
        }
        if (t0 < 0) {
            // Which clock is the camera on? Whichever is nearer now (realtime includes deep sleep, monotonic doesn't).
            val mono = System.nanoTime()
            val boot = SystemClock.elapsedRealtimeNanos()
            camToMono = if (abs(camTs - boot) < abs(camTs - mono)) boot - mono else 0L
            t0 = camTs - camToMono
        }
        val pts = VideoPlan.ptsUs(camTs - camToMono, t0, mode.fps, playFps, slowMo && mode.highSpeed)
        if (pts <= lastPts) return -1
        lastPts = pts
        frames++
        return pts * 1000
    }

    /** Stop: the renderer must already have stopped drawing into [inputSurface]. Finishes in the background; [onDone] follows. */
    fun stop() {
        audioRun = false
        handler.post {
            try { codec.signalEndOfInputStream() } catch (e: Exception) { Log.w(TAG, "eos", e); synchronized(lock) { videoDone = true }; maybeFinish() }
        }
        // A stuck encoder must not leave the file pending forever.
        handler.postDelayed({ synchronized(lock) { videoDone = true; audioDone = true }; maybeFinish() }, 4000)
    }

    private var held = 0; private var heldFrom = -1L; private var heldTo = -1L
    private fun note(bi: MediaCodec.BufferInfo) { held++; if (heldFrom < 0) heldFrom = bi.presentationTimeUs; heldTo = maxOf(heldTo, bi.presentationTimeUs) }
    /** 1.5.210: frames a second in the file itself so far (battery test); 0 while it has none. */
    val fileRate: Double get() = synchronized(lock) { if (held > 1 && heldTo > heldFrom) (held - 1) * 1e6 / (heldTo - heldFrom) else 0.0 }

    private fun maybeStartMuxer() {
        if (muxing || videoTrack < 0 || (withAudio && audioTrack < 0)) return
        muxer!!.start()
        muxing = true
        for ((data, bi) in earlyVideo) { muxer!!.writeSampleData(videoTrack, ByteBuffer.wrap(data), bi); samples++; note(bi) }
        earlyVideo.clear()
        for ((data, bi) in early) writeAudio(ByteBuffer.wrap(data), bi)
        early.clear()
    }

    private fun maybeFinish() {
        synchronized(lock) {
            if (finished || !videoDone || !audioDone) return
            finished = true
        }
        handler.post {
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
            try { inputSurface.release() } catch (_: Exception) {}
            var ok = false
            synchronized(lock) {
                val ac = audioCopy
                if (ac != null && muxing && audioTrack >= 0) try {
                    ac.copy { buf, bi -> muxer!!.writeSampleData(audioTrack, buf, bi) }
                } catch (e: Exception) { Log.w(TAG, "audio copy", e) }
                try { if (muxing) { muxer?.stop(); ok = samples > 0 } } catch (e: Exception) { Log.e(TAG, "muxer stop", e); error = error ?: "Couldn't finish the file" }
                try { muxer?.release() } catch (_: Exception) {}
            }
            try { pfd?.close() } catch (_: Exception) {}
            val u = uri
            if (u != null) {
                if (ok && keep) context.contentResolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                if (ok && keep) saveWav()
                else try { context.contentResolver.delete(u, null, null) } catch (_: Exception) {}
            }
            val err = if (ok) null else error ?: "Nothing was recorded"
            main.post { onDone(if (ok && keep) u else null, err) }
            thread.quitSafely()
        }
    }

    // ---------- sound ----------

    /** 1.5.122: uncompressed sound (pref audioWav): raw PCM teed to a cache file, saved as a WAV beside the clip. */
    private var pcm: java.io.OutputStream? = null
    private var pcmFile: java.io.File? = null
    @Volatile private var pcmStartNs = -1L
    private var pcmRate = 48_000
    private var pcmChannels = 2

    /** Writes the WAV (Documents/Safelight/<clip>.wav), starting where the clip starts. */
    private fun saveWav() {
        val f = pcmFile ?: return
        try {
            try { audioThread?.join(2000) } catch (_: Exception) {}
            pcm?.close(); pcm = null
            val frameBytes = 2 * pcmChannels
            // Samples before the first video frame are cut; a late start is padded with silence.
            val offFrames = if (t0 >= 0 && pcmStartNs >= 0) (t0 - pcmStartNs) * pcmRate / 1_000_000_000L else 0L
            val skip = if (offFrames > 0) offFrames * frameBytes else 0L
            val pad = if (offFrames < 0) -offFrames * frameBytes else 0L
            val dataLen = (f.length() - skip).coerceAtLeast(0) + pad
            val name = displayName.substringBeforeLast('.') + ".wav"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "audio/x-wav")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/Safelight")
            }
            val u = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values) ?: return
            context.contentResolver.openOutputStream(u)?.use { out ->
                val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                h.put("RIFF".toByteArray()).putInt((36 + dataLen).toInt()).put("WAVE".toByteArray())
                h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(pcmChannels.toShort()).putInt(pcmRate)
                    .putInt(pcmRate * frameBytes).putShort(frameBytes.toShort()).putShort(16)
                h.put("data".toByteArray()).putInt(dataLen.toInt())
                out.write(h.array())
                if (pad > 0) out.write(ByteArray(pad.toInt()))
                java.io.FileInputStream(f).use { inp -> inp.skip(skip); inp.copyTo(out, 1 shl 16) }
            }
        } catch (e: Exception) { Log.w(TAG, "wav", e) } finally { f.delete(); pcmFile = null }
    }

    /** The microphone source and channels actually opened ("source/channels"), for Camera info. */
    var micUsed = ""
    @SuppressLint("MissingPermission")
    private fun startAudio() {
        val rate = 48_000
        val stereo = AudioFormat.CHANNEL_IN_STEREO
        val minBuf = AudioRecord.getMinBufferSize(rate, stereo, AudioFormat.ENCODING_PCM_16BIT)
        // 1.5.122 (Tom: none of the phone's processing): the microphone source chosen in Settings › Video (default
        // Unprocessed: no noise reduction or automatic level), then the camcorder source, stereo first, then mono.
        val want = MicSource.of(context.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getString("micSource", null))
        var rec: AudioRecord? = null
        loop@ for (src in listOf(want.source, MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.MIC).distinct())
            for (mask in listOf(stereo, AudioFormat.CHANNEL_IN_MONO)) {
                val mb = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(minBuf)
                rec = try {
                    AudioRecord(src, rate, mask, AudioFormat.ENCODING_PCM_16BIT, maxOf(mb * 4, 32768)).let { r -> if (r.state == AudioRecord.STATE_INITIALIZED) r else { r.release(); null } }
                } catch (e: Exception) { null }
                if (rec != null) { micUsed = "$src/${if (mask == stereo) 2 else 1}"; break@loop }
            }
        if (rec == null) { Log.w(TAG, "no microphone"); synchronized(lock) { audioDone = true; withAudio = false; if (muxer != null) maybeStartMuxer() }; return }
        val channels = rec.channelCount
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, if (channels == 2) 256_000 else 160_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        audioRun = true
        audioThread = Thread({ audioLoop(rec, enc, rate, channels) }, "audio").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    private fun audioLoop(rec: AudioRecord, enc: MediaCodec, rate: Int, channels: Int) {
        pcmRate = rate; pcmChannels = channels
        if (keep && context.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getBoolean("audioWav", false)) try {
            pcmFile = java.io.File(context.cacheDir, "rec_${System.nanoTime()}.pcm").also { pcm = java.io.BufferedOutputStream(java.io.FileOutputStream(it), 1 shl 16) }
        } catch (e: Exception) { Log.w(TAG, "pcm file", e) }
        val bytesPerFrame = 2 * channels
        var framesRead = 0L
        val ts = AudioTimestamp()
        val bi = MediaCodec.BufferInfo()
        try {
            enc.start()
            rec.startRecording()
            var eosSent = false
            var eosOut = false
            while (!eosOut) {
                if (!eosSent) {
                    val idx = enc.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val buf = enc.getInputBuffer(idx)!!
                        buf.clear()
                        val n = rec.read(buf, minOf(buf.capacity(), 4096 * bytesPerFrame))
                        // Time of the first frame in this chunk, on CLOCK_MONOTONIC.
                        val ptsNs = if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS)
                            ts.nanoTime + (framesRead - ts.framePosition) * 1_000_000_000L / rate
                        else System.nanoTime() - (n / bytesPerFrame).toLong() * 1_000_000_000L / rate
                        if (n > 0) {
                            // 1.5.122: uncompressed sound: the same samples, kept as they are for the WAV.
                            pcm?.let { o -> if (pcmStartNs < 0) pcmStartNs = ptsNs; val arr = ByteArray(n); buf.position(0); buf.get(arr, 0, n); o.write(arr) }
                        }
                        if (n > 0) framesRead += n / bytesPerFrame
                        if (!audioRun) {
                            enc.queueInputBuffer(idx, 0, maxOf(n, 0), ptsNs / 1000, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eosSent = true
                        } else enc.queueInputBuffer(idx, 0, maxOf(n, 0), ptsNs / 1000, 0)
                    }
                }
                while (true) {
                    val o = enc.dequeueOutputBuffer(bi, if (eosSent) 10_000 else 0)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(lock) { audioTrack = muxer?.addTrack(enc.outputFormat) ?: -1; maybeStartMuxer() }
                    } else if (o >= 0) {
                        val out = enc.getOutputBuffer(o)!!
                        if (bi.size > 0 && bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val flags = bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()
                            synchronized(lock) {
                                if (muxing) writeAudio(out, MediaCodec.BufferInfo().apply { set(bi.offset, bi.size, bi.presentationTimeUs, flags) })
                                else if (early.size < 400) {
                                    val b = ByteArray(bi.size); out.position(bi.offset); out.get(b)
                                    early += b to MediaCodec.BufferInfo().apply { set(0, bi.size, bi.presentationTimeUs, flags) }
                                }
                            }
                        }
                        enc.releaseOutputBuffer(o, false)
                        if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { eosOut = true; break }
                    } else if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (eosSent) continue
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "audio", e)
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
            try { enc.stop() } catch (_: Exception) {}
            enc.release()
            synchronized(lock) { audioDone = true }
            maybeFinish()
        }
    }

    /** Write one AAC frame (lock held), relative to the first video frame; sound before it is dropped. */
    private fun writeAudio(buf: ByteBuffer, bi: MediaCodec.BufferInfo) {
        val start = t0
        if (start < 0 || audioTrack < 0) return
        val rel = bi.presentationTimeUs - start / 1000
        if (rel < 0) return
        val info = MediaCodec.BufferInfo().apply { set(bi.offset, bi.size, rel, bi.flags) }
        try { muxer!!.writeSampleData(audioTrack, buf, info); samples++ } catch (e: Exception) { Log.w(TAG, "audio write", e) }
    }

    companion object { private const val TAG = "VideoRecorder" }
}

/** 1.5.122 (from the Unspektrawesome review): which of Android's microphone sources records the sound. */
enum class MicSource(val key: String, val label: String, val source: Int) {
    UNPROCESSED("unprocessed", "Unprocessed", MediaRecorder.AudioSource.UNPROCESSED),
    CAMCORDER("camcorder", "Camcorder", MediaRecorder.AudioSource.CAMCORDER),
    STANDARD("mic", "Standard", MediaRecorder.AudioSource.MIC),
    PERFORMANCE("performance", "Live music", MediaRecorder.AudioSource.VOICE_PERFORMANCE);
    companion object { fun of(k: String?) = entries.firstOrNull { it.key == k } ?: UNPROCESSED }
}
