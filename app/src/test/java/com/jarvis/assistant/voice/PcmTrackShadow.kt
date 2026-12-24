package com.jarvis.assistant.voice

import android.media.AudioFormat
import android.media.AudioTrack
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioTrack
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Robolectric 4.14 implements byte writes only. Forward actual PCM to its sink, in partial writes. */
@Implements(AudioTrack::class)
class PcmTrackShadow : ShadowAudioTrack() {
    companion object {
        var result: Int? = null
        var writes = 0
    }

    @Implementation
    protected fun native_write_float(samples: FloatArray, offset: Int, size: Int, format: Int, blocking: Boolean): Int {
        require(format == AudioFormat.ENCODING_PCM_FLOAT)
        require(!blocking)
        writes++
        result?.let { return it }
        val count = minOf(2400, size)
        val data = ByteBuffer.allocate(count * 4).order(ByteOrder.nativeOrder())
        data.asFloatBuffer().put(samples, offset, count)
        val bytes = native_write_byte(data.array(), 0, data.capacity(), format, blocking)
        return if (bytes < 0) bytes else bytes / 4
    }
}
