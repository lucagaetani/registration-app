package com.quickrec.screenrecorder

import android.content.Context

object Prefs {
    const val AUDIO_NONE = 0
    const val AUDIO_INTERNAL = 1   // sound played by the phone (games, videos, music)
    const val AUDIO_MIC = 2
    const val AUDIO_BOTH = 3

    private const val FILE = "settings"
    private const val KEY_AUDIO = "audio"
    private const val KEY_MIC_OLD = "mic"

    fun audio(ctx: Context): Int {
        val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (p.contains(KEY_AUDIO)) return p.getInt(KEY_AUDIO, AUDIO_NONE)
        return if (p.getBoolean(KEY_MIC_OLD, false)) AUDIO_MIC else AUDIO_NONE
    }

    fun setAudio(ctx: Context, mode: Int) =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(KEY_AUDIO, mode).apply()
}
