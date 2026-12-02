package com.example.corsproxyhost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val settings = AppSettings(context)
        if (settings.autoStart && settings.shouldRun) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, ProxyService::class.java).setAction(ProxyService.ACTION_START),
                )
            } catch (e: Exception) {
                // Starting a foreground service can be refused by the OS; nothing else to do here.
            }
        }
    }
}
