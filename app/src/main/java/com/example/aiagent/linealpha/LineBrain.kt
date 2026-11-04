package com.example.aiagent.linealpha

import com.example.aiagent.AgentAccessibilityService
import com.example.aiagent.MistralClient
import com.example.aiagent.PiiMasker
import com.example.aiagent.agent.Risk
import com.example.aiagent.agent.Tool
import com.example.aiagent.agent.ToolEnv
import com.example.aiagent.agent.ToolResult
import com.example.aiagent.agent.ToolRegistry
import com.example.aiagent.agent.params
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

object LineBrain {
    data class Analysis(
        val summary: String,
        val mood: String,
        val openQuestion: String,
        val reply: String,
        val needsUser: Boolean,
        val reason: String
    )

    suspend fun analyze(ctx: LineContext.Ctx, instruction: String): Analysis? {
        if (!MistralClient.hasApiKey()) return null
        val transcript = PiiMasker.mask(ctx.transcript(30))
        val myStyle = ctx.msgs.filter { it.side == LineContext.Side.ME }.takeLast(5)
            .joinToString("\n") { "- ${PiiMasker.mask(it.text)}" }
        val systemPrompt = """
あなたはLINE会話の読解アシスタント。以下は「自分(ユーザー)」と「相手」のログ。必ず次のJSON1つのみを出力。
{"summary":"会話の要点1文","mood":"相手の感情/温度感","open_question":"相手がまだ答えを待っていること(なければ空)","reply":"返信案(本文のみ)","needs_user":true/false,"reason":"needs_userの理由"}
ルール:
- 返信は「相手の最後の発言」への自然な応答を最優先。直前の話題から脱線しない。
- 自分の過去発言の口調・長さ・絵文字の有無を真似る。
- ログにない事実(日時・場所・金額・予定の可否)は作らない。判断が必要なら needs_user=true にして reply は空。
- ユーザーの追加指示があれば最優先で反映する。
""".trimIndent()
        val userMessage = buildString {
            appendLine("[相手との会話: ${PiiMasker.mask(ctx.title)}]")
            appendLine(transcript)
            appendLine()
            appendLine("[自分の最近の口調]")
            appendLine(myStyle)
            appendLine()
            appendLine("[ユーザーの追加指示]")
            append(instruction.takeIf { it.isNotBlank() }?.let(PiiMasker::mask) ?: "なし")
        }
        val raw = try {
            MistralClient.chatAgent(
                systemPrompt,
                userMessage,
                "openai/gpt-oss-120b",
                temperature = 0.3
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        return try {
            val json = raw.substringAfter("{").substringBeforeLast("}").let { "{$it}" }
            val result = JSONObject(json)
            Analysis(
                result.optString("summary"),
                result.optString("mood"),
                result.optString("open_question"),
                result.optString("reply").trim(),
                result.optBoolean("needs_user"),
                result.optString("reason")
            )
        } catch (_: Exception) {
            null
        }
    }
}

object LineTools {
    fun registerAll() {
        ToolRegistry.register(object : Tool {
            override val name = "line_context"
            override val description =
                "開いているLINEトークを自分/相手付きで読み取り、要点・相手の感情・未回答の質問・返信案を返す"
            override val risk = Risk.READ
            override val schema = params(
                Triple("history_pages", "過去ログを遡るページ数(0-3、既定0)", false),
                Triple("instruction", "返信案への追加指示(任意)", false)
            )

            override suspend fun run(args: JSONObject, env: ToolEnv): ToolResult =
                readContext(args)
        })
        ToolRegistry.register(object : Tool {
            override val name = "line_reply"
            override val description =
                "LINE会話を読み取って文脈に沿った返信案を入力欄に入れる。送信はしない"
            override val schema = params(Triple("instruction", "返信内容への指示(任意)", false))

            override suspend fun run(args: JSONObject, env: ToolEnv): ToolResult =
                draftReply(args)
        })
    }

    suspend fun readContext(args: JSONObject): ToolResult {
        val service = AgentAccessibilityService.instance
            ?: return ToolResult.fail("AccessibilityService未接続")
        val context = LineContext.readWithHistory(
            service,
            args.optString("history_pages").toIntOrNull() ?: 0
        ) ?: return ToolResult.fail(
            "LINEのトーク画面が前面にない",
            "open_app で LINE を開き、open_chat で相手を開く"
        )
        if (context.msgs.isEmpty()) return ToolResult.fail(
            "メッセージを検出できない",
            "画面上に会話が表示されているか確認"
        )

        val analysis = LineBrain.analyze(context, args.optString("instruction"))
        return if (analysis == null) {
            ToolResult.fail("会話分析に失敗しました", "Groq APIキーと通信状態を確認")
        } else {
            ToolResult.ok(buildString {
                appendLine("相手: ${context.title}")
                appendLine("--- 会話 ---")
                appendLine(context.transcript())
                if (context.draft.isNotBlank()) appendLine("入力欄の下書き: ${context.draft}")
                appendLine("--- 分析 ---")
                appendLine("要点: ${analysis.summary}")
                appendLine("温度感: ${analysis.mood}")
                appendLine("未回答: ${analysis.openQuestion}")
                appendLine("返信案: ${analysis.reply}")
                append("要確認: ${analysis.needsUser} ${analysis.reason}")
            })
        }
    }

    suspend fun draftReply(args: JSONObject): ToolResult {
        val service = AgentAccessibilityService.instance
            ?: return ToolResult.fail("AccessibilityService未接続")
        val context = LineContext.read(service)
            ?: return ToolResult.fail("LINEのトーク画面が前面にない")
        if (context.msgs.isEmpty()) {
            return ToolResult.fail("メッセージを検出できない", "画面上に会話が表示されているか確認")
        }
        if (context.draft.isNotBlank()) {
            return ToolResult.fail("入力欄に既存の下書きがあります", "下書きを確認または消してから再実行")
        }
        val analysis = LineBrain.analyze(context, args.optString("instruction"))
            ?: return ToolResult.fail("分析に失敗しました", "Groq APIキーと通信状態を確認")
        if (analysis.needsUser || analysis.reply.isBlank()) {
            return ToolResult.fail(
                "ユーザー判断が必要: ${analysis.reason}",
                "判断内容を確認してから返信案を作り直す"
            )
        }
        val current = LineContext.read(service)
            ?: return ToolResult.fail("LINEのトーク画面が前面から切り替わりました")
        val previousLastMessage = context.msgs.lastOrNull { it.side != LineContext.Side.SYSTEM }
        val currentLastMessage = current.msgs.lastOrNull { it.side != LineContext.Side.SYSTEM }
        if (current.title != context.title ||
            previousLastMessage?.let { it.side to it.text } != currentLastMessage?.let { it.side to it.text }) {
            return ToolResult.fail("分析中に会話が更新または切り替わりました", "最新の会話を再確認してから再実行")
        }
        if (current.draft.isNotBlank()) {
            return ToolResult.fail("入力欄に既存の下書きがあります", "下書きを確認または消してから再実行")
        }
        return if (service.setEditorText(analysis.reply)) {
            ToolResult.ok("入力した返信: ${analysis.reply}（送信はまだ）")
        } else {
            ToolResult.fail("返信案を入力できませんでした")
        }
    }
}
