package com.jarvis.assistant.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MemoryIntentParserTest {
    private fun p(s: String) = MemoryIntentParser.parse(s)

    @Test fun teachesAppNames() {
        assertEquals(MemoryIntent.TeachApp("yt", "youtube"), p("when I say yt, open youtube"))
        assertEquals(MemoryIntent.TeachApp("you too", "youtube"), p("When I say you too, open the YouTube app."))
        assertEquals(MemoryIntent.TeachApp("gram", "instagram"), p("Jarvis, when I say gram, launch Instagram"))
        assertEquals(MemoryIntent.TeachApp("whatsap", "whatsapp"), p("whatsap means the WhatsApp app"))
        assertEquals(MemoryIntent.TeachApp("yutub", "youtube"), p("jab main yutub bolun to youtube kholo"))
        assertEquals(MemoryIntent.TeachApp("yutub", "youtube"), p("yutub ka matlab youtube app hai"))
    }

    @Test fun teachesHowTheUserSounds() {
        assertEquals(MemoryIntent.TeachPhrase("you too", "youtube"), p("when I say you too, I mean youtube"))
        assertEquals(MemoryIntent.TeachPhrase("what sap", "whatsapp"), p("When I say what sap I meant WhatsApp."))
        assertEquals(MemoryIntent.TeachPhrase("yutub", "youtube"), p("jab main yutub bolun to mera matlab youtube hota hai"))
    }

    @Test fun remembersFactsAndPreferences() {
        assertEquals(MemoryIntent.Remember("I prefer short answers", true), p("remember that I prefer short answers"))
        assertEquals(MemoryIntent.Remember("my wifi name is home", false), p("Remember my wifi name is home."))
        assertEquals(MemoryIntent.Remember("main chai pasand karta hoon", false), p("yaad rakho ki main chai pasand karta hoon"))
    }

    @Test fun rememberingATeachSentenceTeachesInstead() {
        assertEquals(MemoryIntent.TeachApp("yt", "youtube"), p("remember that when I say yt open youtube"))
    }

    @Test fun forgetsSpecificThingsOnly() {
        assertEquals(MemoryIntent.Forget("my wifi name"), p("forget my wifi name"))
        assertEquals(MemoryIntent.Forget("chai"), p("bhool jao chai"))
        assertNull(p("forget it"))
        assertNull(p("forget everything"))
    }

    @Test fun listsMemories() {
        assertEquals(MemoryIntent.ListAll, p("what do you remember"))
        assertEquals(MemoryIntent.ListAll, p("show my memories"))
    }

    @Test fun ordinaryTalkIsNotMemory() {
        assertNull(p("what is the weather"))
        assertNull(p("open youtube"))
        assertNull(p("remember"))
        assertNull(p("remember that"))
        assertNull(p(""))
    }

    @Test fun preferencesAndPersonalDataRequireOptInOrExplicitVerb() {
        val fact = "Я обычно пью кофе утром"
        assertNull(p(fact))
        assertEquals(MemoryIntent.Remember(fact, false), MemoryIntentParser.parse(fact, automatic = true))
        assertNull(MemoryIntentParser.parse("Я люблю кофе?", automatic = true))
        assertEquals(MemoryIntent.Remember("меня зовут Анна", false), p("Джарвис, запомни, что меня зовут Анна"))
        assertEquals(MemoryIntent.Recall("кофе"), p("Что ты помнишь про кофе?"))
        assertEquals(MemoryIntent.Forget("кофе"), p("Удали из памяти кофе"))
    }

    @Test fun remindersUseTheLocalClockAndRejectInvalidTimes() {
        assertEquals(MemoryIntent.Reminder("купить хлеб", FastCommand.SetAlarm(18, 30)), p("Напомни в 18:30 купить хлеб"))
        assertEquals(MemoryIntent.Reminder("позвонить", FastCommand.SetAlarm(19, 0)), p("Напомни в 7 вечера позвонить"))
        assertEquals(MemoryIntent.Reminder("вода", FastCommand.SetTimer(3600)), p("Напомни через час вода"))
        assertEquals(MemoryIntent.Reminder("перерыв", FastCommand.SetTimer(600)), p("Напомни через десять минут перерыв"))
        assertNull((p("Напомни в 25:60 кофе") as MemoryIntent.Reminder).time)
    }
}
