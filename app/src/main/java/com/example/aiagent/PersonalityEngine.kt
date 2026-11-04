package com.example.aiagent

import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicInteger

object PersonalityEngine {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val promptCount = AtomicInteger(0)
    @Volatile private var lastInteractionTime = System.currentTimeMillis()
    @Volatile private var idleJob: Job? = null

    private val greetings = listOf(
        "やあ、こんにちは",
        "おはようございます",
        "こんにちは"
    )

    private val afterAppComments = listOf(
        "楽しんでね",
        "ゆっくりどうぞ",
        "いい時間になりますように"
    )

    private val idleComments = listOf(
        "ひまー",
        "かまってー",
        "ひまなんだけど",
        "ねえ、いる？"
    )

    fun onUserPrompt() {
        promptCount.incrementAndGet()
        lastInteractionTime = System.currentTimeMillis()
    }

    fun getGreeting(): String = greetings.random()
    fun getAfterAppComment(): String = afterAppComments.random()
    fun getIdleComment(): String = idleComments.random()

    fun startIdleWatcher(onSpeak: (String) -> Unit) {
        idleJob?.cancel()
        idleJob = scope.launch {
            while (isActive) {
                delay(60_000)
                val idleMs = System.currentTimeMillis() - lastInteractionTime
                if (idleMs > 300_000 && promptCount.get() > 0) {
                    if ((0..99).random() < 30) {
                        onSpeak(getIdleComment())
                    }
                    lastInteractionTime = System.currentTimeMillis()
                }
            }
        }
    }

    fun stop() { idleJob?.cancel(); idleJob = null }
}
