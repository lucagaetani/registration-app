package com.quickrec.screenrecorder

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import kotlin.math.max
import kotlin.math.min

/**
 * Picks recording sizes that this phone can both ENCODE and PLAY BACK.
 *
 * Modern phones have very tall screens (e.g. 1080x2400 on the Galaxy A05s). Recording at that
 * size can fail outright, or produce a file the Gallery can't play, because budget hardware
 * codecs only handle up to 1080p. So we keep the video within standard boxes (1080p, 720p, ...)
 * and keep the screen's aspect ratio.
 */
object VideoConfig {
    const val FPS = 30
    private const val AVC = MediaFormat.MIMETYPE_VIDEO_AVC

    /** A size to try, plus the best encoder for it (used by the phone-sound pipeline). */
    class Option(val width: Int, val height: Int, val encoderName: String?) {
        override fun toString() = "${width}x$height ($encoderName)"
    }

    /** Sizes to try, best first. Never empty. */
    fun options(screenW: Int, screenH: Int): List<Option> {
        val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info -> info.supportedTypes.any { it.equals(AVC, ignoreCase = true) } }
        val encoders = all.filter { it.isEncoder }.sortedByDescending { isHardware(it) }
        val decoders = all.filter { !it.isEncoder }

        val long = max(screenW, screenH).toDouble()
        val short = min(screenW, screenH).toDouble()
        val boxes = listOf(1920 to 1088, 1280 to 720, 960 to 544, 640 to 368)

        val result = LinkedHashMap<String, Option>()
        for ((boxLong, boxShort) in boxes) {
            val s = minOf(1.0, boxLong / long, boxShort / short)
            val w = align(screenW * s)
            val h = align(screenH * s)
            val key = "${w}x$h"
            if (key in result) continue
            val enc = encoders.firstOrNull { supports(it, w, h) } ?: continue
            val playable = decoders.isEmpty() || decoders.any { supports(it, w, h) }
            if (playable) result[key] = Option(w, h, enc.name)
        }
        if (result.isEmpty()) {
            // Capabilities unknown: fall back to 720p-ish and let the system choose the encoder.
            val s = minOf(1.0, 1280 / long, 720 / short)
            result["fallback"] = Option(align(screenW * s), align(screenH * s), null)
        }
        return result.values.toList()
    }

    fun bitrate(w: Int, h: Int): Int = (w.toLong() * h * FPS / 8).toInt().coerceIn(2_000_000, 12_000_000)

    private fun supports(info: MediaCodecInfo, w: Int, h: Int): Boolean = try {
        val vc = info.getCapabilitiesForType(AVC).videoCapabilities
        vc != null && vc.isSizeSupported(w, h) &&
            runCatching { vc.areSizeAndRateSupported(w, h, FPS.toDouble()) }.getOrDefault(true)
    } catch (_: Exception) {
        false
    }

    private fun isHardware(info: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
        else info.name.lowercase().let { !it.startsWith("omx.google.") && !it.startsWith("c2.android.") }

    /** Multiple of 16: what video encoders are happiest with. */
    private fun align(x: Double): Int {
        val v = x.toInt()
        return max(16, v - v % 16)
    }
}
