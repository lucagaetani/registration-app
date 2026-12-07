package com.quickrec.screenrecorder

import android.view.Surface

/** One recording pipeline: the virtual display draws into [surface]. */
interface Capture {
    val surface: Surface
    fun start()
    /** Stops and finalizes the file. Returns true if a valid video was written. */
    fun stop(): Boolean
    /** Frees everything without finalizing (used on errors). Safe to call twice. */
    fun release()
}
