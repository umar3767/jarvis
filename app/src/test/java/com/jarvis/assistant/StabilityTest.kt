package com.jarvis.assistant

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.routines.Routine
import com.jarvis.assistant.routines.RoutineStore
import com.jarvis.assistant.service.JarvisService.Companion.Phase
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StabilityTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun runtimeBearerRemainsInMemoryOnly() {
        val raw = ctx.getSharedPreferences("jarvis", 0)
        raw.edit().putString("runtime_key", "obsolete").apply()
        assertTrue(Settings(ctx).migrateCredentials())
        val runtime = com.jarvis.assistant.runtime.EmbeddedRuntime.get(ctx)
        assertNotEquals("obsolete", runtime.apiKey())
        assertEquals(runtime.apiKey(), runtime.apiKey())
        assertFalse(raw.contains("runtime_key"))
    }

    @Test fun damagedProfilesRemainRecoverableAndConsentStaysOff() {
        val raw = ctx.getSharedPreferences("jarvis", 0)
        val settings = Settings(ctx)
        raw.edit().putBoolean("sealed_v1", true).putString("share_memory_cloud", "true")
            .putInt("text_only", 0).putFloat("voice_speed", Float.NaN)
            .putString("voice_engine", "removed").apply()
        assertFalse(settings.shareMemoryWithCloud)
        assertTrue(settings.textOnly)
        assertEquals(1f, settings.voiceSpeed)
        assertEquals("dmitri", settings.voiceEngine)
        for (broken in listOf("[", "[null]", "[{}]", """[{"id":"x"},{"id":"x"}]""")) {
            raw.edit().putString("profiles", broken).apply()
            assertNull(settings.primary())
            assertFalse(settings.saveProfile(ModelProfile(name="bad", providerId="groq", baseUrl="", apiKey="", model="")))
            settings.deleteProfile("x")
            assertEquals(broken, raw.getString("profiles", null))
        }
        raw.edit().putString("sealed_v1", "bad").apply()
        assertFalse(settings.migrateCredentials())
    }

    @Test fun invalidSequenceCannotExecuteOrOverwriteOriginal() {
        val raw = ctx.getSharedPreferences("personal_routines", 0)
        val store = RoutineStore(ctx)
        val step = """{"timer":1}"""
        for (steps in listOf("", "$step,{\"volume\":101}", """{"timer":1.5}""", List(6) { step }.joinToString())) {
            val original = """[{"id":"x","name":"test","steps":[$steps]}]"""
            raw.edit().putString("items", original).apply()
            assertTrue(store.all().isEmpty())
            assertFalse(store.save(Routine.study))
            store.delete("x")
            assertEquals(original, raw.getString("items", null))
        }
    }

    @Test fun diagnosticHistoryIsBoundedAndContainsNoConversation() {
        repeat(1000) { CrashReporter.record(Phase.entries[it % 5]) }
        val error = IllegalStateException("private message", java.io.IOException("timeout"))
        error.addSuppressed(IllegalArgumentException("secret"))
        val report = CrashReporter.report(Thread("private thread"), error)
        for (field in listOf("SPEAKING", BuildConfig.COMMIT, BuildConfig.FLAVOR, "Caused by:", "timeout", "Suppressed:", "StabilityTest"))
            assertTrue(field, field in report)
        assertFalse(report.contains("private") || report.contains("secret"))
        assertEquals(15, Regex(" > ").findAll(report).count())
        error.stackTrace = Array(4000) { error.stackTrace.first() }
        val long = CrashReporter.report(Thread.currentThread(), error)
        assertTrue(long.length <= 48 * 1024 && "[truncated]" in long)
    }
}
