package com.jarvis.assistant.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveActionsTest {
    @Test fun russianConsentIsExplicitAndDoesNotExpandNavigation() {
        assertTrue(SensitiveActions.isYes("Да!"))
        assertFalse(SensitiveActions.isYes("Да, но подожди"))
        assertTrue(SensitiveActions.canNavigate("Поиск", false))
        for (label in listOf("Отправить", "Купить", "Удалить всё", "Оплатить", "Разрешить")) {
            assertTrue(SensitiveActions.needsConfirmation(label))
            assertFalse(SensitiveActions.canNavigate(label, false))
        }
        assertFalse(SensitiveActions.canNavigate("OK", false))
    }

    @Test fun sendingCallingAndPayingNeedConfirmation() {
        for (label in listOf("Send", "send message", "Call", "Dial", "Post", "Reply", "Pay now", "Place order", "Delete", "  Send  ")) {
            assertTrue(label, SensitiveActions.needsConfirmation(label))
        }
    }

    @Test fun ordinaryControlsDoNot() {
        for (label in listOf("", "Search", "Back", "Messages", "Calls", "Sender name", "Type a message", "Share your location settings".lowercase().replace("share", "view"))) {
            assertFalse(label, SensitiveActions.needsConfirmation(label))
        }
    }

    @Test fun onlyAClearYesConfirms() {
        for (a in listOf("yes", "Yeah go ahead", "ok send it", "haan", "theek hai", "हाँ", "हां कर दो")) assertTrue(a, SensitiveActions.isYes(a))
        for (a in listOf(null, "", "no", "no don't send it", "yes no wait", "maybe", "nahi", "नहीं", "hmm let me think")) assertFalse(a.toString(), SensitiveActions.isYes(a))
    }

    @Test fun searchBoxesAreRecognised() {
        for (t in listOf("com.google.android.youtube:id/search_edit_text", "Search YouTube", "खोजें")) assertTrue(t, SensitiveActions.looksLikeSearch(t))
        for (t in listOf("com.whatsapp:id/entry", "Message", "Type a message")) assertFalse(t, SensitiveActions.looksLikeSearch(t))
    }

    @Test fun phoneControlCanSearchAndAsksBeforeSending() {
        val prompt = PhoneAgent.staticPrompt(onPhone = false)
        assertTrue(prompt.contains("press_enter true"))
        assertTrue(prompt.contains("use ask_user to confirm the recipient"))
        assertTrue(PhoneAgent.staticPrompt(onPhone = true).contains("confirm the recipient"))
    }
}
