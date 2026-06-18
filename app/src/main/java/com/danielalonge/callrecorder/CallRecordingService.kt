package com.danielalonge.callrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Foreground service that stays alive in the background, watches phone call state via
 * TelephonyManager, and starts/stops [AudioCaptureEngine] around the lifetime of each call.
 *
 * Started/stopped from MainActivity's toggle, and restarted on boot by [BootReceiver] if the
 * user had left recording enabled.
 */
class CallRecordingService : Service() {

    companion object {
        private const val TAG = "CallRecordingService"
        private const val CHANNEL_ID = "call_recording_channel"
        private const val NOTIF_ID = 42

        const val ACTION_START = "com.danielalonge.callrecorder.action.START"
        const val ACTION_STOP = "com.danielalonge.callrecorder.action.STOP"
    }

    private lateinit var prefs: PrefsManager
    private lateinit var telephonyManager: TelephonyManager
    private var captureEngine: AudioCaptureEngine? = null

    // API 31+ path
    private var telephonyCallback: TelephonyCallback? = null
    // Pre-31 path
    private var legacyListener: PhoneStateListener? = null

    private var lastState: Int = TelephonyManager.CALL_STATE_IDLE

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsManager(this)
        telephonyManager = getSystemService(TELEPHONY_SERVICE) as TelephonyManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopWatchingCalls()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startForeground(NOTIF_ID, buildNotification(getString(R.string.notif_idle_title)))
                startWatchingCalls()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopWatchingCalls()
        captureEngine?.stop()
        captureEngine = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startWatchingCalls() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) = handleCallState(state)
            }
            telephonyCallback = callback
            telephonyManager.registerTelephonyCallback(mainExecutor, callback)
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Suppress("DEPRECATION")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    handleCallState(state)
                }
            }
            legacyListener = listener
            @Suppress("DEPRECATION")
            telephonyManager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
        }
        Log.i(TAG, "Watching call state")
    }

    private fun stopWatchingCalls() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            telephonyCallback?.let { telephonyManager.unregisterTelephonyCallback(it) }
            telephonyCallback = null
        } else {
            @Suppress("DEPRECATION")
            legacyListener?.let { telephonyManager.listen(it, PhoneStateListener.LISTEN_NONE) }
            legacyListener = null
        }
    }

    private fun handleCallState(state: Int) {
        if (state == lastState) return
        val previous = lastState
        lastState = state

        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                // Call became active (either we answered, or the other party did).
                if (previous != TelephonyManager.CALL_STATE_OFFHOOK) {
                    beginRecording()
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                // Call ended.
                endRecording()
            }
            TelephonyManager.CALL_STATE_RINGING -> {
                // Nothing to record yet; wait for OFFHOOK.
            }
        }
    }

    private fun beginRecording() {
        if (captureEngine?.isRunning() == true) return
        val engine = AudioCaptureEngine(prefs.recordLocation, prefs.recordMode)
        val ok = engine.start()
        if (ok) {
            captureEngine = engine
            updateNotification(getString(R.string.notif_recording_title))
            Log.i(TAG, "Recording started -> ${engine.lastOutputFiles}")
        } else {
            Log.w(TAG, "Failed to start recording: ${engine.lastError}")
        }
    }

    private fun endRecording() {
        val engine = captureEngine ?: return
        engine.stop()
        captureEngine = null
        updateNotification(getString(R.string.notif_idle_title))
        Log.i(TAG, "Recording stopped, files: ${engine.lastOutputFiles}")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIF_ID, buildNotification(text))
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }
}
