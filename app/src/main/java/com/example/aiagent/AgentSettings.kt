package com.example.aiagent

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class MascotType(val id: String, val mascotName: String) {
    POPPO("poppo", "ポポ"),
    PROF("prof", "ポポ"),
    KUMA("kuma", "ポポ")
}

enum class AgentState {
    IDLE,
    LISTENING,
    THINKING,
    TALKING
}

enum class ListeningMode {
    WAKE_WORD,
    MUTED,
    ALWAYS_ON
}

enum class LlmProvider {
    GROQ,
    SARASHINA
}

object AgentSettings {
    private const val AGENT_LOOP_V2_KEY = "agent_loop_v2_enabled"
    @Volatile var voiceEngineStartupComplete = false
    @Volatile var firstSpeechCompleted = false
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var bubbleHideJob: Job? = null

    private val _selectedModel = MutableStateFlow("openai/gpt-oss-120b")
    val selectedModel: StateFlow<String> = _selectedModel

    private val _currentMascot = MutableStateFlow(MascotType.POPPO)
    val currentMascot: StateFlow<MascotType> = _currentMascot

    private val _agentState = MutableStateFlow(AgentState.IDLE)
    val agentState: StateFlow<AgentState> = _agentState

    private val _listeningMode = MutableStateFlow(ListeningMode.WAKE_WORD)
    val listeningMode: StateFlow<ListeningMode> = _listeningMode

    private val _bubbleMessage = MutableStateFlow("")
    val bubbleMessage: StateFlow<String> = _bubbleMessage

    private val _isBubbleVisible = MutableStateFlow(false)
    val isBubbleVisible: StateFlow<Boolean> = _isBubbleVisible

    val isAutoStart = MutableStateFlow(true)
    val isGreetingEnabled = MutableStateFlow(true)

    fun setModel(model: String) {
        _selectedModel.value = model
        _currentMascot.value = when (model) {
            "openai/gpt-oss-120b" -> MascotType.PROF
            "qwen/qwen3.8-27b" -> MascotType.KUMA
            else -> MascotType.POPPO
        }
    }

    fun setState(state: AgentState) {
        _agentState.value = state
    }

    fun setListeningMode(mode: ListeningMode) {
        _listeningMode.value = mode
    }

    fun saveListeningMode(ctx: Context, mode: ListeningMode) {
        ctx.getSharedPreferences("agent_prefs", Context.MODE_PRIVATE)
            .edit().putString("listening_mode", mode.name).apply()
    }

    fun isAgentLoopV2Enabled(ctx: Context): Boolean =
        ctx.getSharedPreferences("agent_prefs", Context.MODE_PRIVATE)
            .getBoolean(AGENT_LOOP_V2_KEY, true)

    fun setAgentLoopV2Enabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences("agent_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean(AGENT_LOOP_V2_KEY, enabled).apply()
    }

    fun loadListeningMode(ctx: Context): ListeningMode {
        val name = ctx.getSharedPreferences("agent_prefs", Context.MODE_PRIVATE)
            .getString("listening_mode", ListeningMode.WAKE_WORD.name)
        return try {
            ListeningMode.valueOf(name ?: "WAKE_WORD")
        } catch (_: Exception) {
            ListeningMode.WAKE_WORD
        }
    }

    fun showBubble(message: String) {
        _bubbleMessage.value = message
        _isBubbleVisible.value = true
    }

    fun showBubbleFor(message: String, durationMs: Long = 2500) {
        showBubble(message)
        bubbleHideJob?.cancel()
        bubbleHideJob = scope.launch {
            delay(durationMs)
            hideBubble()
        }
    }

    fun hideBubble() {
        _isBubbleVisible.value = false
    }
}
