package com.quickrec.screenrecorder

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var toggle: Button
    private lateinit var sound: RadioGroup
    private var ignoreSoundChange = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        toggle = findViewById(R.id.toggle)
        sound = findViewById(R.id.sound)

        toggle.setOnClickListener {
            if (RecorderService.isRecording) RecorderService.stop(this)
            else startActivity(Intent(this, ProjectionActivity::class.java))
        }

        if (!CodecCapture.supported) {   // phone sound needs Android 10+
            findViewById<android.view.View>(R.id.soundInternal).isEnabled = false
            findViewById<android.view.View>(R.id.soundBoth).isEnabled = false
        }
        showSoundMode(currentMode())
        sound.setOnCheckedChangeListener { _, id ->
            if (ignoreSoundChange) return@setOnCheckedChangeListener
            val mode = when (id) {
                R.id.soundInternal -> Prefs.AUDIO_INTERNAL
                R.id.soundMic -> Prefs.AUDIO_MIC
                R.id.soundBoth -> Prefs.AUDIO_BOTH
                else -> Prefs.AUDIO_NONE
            }
            if (mode != Prefs.AUDIO_NONE && !hasAudioPermission()) {
                pendingMode = mode
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            } else {
                Prefs.setAudio(this, mode)
            }
        }

        findViewById<Button>(R.id.addTile).setOnClickListener { addTile() }

        // Ask for the permissions we need up front.
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT <= 28) wanted += Manifest.permission.WRITE_EXTERNAL_STORAGE
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_GENERAL)
    }

    override fun onResume() {
        super.onResume()
        RecorderService.onStateChanged = { refresh() }
        refresh()
    }

    override fun onPause() {
        RecorderService.onStateChanged = null
        super.onPause()
    }

    private var pendingMode = Prefs.AUDIO_NONE

    private fun hasAudioPermission() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun currentMode(): Int {
        var mode = if (hasAudioPermission()) Prefs.audio(this) else Prefs.AUDIO_NONE
        if (!CodecCapture.supported && (mode == Prefs.AUDIO_INTERNAL || mode == Prefs.AUDIO_BOTH)) {
            mode = if (mode == Prefs.AUDIO_BOTH) Prefs.AUDIO_MIC else Prefs.AUDIO_NONE
        }
        return mode
    }

    private fun showSoundMode(mode: Int) {
        ignoreSoundChange = true
        sound.check(when (mode) {
            Prefs.AUDIO_INTERNAL -> R.id.soundInternal
            Prefs.AUDIO_MIC -> R.id.soundMic
            Prefs.AUDIO_BOTH -> R.id.soundBoth
            else -> R.id.soundNone
        })
        ignoreSoundChange = false
    }

    private fun refresh() {
        val rec = RecorderService.isRecording
        toggle.setText(if (rec) R.string.stop else R.string.start)
        val err = RecorderService.lastError
        status.text = when {
            rec -> getString(R.string.status_rec)
            err != null -> getString(R.string.last_error, err)
            else -> getString(R.string.status_idle)
        }
    }

    private fun addTile() {
        if (Build.VERSION.SDK_INT >= 33) {
            val sbm = getSystemService(StatusBarManager::class.java)
            try {
                sbm.requestAddTileService(
                    ComponentName(this, RecordTileService::class.java),
                    getString(R.string.tile_label),
                    Icon.createWithResource(this, R.drawable.ic_tile),
                    mainExecutor
                ) { result ->
                    val msg = when (result) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> getString(R.string.tile_added)
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> getString(R.string.tile_already)
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> null
                        else -> getString(R.string.tile_manual)
                    }
                    msg?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                }
                return
            } catch (_: Exception) {
            }
        }
        Toast.makeText(this, R.string.tile_manual, Toast.LENGTH_LONG).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            val mode = if (granted) pendingMode else Prefs.AUDIO_NONE
            Prefs.setAudio(this, mode)
            showSoundMode(mode)
        }
    }

    companion object {
        private const val REQ_MIC = 10
        private const val REQ_GENERAL = 11
    }
}
