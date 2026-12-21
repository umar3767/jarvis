package com.jarvis.assistant.contacts

import android.content.Context
import android.telecom.TelecomManager

internal fun Context.hasActiveCall(): Boolean = try {
    getSystemService(TelecomManager::class.java)?.isInCall == true
} catch (_: SecurityException) {
    false
}
