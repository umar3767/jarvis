package com.jarvis.assistant.router

/** Unknown speech is never sufficient authority to start a phone agent. */
object TaskRouting {
    private val actions = setOf(
        "позвони", "отправь", "открой", "удали", "запусти", "прочитай", "найди", "покажи", "нажми",
        "ответь", "набери", "вернись", "пролистай", "включи", "выключи", "поставь", "скачай", "установи",
        "перейди", "введи", "создай", "запиши", "закрой", "проверь", "закажи", "купи", "поставить",
        "открыть", "отправить", "позвонить", "запустить", "переключи", "сделай",
        "open", "find", "message", "check", "search", "subscribe", "watch", "reply", "like", "call",
        "play", "send", "text", "download", "install", "tap", "click", "scroll", "type", "read", "set",
        "turn", "delete", "navigate", "launch", "show", "go", "buy", "order", "post", "share", "close",
    )
    private val polite = setOf("джарвис", "jarvis", "пожалуйста", "можешь", "ты", "мне", "давай",
        "please", "could", "can", "would", "you")

    private val chatRequests = setOf(
        "ответь на вопрос", "ответь мне", "покажи пример", "покажи решение", "покажи расчёт",
        "сделай вывод", "сделай перевод", "сделай краткий пересказ", "проверь грамматику",
        "создай рассказ", "создай стихотворение", "найди корень", "найди сумму", "найди разность",
        "show me an example", "check my grammar", "find the square root",
    )
    private val deviceQuestions = setOf("what s on my screen", "whats on my screen", "who messaged", "who called",
        "what s the weather", "whats the weather", "what is the weather", "что на экране",
        "кто мне звонил", "кто мне написал", "что в уведомлениях", "какая погода")

    fun isConversation(text: String): Boolean {
        val words = Lexicon.clean(text).split(' ').dropWhile { it.isBlank() || it in polite }
        val phrase = words.joinToString(" ")
        fun matches(prefix: String) = phrase == prefix || phrase.startsWith("$prefix ")
        if (words.firstOrNull() in actions) return chatRequests.any(::matches)
        return deviceQuestions.none(::matches)
    }
}
