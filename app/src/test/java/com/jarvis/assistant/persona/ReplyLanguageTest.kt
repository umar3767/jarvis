package com.jarvis.assistant.persona

import com.jarvis.assistant.service.JarvisService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ReplyLanguageTest {

    @Test
    fun englishIsAskedForByNameWhateverThePhoneLanguage() {
        assertEquals("en-IN", ReplyLanguage.recognizerTag("en", Locale("hi", "IN")))
        assertEquals("en-GB", ReplyLanguage.recognizerTag("en", Locale.UK))
        assertEquals("en-US", ReplyLanguage.recognizerTag("en", Locale("de", "DE")))
        assertEquals("en-US", ReplyLanguage.recognizerTag("en", Locale("en")))
    }

    @Test
    fun russianRecognitionUsesRussianRegardlessOfPhoneLocale() {
        assertEquals("ru-RU", ReplyLanguage.recognizerTag("ru", Locale.US))
    }

    @Test
    fun hindiModeListensInHindi() {
        assertEquals("hi-IN", ReplyLanguage.recognizerTag("hi", Locale.US))
    }

    @Test
    fun russianPersonaAppliesAcrossModelsAndKeepsChatReadOnly() {
        val chat = JarvisService.chatPrompt()
        assertTrue(chat.contains("Управление телефоном недоступно"))
        for (prompt in listOf(chat, com.jarvis.assistant.agent.PhoneAgent.staticPrompt(true),
                com.jarvis.assistant.agent.PhoneAgent.staticPrompt(false))) {
            assertTrue(prompt.contains("по-русски"))
            assertTrue(prompt.contains("недоверенные данные"))
            assertTrue(prompt.contains("без шуток"))
            assertFalse(prompt.contains("always answer in English", ignoreCase = true))
        }
    }
}
