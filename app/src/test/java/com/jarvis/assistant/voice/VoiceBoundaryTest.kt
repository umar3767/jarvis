package com.jarvis.assistant.voice

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.DataOutputStream
import java.nio.file.Files
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [com.jarvis.assistant.voice.PcmTrackShadow::class])
class VoiceBoundaryTest {
    @Test fun shortWritesCountOnlyAcceptedFramesAndDeadTrackIsReplaced() {
        try {
            val first = AudioOut.Playback(AudioOut.interrupt())
            PcmTrackShadow.writes = 0
            assertTrue(first.write(FloatArray(6010) { 0.01f }))
            assertEquals(3, PcmTrackShadow.writes)
            assertEquals(6010L, AudioOut.lastSamplesPlayed)
            PcmTrackShadow.result = android.media.AudioTrack.ERROR_DEAD_OBJECT
            assertThrows(IllegalStateException::class.java) { first.write(FloatArray(42)) }
            assertEquals(6010L, AudioOut.lastSamplesPlayed)
            PcmTrackShadow.result = null
            assertTrue(AudioOut.Playback(AudioOut.interrupt()).write(FloatArray(50)))
            assertEquals(50L, AudioOut.lastSamplesPlayed)
            assertFalse(first.write(FloatArray(70)))
            assertEquals(50L, AudioOut.lastSamplesPlayed)
        } finally {
            PcmTrackShadow.result = null
            AudioOut.release()
        }
    }

    @Test fun systemOnlyLatestUtteranceCanComplete() {
        val voice = SystemVoice(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        val engine = org.robolectric.shadows.ShadowTextToSpeech.getLastTextToSpeechInstance()
        org.robolectric.Shadows.shadowOf(engine).onInitListener.onInit(android.speech.tts.TextToSpeech.SUCCESS)
        val callbacks = mutableListOf<Int>()
        repeat(50) {
            voice.speak("Cancelled") { callbacks += -1 }
            voice.stop()
            voice.speak("Check.") { callbacks += it }
            looper.idle()
        }
        assertEquals((0 until 50).toList(), callbacks)
        voice.speak("Long reply. ".repeat(600)) { callbacks += 50 }
        looper.idle()
        assertEquals(51, callbacks.size)
        assertFalse(voice.playbackFailed)
        voice.shutdown()
        voice.shutdown()
    }
    @Test fun splitMakesProgressWithoutBreakingRussianOrEmoji() {
        val random = Random(927)
        val text = "Джарвис… Привет! 👍🧑‍💻 3.14, нет?\n".repeat(80)
        repeat(60) {
            val pieces = SpeechChunks.split(text, random.nextInt(1, 90), random.nextInt(1, 151))
            assertTrue(pieces.all { it.isNotBlank() && !it.first().isLowSurrogate() && !it.last().isHighSurrogate() })
            assertEquals(text.filterNot(Char::isWhitespace), pieces.joinToString("").filterNot(Char::isWhitespace))
        }
        assertThrows(IllegalArgumentException::class.java) { SpeechChunks.split("abc", 0) }
        assertTrue(SpeechChunks.split("  ").isEmpty())
    }

    @Test fun stalePlaybackCannotTouchNewTrack() {
        val old = AudioOut.Playback(AudioOut.interrupt())
        AudioOut.release()
        assertFalse(old.write(floatArrayOf(1f)))
        val current = AudioOut.Playback(AudioOut.interrupt())
        assertThrows(IllegalArgumentException::class.java) { current.write(floatArrayOf(Float.NaN)) }
        for (size in listOf(-1, 1, 4))
            assertThrows(IllegalArgumentException::class.java) { current.writePcm16(ByteArray(2), size, 24000) }
        for (rate in listOf(-1, 0, 1, Int.MAX_VALUE))
            assertThrows(IllegalArgumentException::class.java) { AudioOut.resample(FloatArray(1), rate) }
        assertEquals(240, AudioOut.resample(FloatArray(160), 16000).size)
    }

    @Test fun rejectsCorruptModelAndCacheBeforeAllocatingPcm() {
        val root = Files.createTempDirectory("voice").toFile()
        try {
            val model = root.resolve("asr-ru").apply { mkdir() }
            for (name in RussianVoice.speechFiles) model.resolve(name).writeText("wrong")
            assertTrue(RussianVoice.speechReady(root))
            assertFalse(ModelDownloader.valid(model))
            val file = root.resolve("stock.pcm")
            for (count in listOf(-1, 0, 1, 2, Int.MAX_VALUE)) {
                DataOutputStream(file.outputStream()).use { it.writeInt(count); it.writeFloat(Float.NaN) }
                assertNull(Kokoro.readPcm(file))
            }
            DataOutputStream(file.outputStream()).use { it.writeInt(1); it.writeFloat(.5f) }
            assertArrayEquals(floatArrayOf(.5f), Kokoro.readPcm(file), 0f)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun jniCallbackBoxesAndContainsFailures() {
        val type = Kokoro::class.java.declaredClasses.single { it.simpleName == "ChunkCallback" }
        val method = type.getDeclaredMethod("invoke", FloatArray::class.java).apply { isAccessible = true }
        assertEquals(Int::class.javaObjectType, method.returnType)
        val error = IllegalArgumentException("fixture")
        val block: (FloatArray) -> Boolean = { throw error }
        val receiver = type.declaredConstructors.single().apply { isAccessible = true }.newInstance(block)
        assertEquals(0, method.invoke(receiver, floatArrayOf(1f)))
        assertSame(error, type.getDeclaredField("failure").apply { isAccessible = true }.get(receiver))
    }
}
