package com.quickrec.screenrecorder

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.FileDescriptor

/** Simple pipeline used for "no sound" and "microphone only". */
class MediaRecorderCapture(
    ctx: Context, width: Int, height: Int, fps: Int, bitrate: Int,
    fd: FileDescriptor?, path: String?, mic: Boolean,
) : Capture {

    private val r: MediaRecorder =
        if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else @Suppress("DEPRECATION") MediaRecorder()

    init {
        try {
            if (mic) r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            if (fd != null) r.setOutputFile(fd) else r.setOutputFile(path)
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(width, height)
            r.setVideoFrameRate(fps)
            r.setVideoEncodingBitRate(bitrate)
            if (mic) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioSamplingRate(44_100)
                r.setAudioEncodingBitRate(128_000)
            }
            r.prepare()
        } catch (e: Exception) {
            release()
            throw e
        }
    }

    override val surface: Surface get() = r.surface

    override fun start() = r.start()

    override fun stop(): Boolean {
        val ok = try {
            r.stop()   // throws if nothing was recorded (stopped instantly)
            true
        } catch (e: Exception) {
            Log.w("MediaRecorderCapture", "stop failed", e)
            false
        }
        release()
        return ok
    }

    override fun release() {
        runCatching { r.reset() }
        runCatching { r.release() }
    }
}
