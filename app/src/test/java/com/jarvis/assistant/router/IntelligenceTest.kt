package com.jarvis.assistant.router

import com.jarvis.assistant.agent.Llm
import com.jarvis.assistant.tasks.TaskControl
import org.junit.Assert.*
import org.junit.Test

class IntelligenceTest {
    @Test fun russianQuestionsStayOutOfPhoneControl() {
        assertTrue(TaskRouting.isConversation("Джарвис, почему небо голубое?"))
        assertTrue(TaskRouting.isConversation("Что делать при ожоге?"))
        assertFalse(TaskRouting.isConversation("Открой Telegram"))
        assertEquals(FastCommand.Ask(QueryKind.TIME), FastCommandRouter.parse("Который час?"))
        assertEquals(FastCommand.Ask(QueryKind.BATTERY), FastCommandRouter.parse("Джарвис, сколько заряда?"))
        assertEquals(FastCommand.Flashlight(false), FastCommandRouter.parse("Выключи фонарик"))
        assertNull(FastCommandRouter.parse("Включи фонарик и удали сообщения"))
        assertEquals(TaskControl.Cancel(null), TaskControl.parse("Джарвис, стоп!"))
        assertNull(TaskControl.parse("Как работает стоп-кран?"))
    }

    @Test fun rejectUnsafeKeysAndHideProviderMessages() {
        assertTrue(Llm.validKey("user-token_1"))
        assertFalse(Llm.validKey(""))
        assertFalse(Llm.validKey("bad\r\nvalue"))
        assertFalse(Llm.validKey("x".repeat(4097)))
        assertFalse(Llm.failure(Exception("private-fixture")).contains("private-fixture"))
        assertTrue(Llm.failure(Exception("HTTP 401 from Groq")).contains("ключ"))
    }
}
