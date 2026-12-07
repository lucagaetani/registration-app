package com.quickrec.screenrecorder

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaScannerConnection
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.widget.Toast
import java.io.File
import java.io.FileDescriptor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecorderService : Service() {

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var capture: Capture? = null
    private var pfd: ParcelFileDescriptor? = null
    private var pendingUri: Uri? = null      // Android 10+
    private var outFile: File? = null        // Android 8-9
    private var stopping = false
    private val main = Handler(Looper.getMainLooper())

    /** One way of recording: a size + which pipeline/sound to use. */
    private class Attempt(val option: VideoConfig.Option, val internal: Boolean, val mic: Boolean)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            ACTION_STOP -> stopRecording()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- start

    private fun start(intent: Intent) {
        if (isRecording) return
        stopping = false
        lastError = null

        var mode = Prefs.audio(this)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            mode = Prefs.AUDIO_NONE
        }
        if (!CodecCapture.supported) {   // phone sound needs Android 10+
            if (mode == Prefs.AUDIO_INTERNAL) mode = Prefs.AUDIO_NONE
            if (mode == Prefs.AUDIO_BOTH) mode = Prefs.AUDIO_MIC
        }
        val internal = mode == Prefs.AUDIO_INTERNAL || mode == Prefs.AUDIO_BOTH
        var mic = mode == Prefs.AUDIO_MIC || mode == Prefs.AUDIO_BOTH

        // Must be in the foreground BEFORE getMediaProjection() on Android 10+.
        if (!goForeground(withAudio = mode != Prefs.AUDIO_NONE)) mic = false

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = try {
            data?.let { mpm.getMediaProjection(resultCode, it) }
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection", e)
            null
        }
        if (mp == null) {
            fail(getString(R.string.err_permission))
            return
        }
        projection = mp
        // Required on Android 14+ before createVirtualDisplay(); also fires when the
        // user stops sharing from the system UI (status bar chip, lock screen, ...).
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopRecording() }
        }, main)

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
        val options = VideoConfig.options(metrics.widthPixels, metrics.heightPixels)
        Log.i(TAG, "screen ${metrics.widthPixels}x${metrics.heightPixels}, options $options")

        // Try the requested setup at each size (largest first). If none works and sound was
        // requested, fall back to recording without sound rather than not recording at all.
        val attempts = options.map { Attempt(it, internal, mic) }.toMutableList()
        if (internal || mic) attempts += options.map { Attempt(it, internal = false, mic = false) }

        var firstError: Exception? = null
        for (a in attempts) {
            try {
                begin(mp, a, metrics.densityDpi)
                if ((internal || mic) && !a.internal && !a.mic) toast(getString(R.string.warn_no_sound))
                isRecording = true
                startedAt = System.currentTimeMillis()
                notifyState()
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIF_RECORDING, buildRecordingNotification())
                return
            } catch (e: Exception) {
                Log.w(TAG, "attempt ${a.option} internal=${a.internal} mic=${a.mic} failed", e)
                if (firstError == null) firstError = e
                runCatching { virtualDisplay?.surface = null }
                runCatching { capture?.release() }
                capture = null
                discardOutputFile()
            }
        }
        fail(getString(R.string.err_start, describe(firstError)))
    }

    private fun begin(mp: MediaProjection, a: Attempt, dpi: Int) {
        val w = a.option.width
        val h = a.option.height
        val bitrate = VideoConfig.bitrate(w, h)
        val (fd, path) = createOutputFile()
        val cap = if (a.internal) {
            CodecCapture(mp, w, h, VideoConfig.FPS, bitrate, fd, path, a.option.encoderName,
                internalAudio = true, mic = a.mic)
        } else {
            MediaRecorderCapture(this, w, h, VideoConfig.FPS, bitrate, fd, path, a.mic)
        }
        capture = cap
        val vd = virtualDisplay
        if (vd == null) {
            // Android 14+ allows only ONE virtual display per permission grant, so on later
            // attempts we resize and reuse it instead of creating a new one.
            virtualDisplay = mp.createVirtualDisplay(
                "ScreenRecorder", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                cap.surface, null, null
            )
        } else {
            vd.resize(w, h, dpi)
            vd.surface = cap.surface
        }
        cap.start()
    }

    /** Creates the .mp4 in Movies/ScreenRecords. Returns a file descriptor (Android 10+) or a path. */
    private fun createOutputFile(): Pair<FileDescriptor?, String?> {
        val name = "Screen_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ScreenRecords")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Cannot create video file")
            pendingUri = uri
            val fd = contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IllegalStateException("Cannot open video file")
            pfd = fd
            return fd.fileDescriptor to null
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ScreenRecords")
        dir.mkdirs()
        val f = File(dir, name)
        outFile = f
        return null to f.absolutePath
    }

    private fun discardOutputFile() {
        runCatching { pfd?.close() }
        pfd = null
        finishFile(false)
    }

    // ---------------------------------------------------------------- stop

    private fun stopRecording() {
        if (stopping) return
        stopping = true
        val wasRecording = isRecording
        val ok = try {
            capture?.stop() ?: false
        } catch (e: Exception) {
            Log.w(TAG, "capture.stop failed", e)
            false
        }
        capture = null
        releaseAll()
        finishFile(ok)
        if (wasRecording && !ok) toast(getString(R.string.err_nothing_recorded))
        isRecording = false
        notifyState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun fail(message: String) {
        lastError = message
        toast(message)
        stopping = true
        releaseAll()
        finishFile(false)
        isRecording = false
        notifyState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseAll() {
        runCatching { capture?.release() }
        capture = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { pfd?.close() }
        pfd = null
    }

    private fun finishFile(success: Boolean) {
        val uri = pendingUri
        val file = outFile
        pendingUri = null
        outFile = null
        if (uri != null) {
            if (success) {
                val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(uri, v, null, null)
                showSavedNotification(uri)
            } else {
                runCatching { contentResolver.delete(uri, null, null) }
            }
        } else if (file != null) {
            if (success) {
                MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), arrayOf("video/mp4")) { _, scanned ->
                    if (scanned != null) showSavedNotification(scanned)
                }
            } else {
                file.delete()
            }
        }
    }

    override fun onDestroy() {
        if (isRecording) stopRecording()
        super.onDestroy()
    }

    private fun toast(message: String) {
        main.post { Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show() }
    }

    private fun describe(e: Exception?): String =
        if (e == null) "?" else listOfNotNull(e.javaClass.simpleName, e.message).joinToString(": ")

    // ---------------------------------------------------------------- notifications

    /**
     * Returns false if the microphone could not be included (the service then runs as
     * screen-capture only, which is still enough for recording the phone's sound).
     */
    private fun goForeground(withAudio: Boolean): Boolean {
        createChannel()
        val n = buildRecordingNotification()
        if (Build.VERSION.SDK_INT < 29) {
            startForeground(NOTIF_RECORDING, n)
            return true
        }
        val projectionType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (withAudio && Build.VERSION.SDK_INT >= 30) {
            try {
                startForeground(NOTIF_RECORDING, n, projectionType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                return true
            } catch (e: Exception) {
                Log.w(TAG, "microphone foreground type refused", e)
            }
        }
        startForeground(NOTIF_RECORDING, n, projectionType)
        return !withAudio || Build.VERSION.SDK_INT < 30
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildRecordingNotification(): Notification {
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAction = Notification.Action.Builder(null, getString(R.string.action_stop), stopPi).build()
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(getString(if (isRecording) R.string.notif_recording else R.string.notif_starting))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .setWhen(if (isRecording) startedAt else System.currentTimeMillis())
            .setUsesChronometer(isRecording)
            .setShowWhen(isRecording)
            .setContentIntent(stopPi)
            .addAction(stopAction)
            .build()
    }

    private fun showSavedNotification(uri: Uri) {
        createChannel()
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(
            this, 2, view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(getString(R.string.saved_title))
            .setContentText(getString(R.string.saved_text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_SAVED, n)
    }

    private fun notifyState() {
        RecordTileService.requestUpdate(this)
        main.post { onStateChanged?.invoke() }
    }

    companion object {
        private const val TAG = "RecorderService"
        const val ACTION_START = "com.quickrec.screenrecorder.START"
        const val ACTION_STOP = "com.quickrec.screenrecorder.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "recording"
        private const val NOTIF_RECORDING = 1
        private const val NOTIF_SAVED = 2

        @Volatile var isRecording = false
            private set
        @Volatile private var startedAt = 0L

        /** Last start error, shown in the app so problems can be reported. */
        @Volatile var lastError: String? = null
            private set

        /** Set by MainActivity so its button updates live. */
        var onStateChanged: (() -> Unit)? = null

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, RecorderService::class.java).setAction(ACTION_STOP))
        }
    }
}
