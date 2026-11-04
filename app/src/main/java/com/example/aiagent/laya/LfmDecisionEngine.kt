package com.example.aiagent.laya

import android.content.Context
import com.example.aiagent.AppLogger
import com.example.aiagent.LayaRouter
import java.io.File

object LfmDecisionEngine {
    @Volatile private var ready = false
    @Volatile private var bridge: LlamaBridge? = null
    @Volatile private var chatTemplate: String? = null
    private const val MODEL_FILE = "lfm2.5-350m-q4km.gguf"
    private const val MAX_GEN_TOKENS = 128

    private val TOOL_DEFINITIONS = """
[
{"name":"chat","description":"会話","parameters":{"type":"object","properties":{"text":{"type":"string"}}}},
{"name":"open_chat","description":"LINEトーク","parameters":{"type":"object","properties":{"name":{"type":"string"}}}},
{"name":"input_text","description":"入力","parameters":{"type":"object","properties":{"value":{"type":"string"}}}},
{"name":"send_message","description":"送信","parameters":{"type":"object","properties":{"text":{"type":"string"}}}},
{"name":"tap_send","description":"送信ボタン","parameters":{"type":"object","properties":{}}}
]
""".trimIndent()

    fun isReady() = ready

    suspend fun awaitReady(timeoutMs: Long = 30_000L): Boolean {
        if (ready) return true
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            while (!ready) kotlinx.coroutines.delay(100)
            true
        } ?: false
    }

    @Synchronized
    fun initialize(context: Context): Boolean {
        if (ready) return true
        val model = File(File(context.filesDir, LfmModelUrls.DIR), MODEL_FILE)
        if (!model.exists()) { AppLogger.log("LFM: モデル未DL"); return false }
        val header = model.inputStream().use { stream ->
            val buf = ByteArray(4)
            var read = 0
            while (read < 4) {
                val r = stream.read(buf, read, 4 - read)
                if (r < 0) break
                read += r
            }
            buf
        }
        if (!header.contentEquals(byteArrayOf(0x47, 0x47, 0x55, 0x46))) {
            AppLogger.log("LFM: モデルファイルがGGUF形式ではありません (header=${header.toList()})")
            return false
        }
        bridge = LlamaBridge(model.absolutePath, nCtx = 1024).also {
            if (!it.load()) { AppLogger.log("LFM: ロード失敗"); return false }
        }
        chatTemplate = bridge?.getChatTemplate()
        AppLogger.log("LFM: chat_template=${chatTemplate?.take(200) ?: "(null)"}")
        AppLogger.log("LFM: ロード成功 nVocab=${bridge?.nVocab}")
        ready = true
        return true
    }

    suspend fun decide(state: String, userText: String): LayaRouter.Decision =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            AppLogger.log("LFM: decide 開始 ready=$ready userText=${userText.take(30)}")
            if (!ready) {
                AppLogger.log("LFM: ★ not_ready で返却（初期化未完了）")
                return@withContext LayaRouter.Decision(
                    LayaRouter.Action.CHAT, confidence = 0f, reason = "lfm_not_ready"
                )
            }
            AppLogger.log("LFM: buildPrompt 呼び出し")
            val prompt = buildPrompt(state, userText)
            AppLogger.log("LFM: prompt構築完了 len=${prompt.length}")
            AppLogger.log("LFM: generateText 呼び出し")
            val raw = kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                bridge!!.generateText(prompt, MAX_GEN_TOKENS)
            } ?: run {
                AppLogger.log("LFM: 推論タイムアウト(15s)")
                return@withContext LayaRouter.Decision(
                    LayaRouter.Action.CHAT, confidence = 0f, reason = "lfm_timeout"
                )
            }
            AppLogger.log("LFM: generateText 完了 raw_len=${raw.length}")
            if (raw.isBlank()) {
                AppLogger.log("LFM: raw が空 → gen_fail")
                return@withContext LayaRouter.Decision(
                    LayaRouter.Action.CHAT, confidence = 0f, reason = "lfm_gen_fail"
                )
            }
            AppLogger.log("LFM: raw(len=${raw.length})=${raw.take(400)}")
            val call = parseToolCall(raw)
            if (call == null) {
                AppLogger.log("LFM: parse_fail raw=${raw.take(200)}")
                return@withContext LayaRouter.Decision(
                    LayaRouter.Action.CHAT, confidence = 0.5f, reason = "lfm_parse_fail"
                )
            }
            AppLogger.log("LFM: parse成功 tool=${call.name}")
            val confidence = scoreConfidence(call)
            val action = if (call.name == "chat" || confidence < 0.7f)
                LayaRouter.Action.CHAT else LayaRouter.Action.SINGLE_TOOL
            val toolArgs = mutableMapOf<String, String>()
            if (call.name == "sequence") {
                toolArgs["json"] = call.args.toString()
            } else {
                call.args.keys().forEach { k -> toolArgs[k] = call.args.optString(k) }
            }
            LayaRouter.Decision(
                action, tool = call.name, toolArgs = toolArgs,
                confidence = confidence, reason = "lfm_tool"
            )
        }

    private fun buildPrompt(state: String, userText: String): String {
        val shortState = if (state.length > 100) state.take(100) + "..." else state
        return buildString {
            appendLine("<|im_start|>system")
            appendLine("端末操作アシスタントです。以下のツールから1つ選びJSONで返してください。JSONのみ。")
            appendLine("Tools: $TOOL_DEFINITIONS")
            appendLine("State: $shortState")
            appendLine("<|im_start|>")
            appendLine("<|im_start|>user")
            appendLine(userText)
            appendLine("<|im_start|>")
            append("<|im_start|>assistant")
        }
    }
    private data class ToolCall(val name: String, val args: org.json.JSONObject)

    private fun scoreConfidence(call: ToolCall): Float {
        val known = setOf(
            "open_chat", "open_app", "read_screen", "input_text", "send_message",
            "tap_send", "web_search", "youtube_search", "sequence", "chat"
        )
        if (call.name !in known) return 0.3f
        val required = when (call.name) {
            "open_chat" -> listOf("name")
            "input_text" -> listOf("value")
            "send_message" -> listOf("text")
            "web_search", "youtube_search" -> listOf("query")
            "sequence" -> listOf("steps")
            "open_app" -> listOf("app")
            else -> emptyList()
        }
        val missing = required.any { call.args.optString(it).isBlank() && call.args.optJSONArray(it) == null }
        if (missing) return 0.5f
        return 0.9f
    }

    private fun parseToolCall(raw: String): ToolCall? {
        val cleaned = raw
            .replace("```json", "", true)
            .replace("```", "", true)
            .trim()

        val s = cleaned.indexOf("<|tool_call_start|>")
        if (s >= 0) {
            val e = cleaned.indexOf("<|tool_call_end|>", s)
            if (e > s) {
                val body = cleaned.substring(s + "<|tool_call_start|>".length, e).trim()
                parsePythonic(body)?.let { return it }
            }
        }

        val js = cleaned.indexOf('{')
        if (js >= 0) {
            val je = cleaned.lastIndexOf('}')
            if (je > js) {
                try {
                    val obj = org.json.JSONObject(cleaned.substring(js, je + 1))
                    val tool = obj.optString("tool").takeIf { it.isNotBlank() } ?: return null
                    val argsObj = obj.optJSONObject("args") ?: org.json.JSONObject()
                    return ToolCall(tool, argsObj)
                } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun parsePythonic(body: String): ToolCall? {
        val m = Regex("""\[?(\w+)\((.*?)\)\]?""").find(body.trim()) ?: return null
        val name = m.groupValues[1]
        val args = org.json.JSONObject()
        Regex("""(\w+)\s*=\s*(?:["']([^"']*)["']|([^,)]*))""").findAll(m.groupValues[2]).forEach { match ->
            val v = match.groupValues[2].ifBlank { match.groupValues[3] }.trim()
            if (v.isNotBlank()) args.put(match.groupValues[1], v)
        }
        return ToolCall(name, args)
    }
}
