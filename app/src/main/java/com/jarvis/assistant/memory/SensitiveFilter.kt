package com.jarvis.assistant.memory

/**
 * Keeps secrets out of Jarvis's memory. Passwords, one-time codes, card and ID numbers are never saved, even if the
 * user says "remember". Pure logic.
 */
object SensitiveFilter {
    private val WORDS = Regex(
        """(?<![\p{L}\p{N}_])(пароль|пароля|код подтверждения|код из смс|одноразовый код|номер карты|пин|пин-код|password|passcode|pass word|pin|otp|one time (?:password|code)|cvv|cvc|card number|credit card|debit card|aadhaar|aadhar|""" +
            """pan card|ssn|social security|bank account|account number|ifsc|upi pin|secret key|private key|api key|access token|login code|recovery code)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE,
    )
    private val LONG_NUMBER = Regex("""(?:\d[ -]?){12,}""")

    private val PRIVATE = Regex(
        """переписк|сообщени|напиши |отправь |прочитай чат|личн(ое|ые) письм|смс|парол|секрет|токен|ключ (?:api|доступа)|api[-_ ]?ключ|код доступа|""" +
            """\b(?:message[s]?|inbox|sms|e-?mail|chat|dm|send|text me|api[_-]?key|bearer|token|secret)\b|(?:sk-|gsk_|ghp_|AIza)[\w-]{12,}|\b\d{5,8}\b""",
        RegexOption.IGNORE_CASE,
    )

    fun isSensitive(text: String): Boolean =
        WORDS.containsMatchIn(text) || LONG_NUMBER.containsMatchIn(text) || PRIVATE.containsMatchIn(text)

    const val REFUSAL = "Не сохраняю секреты и личную переписку."
}
