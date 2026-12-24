package com.jarvis.assistant.service

import com.jarvis.assistant.VoiceDiagnostics
import com.jarvis.assistant.VoiceDiagnostics.Event
import android.content.Context
import android.media.*
import android.os.Build
import android.os.Handler

/** Main thread. A connected headset alone doesn't prove where speech is playing. */
internal class SpeechAudio(context: Context, handler: Handler, lost: () -> Unit, changed: () -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private var focus: AudioFocusRequest? = null
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) = changed()
        override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) = changed()
    }
    init { runCatching { manager?.registerAudioDeviceCallback(devices, handler) } }

    private val request = {
        lateinit var token: AudioFocusRequest
        token = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ if (it < 0 && focus === token) { VoiceDiagnostics.record(Event.FOCUS_LOSS); lost() } }, handler).build()
        token
    }

    fun acquire(): Boolean {
        if (focus != null) return true
        val token = request()
        if (runCatching { manager?.requestAudioFocus(token) }.getOrNull() != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        VoiceDiagnostics.record(Event.FOCUS_GAIN)
        focus = token
        return true
    }

    fun headphones() = Build.VERSION.SDK_INT >= 33 && runCatching {
        safeRoute(manager?.getAudioDevicesForAttributes(attributes).orEmpty().map { it.type })
    }.getOrDefault(false)

    fun release() {
        val token = focus ?: return
        VoiceDiagnostics.record(Event.FOCUS_RELEASE)
        focus = null
        runCatching { manager?.abandonAudioFocusRequest(token) }
    }

    fun close() {
        release()
        runCatching { manager?.unregisterAudioDeviceCallback(devices) }
    }

    companion object {
        fun safeRoute(types: List<Int>) = types.isNotEmpty() && types.all {
            it == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it == AudioDeviceInfo.TYPE_USB_HEADSET || it == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    }
}
