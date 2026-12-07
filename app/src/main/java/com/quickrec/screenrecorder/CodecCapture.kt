package com.quickrec.screenrecorder

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import android.view.Surface
import android.annotation.TargetApi
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pipeline that can record the phone's own sound (Android 10+), optionally mixed with the mic.
 *
 *   screen  -> VirtualDisplay -> Surface -> H.264 encoder --\
 *   phone sound (AudioPlaybackCapture) --\                   >-- MediaMuxer -> .mp4
 *   microphone (optional) ---------------->  mix -> AAC  --/
 */
@TargetApi(29)
@SuppressLint("MissingPermission") // RECORD_AUDIO is checked by RecorderService before we get here
class CodecCapture(
    projection: MediaProjection,
    width: Int, height: Int, fps: Int, bitrate: Int,
    fd: FileDescriptor?, path: String?,
    encoderName: String?,
    internalAudio: Boolean, mic: Boolean,
) : Capture {

    private val muxer: MediaMuxer =
        if (fd != null) MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        else MediaMuxer(path!!, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

    private var video: MediaCodec? = null
    private var audio: MediaCodec? = null
    private var playbackRec: AudioRecord? = null
    private var micRec: AudioRecord? = null
    override lateinit var surface: Surface
        private set

    // muxer state (guarded by lock)
    private val lock = Any()
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    private var videoSamples = 0
    private val pending = ArrayList<Pending>()
    private class Pending(val isVideo: Boolean, val data: ByteBuffer, val info: MediaCodec.BufferInfo)

    @Volatile private var running = false
    @Volatile private var stopRequestedNs = 0L
    private var startNs = 0L
    private var lastVideoPts = -1L
    private var lastAudioPts = -1L
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null
    private var released = false

    init {
        try {
            val vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                // keep producing frames when the screen doesn't change
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / fps)
            }
            val v = if (encoderName != null) MediaCodec.createByCodecName(encoderName)
            else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            video = v
            v.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = v.createInputSurface()
            v.start()

            if (internalAudio || mic) {
                val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
                }
                val a = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                audio = a
                a.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

                if (internalAudio) playbackRec = buildPlaybackRecord(projection)
                if (mic) micRec = buildMicRecord()
            }
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    private fun buildPlaybackRecord(projection: MediaProjection): AudioRecord {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(min, 8192) * 4)
            .setAudioPlaybackCaptureConfig(config)
            .build()
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "Phone sound capture is not available" }
        return rec
    }

    private fun buildMicRecord(): AudioRecord {
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(min, 4096) * 4)
            .build()
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "Microphone is not available" }
        return rec
    }

    // ------------------------------------------------------------------ run

    override fun start() {
        startNs = System.nanoTime()
        running = true
        audio?.start()
        playbackRec?.startRecording()
        micRec?.startRecording()
        videoThread = Thread({ videoLoop() }, "rec-video").also { it.start() }
        if (audio != null) audioThread = Thread({ audioLoop() }, "rec-audio").also { it.start() }
    }

    private fun videoLoop() {
        val v = video ?: return
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val idx = v.dequeueOutputBuffer(info, 10_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    addTrack(true, v.outputFormat)
                } else if (idx >= 0) {
                    val buf = v.getOutputBuffer(idx)
                    if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        var pts = maxOf(0L, info.presentationTimeUs - startNs / 1000)
                        if (pts <= lastVideoPts) pts = lastVideoPts + 1
                        lastVideoPts = pts
                        info.presentationTimeUs = pts
                        write(true, buf, info)
                    }
                    v.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } else if (!running && System.nanoTime() - stopRequestedNs > 2_000_000_000L) {
                    break // encoder never sent end-of-stream; give up
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "video loop", e)
        }
    }

    private fun audioLoop() {
        val a = audio ?: return
        val chunkFrames = 1024
        val chunk = chunkFrames * 2                       // stereo samples
        val sources = ArrayList<Fifo>()
        val pFifo = playbackRec?.let { Fifo(RATE * 2).also(sources::add) }
        val mFifo = micRec?.let { Fifo(RATE * 2).also(sources::add) }
        val tmp = ShortArray(4096)
        val tmpMono = ShortArray(2048)
        val mixA = ShortArray(chunk)
        val mixB = ShortArray(chunk)
        val out = ShortArray(chunk)
        var produced = 0L                                 // frames sent to the encoder
        val info = MediaCodec.BufferInfo()

        try {
            while (running) {
                var got = false
                playbackRec?.let {
                    val r = it.read(tmp, 0, tmp.size, AudioRecord.READ_NON_BLOCKING)
                    if (r > 0) { pFifo!!.write(tmp, r); got = true }
                }
                micRec?.let {
                    val r = it.read(tmpMono, 0, tmpMono.size, AudioRecord.READ_NON_BLOCKING)
                    if (r > 0) {
                        for (i in 0 until r) { tmp[2 * i] = tmpMono[i]; tmp[2 * i + 1] = tmpMono[i] }
                        mFifo!!.write(tmp, r * 2); got = true
                    }
                }

                val elapsed = (System.nanoTime() - startNs) / 1000 * RATE / 1_000_000
                val ready = sources.all { it.size >= chunk } && produced <= elapsed + RATE / 5
                // Source is silent / not delivering (e.g. nothing playing): fill with silence
                // so audio stays in sync with the video.
                val late = elapsed - produced > chunkFrames + RATE / 10

                if (ready || late) {
                    java.util.Arrays.fill(out, 0)
                    if (pFifo != null) { java.util.Arrays.fill(mixA, 0); pFifo.take(mixA, chunk) }
                    if (mFifo != null) { java.util.Arrays.fill(mixB, 0); mFifo.take(mixB, chunk) }
                    for (i in 0 until chunk) {
                        var s = 0
                        if (pFifo != null) s += mixA[i]
                        if (mFifo != null) s += mixB[i]
                        out[i] = s.coerceIn(-32768, 32767).toShort()
                    }
                    feedAudio(a, out, chunk, produced * 1_000_000 / RATE)
                    produced += chunkFrames
                } else if (!got) {
                    Thread.sleep(5)
                }
                drainAudio(a, info, false)
            }
            // end of stream
            val idx = a.dequeueInputBuffer(100_000)
            if (idx >= 0) a.queueInputBuffer(idx, 0, 0, produced * 1_000_000 / RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drainAudio(a, info, true)
        } catch (e: Exception) {
            Log.e(TAG, "audio loop", e)
        }
    }

    private fun feedAudio(a: MediaCodec, pcm: ShortArray, count: Int, ptsUs: Long) {
        val idx = a.dequeueInputBuffer(20_000)
        if (idx < 0) return // encoder busy: drop this chunk
        val b = a.getInputBuffer(idx) ?: return
        b.clear()
        val n = minOf(count, b.capacity() / 2)
        b.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, 0, n)
        a.queueInputBuffer(idx, 0, n * 2, ptsUs, 0)
    }

    private fun drainAudio(a: MediaCodec, info: MediaCodec.BufferInfo, untilEos: Boolean) {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (true) {
            val idx = a.dequeueOutputBuffer(info, if (untilEos) 10_000 else 0)
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                addTrack(false, a.outputFormat)
            } else if (idx >= 0) {
                val buf = a.getOutputBuffer(idx)
                if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    if (info.presentationTimeUs <= lastAudioPts) info.presentationTimeUs = lastAudioPts + 1
                    lastAudioPts = info.presentationTimeUs
                    write(false, buf, info)
                }
                a.releaseOutputBuffer(idx, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            } else if (!untilEos || System.nanoTime() > deadline) {
                return
            }
        }
    }

    // ------------------------------------------------------------------ muxer

    private fun addTrack(isVideo: Boolean, format: MediaFormat) = synchronized(lock) {
        if (muxerStarted) return@synchronized
        if (isVideo) videoTrack = muxer.addTrack(format) else audioTrack = muxer.addTrack(format)
        if (videoTrack >= 0 && (audio == null || audioTrack >= 0)) {
            muxer.start()
            muxerStarted = true
            for (p in pending) writeLocked(p.isVideo, p.data, p.info)
            pending.clear()
        }
    }

    private fun write(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) = synchronized(lock) {
        if (muxerStarted) {
            writeLocked(isVideo, buf, info)
        } else if (pending.size < 500) {
            // other track not ready yet: keep a copy (this is only the first instants)
            buf.position(info.offset); buf.limit(info.offset + info.size)
            val copy = ByteBuffer.allocateDirect(info.size).put(buf)
            copy.flip()
            val ci = MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
            pending.add(Pending(isVideo, copy, ci))
        }
    }

    private fun writeLocked(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        muxer.writeSampleData(if (isVideo) videoTrack else audioTrack, buf, info)
        if (isVideo) videoSamples++
    }

    // ------------------------------------------------------------------ stop

    override fun stop(): Boolean {
        stopRequestedNs = System.nanoTime()
        running = false
        runCatching { playbackRec?.stop() }
        runCatching { micRec?.stop() }
        audioThread?.join(3000)
        runCatching { video?.signalEndOfInputStream() }
        videoThread?.join(3000)

        var ok = synchronized(lock) { muxerStarted && videoSamples > 0 }
        if (synchronized(lock) { muxerStarted }) {
            try { muxer.stop() } catch (e: Exception) { Log.w(TAG, "muxer.stop", e); ok = false }
        }
        release()
        return ok
    }

    override fun release() {
        if (released) return
        released = true
        running = false
        runCatching { video?.stop() }
        runCatching { video?.release() }
        runCatching { audio?.stop() }
        runCatching { audio?.release() }
        runCatching { playbackRec?.release() }
        runCatching { micRec?.release() }
        runCatching { if (::surface.isInitialized) surface.release() }
        runCatching { muxer.release() }
    }

    /** Small FIFO of interleaved stereo samples. Drops the oldest data if it overflows. */
    private class Fifo(capacity: Int) {
        private val data = ShortArray(capacity)
        var size = 0
            private set

        fun write(src: ShortArray, n: Int) {
            if (size + n > data.size) {
                val drop = size + n - data.size
                System.arraycopy(data, drop, data, 0, size - drop)
                size -= drop
            }
            System.arraycopy(src, 0, data, size, n)
            size += n
        }

        fun take(dst: ShortArray, n: Int): Int {
            val k = minOf(n, size)
            System.arraycopy(data, 0, dst, 0, k)
            System.arraycopy(data, k, data, 0, size - k)
            size -= k
            return k
        }
    }

    companion object {
        private const val TAG = "CodecCapture"
        const val RATE = 48_000

        val supported: Boolean get() = Build.VERSION.SDK_INT >= 29
    }
}
