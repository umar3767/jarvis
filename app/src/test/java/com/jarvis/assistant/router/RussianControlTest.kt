package com.jarvis.assistant.router

import com.jarvis.assistant.router.FastCommand.*
import com.jarvis.assistant.router.FastActionExecutor.Result
import org.junit.Assert.*
import org.junit.Test

class RussianControlTest {
    private fun parse(text: String) = FastCommandRouter.parse(text)

    @Test fun simpleActionsStayLocal() {
        assertEquals(Volume(VolumeChange.SET, 45), parse("Джарвис, громкость на сорок пять процентов"))
        assertEquals(Volume(VolumeChange.SET, 0), parse("Установи громкость 0%"))
        assertEquals(Volume(VolumeChange.DOWN), parse("Сделай тише"))
        assertEquals(Media(MediaAction.PLAY), parse("Включи музыку"))
        assertEquals(Media(MediaAction.PAUSE), parse("Поставь на паузу"))
        assertEquals(Media(MediaAction.NEXT), parse("Следующий трек"))
        assertEquals(Media(MediaAction.PREVIOUS), parse("Предыдущая песня"))
        assertEquals(OpenApp("телеграм"), parse("Запусти Телеграм"))
        val app = AppEntry("Telegram", "org.telegram.messenger")
        assertEquals(app, AppMatcher.match("телеграм", listOf(app)).app)
        assertEquals(Scroll("down"), parse("Прокрути вниз"))
        assertEquals(Press("home"), parse("На главный экран"))
        assertEquals(TapText("отправить"), parse("Нажми на кнопку Отправить"))
        assertEquals(TypeText("Иван и Мария, затем Фёдор!"), parse("Введи Иван и Мария, затем Фёдор!"))
    }

    @Test fun notificationsHaveExplicitScope() {
        assertEquals(NotificationAccess, parse("Открой доступ к уведомлениям"))
        assertEquals(Notifications(null, false), parse("Сколько уведомлений?"))
        assertEquals(Notifications("телеграма", true), parse("Смахни уведомления из Телеграма"))
        assertEquals(Press("notifications"), parse("Покажи уведомления"))
    }

    @Test fun clockAndBounds() {
        assertEquals(SetAlarm(7, 5), parse("Будильник на 07:05"))
        assertEquals(SetAlarm(19, 35), parse("Заведи будильник на семь тридцать пять вечера"))
        assertEquals(SetAlarm(23, 0), parse("Поставь будильник на двадцать три"))
        assertEquals(SetTimer(120), parse("Запусти таймер на две минуты"))
        for (text in listOf("Будильник на 24:00", "Будильник на 7:60", "Громкость 105%", "Таймер на 0 минут",
            "Как включить фонарик?", "Открой Telegram и найди чат", "Включи музыку и купи подписку")) assertNull(text, parse(text))
    }

    @Test fun chainValidatesBeforeDispatchAndStopsOnFailure() {
        val steps = (parse("Включи фонарик, затем громкость на 40% и открой Телеграм") as Chain).steps
        assertEquals(listOf(Flashlight(true), Volume(VolumeChange.SET, 40), OpenApp("телеграм")), steps)
        for (unsafe in listOf(steps + steps, steps + TapText("Send"), steps + SetAlarm(8, 30),
            steps + Media(MediaAction.NEXT), steps + Chain(steps), steps + Notifications("telegram", true))) {
            assertFalse(runChain(unsafe, { true }) { error("unsafe prefix dispatched") }.success)
        }
        var calls = 0
        val failure = runChain(steps, { true }) { Result(true, ++calls < 2, "failed") }
        assertTrue(failure.handled)
        assertFalse(failure.success)
        assertEquals(2, calls)
        assertTrue(runChain(steps, { true }) { Result(true, true, "ok") }.success)
        calls = 0
        assertFalse(runChain(steps, { calls == 0 }) { calls++; Result(true, true, "ok") }.success)
        assertEquals(1, calls)
    }
}
