package com.jarvis.assistant.contacts

import android.content.Context

// Lite cannot verify calls and must never report a successful call.
internal fun Context.hasActiveCall(): Boolean = false
