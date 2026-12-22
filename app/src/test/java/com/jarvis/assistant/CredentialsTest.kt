package com.jarvis.assistant

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

// Robolectric does not implement AndroidKeyStore. Exercise real AES-GCM with a test-only key.
class TestJarvisApp : JarvisApp() {
    private val key by lazy { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
    var unavailable = false
    override fun credentialKey(create: Boolean): SecretKey {
        check(!unavailable)
        return key
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CredentialsTest {
    private val app = ApplicationProvider.getApplicationContext<TestJarvisApp>()
    private val settings = Settings(app)
    private val prefs = app.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
    private val profile = ModelProfile(name = "Test", providerId = "custom", baseUrl = "https://one.example/v1",
        apiKey = "private-fixture", model = "test")

    @Test fun upgradesModelAndVoiceWithoutLeavingPlainKeys() {
        prefs.edit().clear().putString("profiles", JSONArray().put(profile.toJson()).toString())
            .putString("p.openai.key", "legacy-fixture").putString("tts_custom_key", "voice-fixture")
            .putString("tts_custom_url", profile.baseUrl).commit()
        assertEquals(profile, settings.primary())
        assertEquals("voice-fixture", settings.cloudVoice("custom").apiKey)
        assertFalse(prefs.all.toString().contains("-fixture"))
        val rows = JSONArray(prefs.getString("profiles", null))
        rows.getJSONObject(0).put("base", "https://other.example/v1")
        prefs.edit().putString("profiles", rows.toString()).putString("tts_custom_url", "https://other.example/v1").commit()
        assertEquals("", settings.primary()!!.apiKey)
        assertEquals("", settings.cloudVoice("custom").apiKey)
    }

    @Test fun cloudFallbackNeverUsesAnotherSavedCloudKey() {
        assertTrue(settings.saveProfile(profile))
        assertTrue(settings.saveProfile(profile.copy(id = "paid", providerId = "anthropic",
            baseUrl = "https://api.anthropic.com")))
        assertTrue(settings.saveProfile(profile.copy(id = "local", providerId = "ollama",
            baseUrl = "https://192.168.1.2/v1", apiKey = "")))
        assertEquals(listOf(profile.id), settings.requestModels().map { it.id })
        settings.fallbackEnabled = true
        assertEquals(listOf(profile.id, "local"), settings.requestModels().map { it.id })
        settings.primaryId = "local"
        assertEquals(listOf("local"), settings.requestModels().map { it.id })
        assertFalse(profile.toString().contains(profile.apiKey))
        assertFalse(profile.toConfig().toString().contains(profile.apiKey))
    }

    @Test fun unavailableKeystoreNeverWritesPlaintextOrOverwritesOtherKeys() {
        assertTrue(settings.saveProfile(profile))
        app.unavailable = true
        try {
            assertFalse(settings.saveProfile(profile.copy(apiKey = "changed-fixture")))
            assertEquals("", settings.primary()!!.apiKey)
            assertFalse(prefs.all.toString().contains("-fixture"))
        } finally { app.unavailable = false }
        assertEquals(profile, settings.primary())
        settings.deleteProfile(profile.id)
        assertTrue(settings.profiles().isEmpty())
    }
}
