package com.danielalonge.callrecorder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * Restarts the recording service after a reboot, but only if the user had it switched on
 * before the device restarted (we don't want to silently start recording for someone who
 * had turned the feature off).
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val prefs = PrefsManager(context)
        if (!prefs.serviceEnabled) {
            Log.i("BootReceiver", "Service was disabled before reboot; not restarting.")
            return
        }

        val serviceIntent = Intent(context, CallRecordingService::class.java).apply {
            action = CallRecordingService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(serviceIntent)
        } else {
            context.startService(serviceIntent)
        }
        Log.i("BootReceiver", "Restarted CallRecordingService after boot.")
    }
}
