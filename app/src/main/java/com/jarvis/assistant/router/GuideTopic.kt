package com.jarvis.assistant.router

enum class GuideTopic {
    DARK_THEME, FONT_SIZE, NOTIFICATIONS;

    companion object {
        private val prefix = Regex("""^(покажи как|как мне|show me how|walk me through|how do i|how can i)(?: |$)""")
        private val appAfter = Regex("""\bnotifications? (?:for|from|in|on) (.+)$""")
        private val size = Regex("""\b(?:text|font) (?:size|bigger|larger|smaller)|\b(?:bigger|larger|smaller) (?:text|font)""")

        fun parse(text: String): FastCommand.Guide? {
            val start = prefix.find(text) ?: return null
            val topic = when {
                "тёмную тему" in text || "темную тему" in text || "dark mode" in text || "dark theme" in text -> DARK_THEME
                "размер текста" in text || "размер шрифта" in text || size.containsMatchIn(text) -> FONT_SIZE
                "уведомления" in text || "notification" in text -> NOTIFICATIONS
                start.groupValues[1] in listOf("show me how", "walk me through") -> null
                else -> return null
            }
            val app = if ("уведомления для " in text) text.substringAfter("уведомления для ") else if ("this app" in text) "this app" else appAfter.find(text)?.groupValues?.get(1)?.removePrefix("the ")?.removeSuffix(" app")
            return FastCommand.Guide(topic, app)
        }
    }
}
