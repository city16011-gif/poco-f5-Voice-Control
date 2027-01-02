package com.city16011.localai

/**
 * Small session-scoped dialogue state. It stores only recent utterances and
 * a lightweight topic hint; it is not persistent long-term memory.
 */
class ConversationState(private val maxTurns: Int = 6) {
    private val turns = ArrayDeque<String>()

    init {
        require(maxTurns > 0)
    }

    fun remember(utterance: String) {
        val clean = utterance.trim()
        if (clean.isEmpty()) return
        turns.addLast(clean)
        while (turns.size > maxTurns) turns.removeFirst()
    }

    fun recentTurns(): List<String> = turns.toList()

    fun currentTopic(): String? =
        turns.toList().asReversed().take(3).firstNotNullOfOrNull(::extractTopic)

    fun resolveFollowUp(): String? = currentTopic() ?: turns.lastOrNull()

    fun clear() {
        turns.clear()
    }

    private fun extractTopic(text: String): String? {
        val normalized = text.replace(Regex("[，。！？!?、,.；;：:]"), " ").trim()
        val candidates = listOf(
            "外送助手", "懸浮球", "語音", "OCR", "訂單", "金額", "現金",
            "統計", "胎壓", "設定", "手機", "主機", "小AI", "核心", "助手", "自檢"
        )
        return candidates
            .mapNotNull { topic ->
                normalized.lastIndexOf(topic, ignoreCase = true)
                    .takeIf { it >= 0 }
                    ?.let { it to topic }
            }
            .maxByOrNull { it.first }
            ?.second
    }
}
