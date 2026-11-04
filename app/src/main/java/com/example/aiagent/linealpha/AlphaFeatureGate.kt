package com.example.aiagent.linealpha

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.example.aiagent.AgentAccessibilityService
import com.example.aiagent.AppLogger
import com.example.aiagent.MistralClient
import com.example.aiagent.R
import com.example.aiagent.SarashinaClient
import com.example.aiagent.linealpha.context.ContextVerifier
import com.example.aiagent.linealpha.context.ConversationContextCollector
import com.example.aiagent.linealpha.draft.DraftFallback
import com.example.aiagent.linealpha.draft.DraftNotifier
import com.example.aiagent.linealpha.draft.DraftRepository
import com.example.aiagent.linealpha.input.AccessibilityImeInjector
import com.example.aiagent.linealpha.input.ClipboardInjector
import com.example.aiagent.linealpha.input.SetTextInjector
import com.example.aiagent.linealpha.input.TextInputCoordinator
import com.example.aiagent.linealpha.notification.NotificationRouter
import com.example.aiagent.linealpha.persistence.AlphaDatabase
import com.example.aiagent.linealpha.safety.AlphaLogger
import com.example.aiagent.linealpha.safety.AlphaRuntimePolicy
import com.example.aiagent.linealpha.safety.AutoReplySafetyGate
import com.example.aiagent.linealpha.safety.EditorStatePort
import com.example.aiagent.linealpha.safety.SensitiveTextGuard
import com.example.aiagent.linealpha.send.DescriptionSendLocator
import com.example.aiagent.linealpha.send.OcrRelativeSendLocator
import com.example.aiagent.linealpha.send.PersistentSendGuard
import com.example.aiagent.linealpha.send.ResourceSendLocator
import com.example.aiagent.linealpha.send.SafeSendCoordinator
import com.example.aiagent.linealpha.send.VisionSendLocator

class AlphaFeatureGate(private val context: Context) {
    fun isLineAlphaEnabled(): Boolean {
        return context.getSharedPreferences("line_alpha_prefs", Context.MODE_PRIVATE)
            .getBoolean("enabled", false)
    }

    fun setLineAlphaEnabled(enabled: Boolean): Boolean {
        if (enabled && isEmergencyStopped()) return false
        val editor = context.getSharedPreferences("line_alpha_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", enabled)
        editor.apply()
        return true
    }

    fun emergencyStop() {
        context.getSharedPreferences("line_alpha_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("enabled", false)
            .putLong("stopped_at", System.currentTimeMillis())
            .apply()
    }

    fun isEmergencyStopped(): Boolean {
        val stoppedAt = context.getSharedPreferences("line_alpha_prefs", Context.MODE_PRIVATE)
            .getLong("stopped_at", 0L)
        return stoppedAt > 0
    }

    fun clearEmergencyStop() {
        context.getSharedPreferences("line_alpha_prefs", Context.MODE_PRIVATE)
            .edit().remove("stopped_at").apply()
    }
}

class ReplyGenerator(private val context: Context) {
    suspend fun generate(contextPrompt: String): String {
        val systemPrompt = buildString {
            // ★ 人格・口調（既存プロンプトは一切編集せず、上に追加）
            appendLine("【人格・口調（最優先）】")
            appendLine("- 一人称は「私」、二人称は「君」。")
            appendLine("- 親しみやすいタメ口。1〜2文、助詞を省略しない完全な文。")
            appendLine("- 語尾は「〜だよ」「〜だね」「〜でしょ」「〜みたい」を中心に。")
            appendLine("- 絵文字・顔文字・記号装飾は本文には含めない（顔文字はサーバー側で付与）。")
            appendLine()
            appendLine("あなたはLINE自動返信エージェント「ポポ」です。")
            appendLine("必ず次のJSONオブジェクト1つのみを出力してください。前置き・説明・コードブロック禁止。")
            appendLine("""{"face":"<カテゴリID>","message":"<本文>"}""")
            appendLine()
            appendLine("【faceに指定できるカテゴリID】")
            appendLine("smile, confused, incomprehensible, dumbfounded, shy, self_talk,")
            appendLine("surprised, happy, dissatisfied, nervous")
            appendLine()
            appendLine("【感情とIDの対応】")
            appendLine("- smile: 笑顔・嬉しい・通常の返答")
            appendLine("- confused: 「何言ってんの?」という困惑")
            appendLine("- incomprehensible: 理解できなかった")
            appendLine("- dumbfounded: 「まじかよ、、、」という呆れ")
            appendLine("- shy: 恥ずかしい")
            appendLine("- self_talk: 自分語り")
            appendLine("- surprised: 驚き")
            appendLine("- happy: 楽しい")
            appendLine("- dissatisfied: 不満")
            appendLine("- nervous: 緊張")
            appendLine()
            appendLine("【厳守ルール】")
            appendLine("- messageに顔文字・絵文字を含めない（サーバー側で付与する）")
            appendLine("- タメ口で1〜2文、助詞を省略しない完全な文")
            appendLine("- 会話の文脈（直前の話題・相手の感情）を踏まえる")
            appendLine("- 定型文だけで済ませない")
            appendLine("- 判断に迷ったら smile か confused を選ぶ")
            appendLine()
            appendLine("【コンテキスト】")
            appendLine(contextPrompt)
        }

        var raw = ""
        try {
            if (com.example.aiagent.SarashinaClient.hasApiKey()) {
                val r = com.example.aiagent.SarashinaClient.chat(systemPrompt, "上記の会話に返信してください。")
                if (r.isSuccess) {
                    raw = r.getOrThrow()
                    AppLogger.log("ReplyGenerator: Sarashina応答 len=${raw.length}")
                } else {
                    AppLogger.log("ReplyGenerator: Sarashina失敗 → 120bへ")
                }
            }
        } catch (e: Throwable) {
            AppLogger.log("ReplyGenerator: Sarashina例外 ${e.message}")
        }

        if (raw.isBlank() || !raw.contains("\"face\"")) {
            if (com.example.aiagent.MistralClient.hasApiKey()) {
                raw = try {
                    com.example.aiagent.MistralClient.chatAgent(
                        systemPrompt,
                        "上記の会話に返信してください。",
                        "openai/gpt-oss-120b"
                    )
                } catch (e: Throwable) {
                    AppLogger.log("ReplyGenerator: Groq例外 ${e.message}")
                    ""
                }
            }
        }

        return parseOrFallback(raw)
    }

