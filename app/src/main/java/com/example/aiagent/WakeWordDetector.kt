package com.example.aiagent

object WakeWordDetector {

    private val WAKE_WORDS = listOf(
        "ねえぽぽ", "ねえポポ", "ねぇぽぽ", "ねぇポポ",
        "ネエポポ", "ねえ、ぽぽ", "ねえ ぽぽ"
    )

    fun containsWakeWord(text: String): Boolean {
        val t = text.replace(Regex("[\\s　、。！？!?]+"), "").lowercase()
        return WAKE_WORDS.any {
            t.contains(it.replace(Regex("[\\s　]+"), "").lowercase())
        }
    }
}
