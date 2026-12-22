package com.jarvis.assistant.router

import com.jarvis.assistant.router.FastCommand.*

/** Parse the whole utterance before dispatch. Dictated text is data, including any conjunctions. */
internal object RussianControl {
    private val separator = Regex(""" (?:и затем|а затем|и потом|а потом|затем|потом|и) """)
    private val typing = Regex("""^(?:джарвис[, ]+)?(?:пожалуйста[, ]+)?(?:введи|напечатай) (.+)$""", RegexOption.IGNORE_CASE)
    private val volume = Regex("""(?:(?:установи|сделай|поставь) )?громкость (?:на |до )?(.+?)(?: процент(?:а|ов)?)?""")
    private val alarm = Regex("""(?:(?:поставь|установи|заведи) )?будильник (?:на |в )?(.+?)(?: (утра|вечера|дня|ночи))?""")
    private val timer = Regex("""(?:(?:поставь|установи|запусти) )?таймер на (.+) (секунд[уы]?|минут[уы]?|час(?:а|ов)?)""")
    private val notices = Regex("""(сколько|проверь|прочитай|удали|очисти|смахни) уведомлени[яй](?: (?:от|из) (.+))?""")
    private val launch = Regex("""(?:открой|запусти) (?:приложение )?([\p{L}\d]+(?: [\p{L}\d]+){0,3})""")
    private val scroll = Regex("""(?:прокрути|пролистай|прокрути экран) (вверх|вниз|влево|вправо)""")
    private val tap = Regex("""нажми (?:на )?(?:кнопку )?(.+)""")

    fun parse(raw: String, clean: String): FastCommand? {
        typing.matchEntire(raw.trim())?.let { return TypeText(it.groupValues[1]) }
        val text = clean.removePrefix("джарвис ").removePrefix("пожалуйста ").removeSuffix(" пожалуйста")
        val parts = separator.split(text)
        if (parts.size == 1) return single(text)
        return Chain(parts.map { single(it) ?: return null })
    }

    private fun single(text: String): FastCommand? = when (text) {
        "включи фонарик", "зажги фонарик" -> Flashlight(true)
        "выключи фонарик", "погаси фонарик" -> Flashlight(false)
        "громче", "сделай громче", "прибавь громкость", "увеличь громкость" -> Volume(VolumeChange.UP)
        "тише", "сделай тише", "убавь громкость", "уменьши громкость" -> Volume(VolumeChange.DOWN)
        "выключи звук", "без звука" -> Volume(VolumeChange.MUTE)
        "включи звук", "верни звук" -> Volume(VolumeChange.UNMUTE)
        "включи музыку", "продолжи музыку", "возобнови воспроизведение" -> Media(MediaAction.PLAY)
        "пауза", "поставь на паузу", "поставь музыку на паузу", "останови музыку", "выключи музыку" -> Media(MediaAction.PAUSE)
        "следующий трек", "следующая песня" -> Media(MediaAction.NEXT)
        "предыдущий трек", "предыдущая песня" -> Media(MediaAction.PREVIOUS)
        "назад", "вернись назад", "нажми назад" -> Press("back")
        "домой", "на главный экран", "открой главный экран" -> Press("home")
        "недавние приложения", "открой недавние приложения" -> Press("recents")
        "открой уведомления", "покажи уведомления", "открой шторку" -> Press("notifications")
        "открой быстрые настройки" -> Press("quick_settings")
        "открой доступ к уведомлениям", "настрой доступ к уведомлениям" -> NotificationAccess
        "открой камеру", "запусти камеру" -> OpenCamera
        "открой настройки" -> OpenSettings("settings")
        "заблокируй экран" -> LockScreen
        "сделай скриншот" -> Screenshot
        else -> volume.matchEntire(text)?.let { number(it.groupValues[1])?.let { n -> Volume(VolumeChange.SET, n) } }
            ?: alarm.matchEntire(text)?.let { alarmTime(it.groupValues[1], it.groupValues[2]) }
            ?: timer.matchEntire(text)?.let {
                val factor = when (it.groupValues[2].first()) { 'ч' -> 3600; 'м' -> 60; else -> 1 }
                number(it.groupValues[1])?.takeIf { n -> n * factor in 1..86400 }?.let { n -> SetTimer(n * factor) }
            }
            ?: notices.matchEntire(text)?.let {
                Notifications(it.groups[2]?.value, it.groupValues[1] in setOf("удали", "очисти", "смахни"))
            }
            ?: scroll.matchEntire(text)?.let {
                Scroll(when (it.groupValues[1]) { "вверх" -> "up"; "вниз" -> "down"; "влево" -> "left"; else -> "right" })
            }
            ?: tap.matchEntire(text)?.let { TapText(it.groupValues[1]) }
            ?: launch.matchEntire(text)?.let { OpenApp(it.groupValues[1]) }
    }

    private val numbers = buildMap {
        "ноль один два три четыре пять шесть семь восемь девять десять одиннадцать двенадцать тринадцать четырнадцать пятнадцать шестнадцать семнадцать восемнадцать девятнадцать"
            .split(' ').forEachIndexed { index, word -> put(word, index) }
        "двадцать тридцать сорок пятьдесят шестьдесят семьдесят восемьдесят девяносто сто"
            .split(' ').forEachIndexed { index, word -> put(word, 20 + index * 10) }
        put("одну", 1)
        put("две", 2)
    }
    internal fun number(s: String): Int? {
        s.toIntOrNull()?.let { return it.takeIf { n -> n in 0..100 } }
        numbers[s]?.let { return it }
        val tens = numbers[s.substringBefore(' ')] ?: return null
        val units = numbers[s.substringAfter(' ', "")] ?: return null
        return if (tens in 20..90 && units in 1..9) tens + units else null
    }

    internal fun alarmTime(time: String, period: String): SetAlarm? {
        val parts = time.replace(':', ' ').split(' ')
        for (i in minOf(2, parts.size) downTo 1) {
            var h = number(parts.take(i).joinToString(" ")) ?: continue
            val m = if (i == parts.size) 0 else number(parts.drop(i).joinToString(" ")) ?: continue
            if (h > 23 || m > 59 || period.isNotEmpty() && h !in 1..12) continue
            if (period.isNotEmpty()) h = h % 12 + if (period == "вечера" || period == "дня") 12 else 0
            return SetAlarm(h, m)
        }
        return null
    }
}
