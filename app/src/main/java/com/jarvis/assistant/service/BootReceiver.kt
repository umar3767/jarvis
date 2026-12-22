package com.jarvis.assistant.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.jarvis.assistant.Settings

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED || !Settings(context).startOnBoot) return
        // API 34+ requires a visible user action to start a microphone foreground service.
        if (android.os.Build.VERSION.SDK_INT >= 34) return
        runCatching { JarvisService.startIfSwitchedOn(context) }.onFailure { Log.w("Jarvis", "boot start refused", it) }
    }
}
