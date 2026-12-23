package com.jarvis.assistant.voice

/** Match the whole utterance. A quoted stop word or a longer command must not cancel a task. */
internal object RussianStop {
    private val pattern = Regex(
        """^(?:(?:джар\s*ви[сз]|джавис|жарвис)[, ]+)?(?:пожалуйста[, ]+)?(?:ст\s*оп(?:[, ]+ст\s*оп)?|от\s*мена|остано\s*вись|замолчи|хватит|отмени(?: задачу| запрос)?)(?:[, ]+пожалуйста)?[.!]*$""",
        RegexOption.IGNORE_CASE,
    )
    fun matches(text: String) = pattern.matches(text.trim())
}
