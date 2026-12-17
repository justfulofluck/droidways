package com.example.screenagent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/** Starts the headless service on boot / app update. */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> startService(context)
        }
    }

    private fun startService(context: Context) {
        try {
            val intent = Intent(context, MediaProjectionService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        } catch (e: Exception) {
            // Android 12+ can block FGS start from background for some broadcasts.
            // Will be replaced with a WorkManager expedited fallback if needed.
            Log.w("BootReceiver", "Could not start service: ${e.message}")
        }
    }
}
