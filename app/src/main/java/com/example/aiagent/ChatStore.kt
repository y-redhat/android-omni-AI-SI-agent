package com.example.aiagent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

enum class ChatRole { USER, POPO }

data class ChatMessage(
    val id: Long,
    val role: ChatRole,
    val text: String,
    val steps: List<String> = emptyList()
)

object ChatStore {
    private const val MAX_MESSAGES = 150
    private val sequence = AtomicLong()
    private val mutableMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = mutableMessages

    fun add(role: ChatRole, text: String, steps: List<String> = emptyList()) {
        if (text.isBlank()) return
        mutableMessages.update { current ->
            (current + ChatMessage(sequence.incrementAndGet(), role, text, steps))
                .takeLast(MAX_MESSAGES)
        }
    }

    fun clear() {
        mutableMessages.value = emptyList()
    }
}

object ToolLabels {
    private val labels = mapOf(
        "open_app" to "アプリを開く", "open_chat" to "トークを開く",
        "read_screen" to "画面を確認", "ui_click_text" to "タップ",
        "input_text" to "入力", "send_message" to "送信",
        "line_context" to "会話を読む", "line_reply" to "返信案",
        "web_search" to "検索", "translate" to "翻訳",
        "run_skill" to "スキル実行", "create_skill" to "スキル登録",
        "ask_user" to "確認"
    )

    fun of(tool: String): String = labels[tool] ?: tool
}