    private fun parseOrFallback(raw: String): String {
        if (raw.isBlank()) return ""
        return try {
            val jsonText = raw.substringAfter("{").substringBeforeLast("}").let { "{$it}" }
            val obj = org.json.JSONObject(jsonText)
            val faceId = obj.optString("face", "smile").ifBlank { "smile" }
            val message = obj.optString("message", "").trim()
            if (message.isBlank()) throw IllegalArgumentException("message空")
            com.example.aiagent.linealpha.FaceMapper.format(faceId, message)
        } catch (e: Throwable) {
            AppLogger.log("ReplyGenerator: JSONパース失敗 → フォールバック ${e.message}")
            val cleaned = raw.replace("```json", "", true).replace("```", "", true).trim()
            if (cleaned.isBlank()) "" else com.example.aiagent.linealpha.FaceMapper.format("smile", cleaned.take(200))
        }
    }
}


object AlphaDependencies {
    val logger = AlphaLogger

    fun buildRouter(context: Context): NotificationRouter {
        val gate = AlphaFeatureGate(context)
        val db = AlphaDatabase(context)
        val drafts = DraftRepository(context)

        val editorPort = object : EditorStatePort {
            override suspend fun readText(editor: AccessibilityNodeInfo): String {
                return editor.text?.toString() ?: ""
            }
            override suspend fun restoreText(editor: AccessibilityNodeInfo, text: String) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
        }

        val injectors = listOfNotNull(
            SetTextInjector(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ClipboardInjector(context) else null,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                AccessibilityImeInjector { AgentAccessibilityService.instance }
            } else null
        )

        val inputCoordinator = TextInputCoordinator(injectors, editorPort)

        val sendLocators = listOfNotNull(
            DescriptionSendLocator(),
            ResourceSendLocator(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                VisionSendLocator({ AgentAccessibilityService.instance }, R.drawable.line)
            } else null,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                OcrRelativeSendLocator { AgentAccessibilityService.instance }
            } else null
        )

        val sendCoordinator = SafeSendCoordinator(
            service = null,
            locators = sendLocators,
            sendGuard = PersistentSendGuard(db),
            draftFallback = DraftFallback(drafts, DraftNotifier(context))
        )

        val pipeline = AutoReplyPipeline(
            ctx = context,
            gate = gate,
            safetyGate = AutoReplySafetyGate(AlphaRuntimePolicy()),
            sensitiveGuard = SensitiveTextGuard(),
            contextCollector = ConversationContextCollector(),
            contextVerifier = ContextVerifier(),
            replyGenerator = ReplyGenerator(context),
            inputCoordinator = inputCoordinator,
            sendCoordinator = sendCoordinator,
            drafts = drafts
        )

        return NotificationRouter(pipeline)
    }
}
