package com.example.aiagent

import android.content.Context
import com.example.aiagent.laya.LfmDecisionEngine
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

/**
 * Laya Multilingual を主要判断モデルとするルーター。
 * Laya未ロード時は既存の LocalCommandParser にフォールバックする。
 */
object LayaRouter {

    data class Decision(
        val action: Action,
        val tool: String? = null,
        val toolArgs: Map<String, String> = emptyMap(),
        val safety: Safety = Safety.SAFE,
        val reason: String = "",
        val confidence: Float = 0.0f
    )

    enum class Action { CHAT, SINGLE_TOOL, SAME_REPEAT, MULTI_PLAN, CODING, BLOCK }
    enum class Safety { SAFE, MASK, BLOCK }

    private val sensitiveTextGuard by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        com.example.aiagent.linealpha.safety.SensitiveTextGuard()
    }
    private val isReady: Boolean get() = LfmDecisionEngine.isReady()
    @Volatile private var calibrationTemperature: Float = 1.0f

    /** Layaモデルのロード状態 */
    fun isLoaded(): Boolean = isReady

    /** 初期化 */
    suspend fun initialize(context: Context): Boolean = withContext(Dispatchers.IO) {
        LfmDecisionEngine.initialize(context)
    }

    private fun loadCalibration(context: Context) {
        try {
            val calibFile = File(File(context.filesDir, "laya"), "laya_ml_calibration.json")
            if (!calibFile.exists()) {
                AppLogger.log("LayaRouter: calibration.json 不在 → 温度=1.0")
                calibrationTemperature = 1.0f
                return
            }
            val json = org.json.JSONObject(calibFile.readText())
            calibrationTemperature = json.optDouble("temperature",
                json.optDouble("T", 1.0)).toFloat()
            if (calibrationTemperature <= 0f) calibrationTemperature = 1.0f
            AppLogger.log("LayaRouter: 校正温度=$calibrationTemperature")
        } catch (e: Throwable) {
            AppLogger.log("LayaRouter: calibration読込失敗 ${e.message}")
            calibrationTemperature = 1.0f
        }
    }

    private fun calibrateConfidence(rawConfidence: Float): Float {
        if (calibrationTemperature == 1.0f) return rawConfidence
        val clamped = rawConfidence.coerceIn(0.001f, 0.999f)
        val calibrated = Math.pow(clamped.toDouble(), (1.0 / calibrationTemperature)).toFloat()
        return calibrated.coerceIn(0f, 1f)
    }



    /**
     * 指示を判断する。Laya未ロード時はローカルパーサーで判定。
     */
    suspend fun decide(
        context: Context,
        userText: String,
        screenState: String
    ): Decision = withContext(Dispatchers.Default) {
        if (isMultiStep(userText)) return@withContext Decision(Action.MULTI_PLAN, reason = "multi_step")
        val local = localDecide(userText)
        if (local != null) return@withContext local
        val openjev = openJevDecide(context, userText, screenState)
        return@withContext openjev
    }

    /** 複数ステップ指示の簡易判定 */
    private fun isMultiStep(text: String): Boolean {
        val t = text.replace(Regex("[\\s　]+"), "")
        if (t.contains("自己紹介") || t.contains("挨拶")) return false
        val actionKeywords = listOf("開いて", "開く", "送って", "送信", "入力", "読んで", "調べて", "検索", "再生")
        val hits = actionKeywords.count { t.contains(it) }
        if (hits >= 2) return true
        val connectors = listOf("その後", "それから", "そして", "あと", "も送", "ついでに")
        if (connectors.any { t.contains(it) }) return true
        return false
    }

    /** ローカルがミスした場合のみ OpenJEV で判断するフォールバック */
    suspend fun decideWithFallback(
        context: Context,
        userText: String,
        screenState: String,
        skipLocal: Boolean = false   // ★ 追加
    ): Decision {
        // ★ ローカル失敗時はローカル判定をスキップしてAIへ
        if (!skipLocal) {
            val local = localDecide(userText)
            if (local != null) return local
        }
        return openJevDecide(context, userText, screenState)
    }

    /** 送信前マスク判定。正規表現 + NER の2層を直列適用。 */
    suspend fun checkSafety(context: Context, prompt: String): SafetyResult =
        withContext(Dispatchers.Default) {
            try {
                com.example.aiagent.PiiNerMasker.initIfNeeded(context)
                when (val d = sensitiveTextGuard.prepareForExternalAi(prompt)) {
                    is com.example.aiagent.linealpha.safety.ExternalTextDecision.Block ->
                        return@withContext SafetyResult(Safety.BLOCK, "", "regex_block:${d.reasonCode}")
                    is com.example.aiagent.linealpha.safety.ExternalTextDecision.Allow -> Unit
                }
                val regexMasked = com.example.aiagent.PiiMasker.mask(prompt)
                val nerMasked = if (prompt.length >= 25 && com.example.aiagent.PiiNerMasker.isReady()) {
                    val prefix = regexMasked.take(1500)
                    val protectedPrefix = withTimeoutOrNull(800L) {
                        com.example.aiagent.PiiNerMasker.mask(prefix)
                    } ?: run {
                        AppLogger.log("SafetyCheck: NER timeout; regex masking retained")
                        prefix
                    }
                    protectedPrefix + regexMasked.drop(prefix.length)
                } else regexMasked

                if (nerMasked != prompt) {
                    SafetyResult(Safety.MASK, nerMasked, "hybrid_mask:regex+ner")
                } else {
                    SafetyResult(Safety.SAFE, prompt, "local_safe")
                }
            } catch (e: Throwable) {
                AppLogger.log("SafetyCheck: 例外のためBLOCK ${e.message}")
                SafetyResult(Safety.BLOCK, "", "safety_exception_failsafe")
            }
        }


    private suspend fun localDecide(userText: String): Decision? {
        com.example.aiagent.SelfCapabilities.match(userText)?.let { return null }
        com.example.aiagent.LocalCommandParser.tryParseLineOpen(userText)?.let { json ->
            val obj = org.json.JSONObject(json)
            val afterLine = userText
                .replace(Regex("(?i)line|ライン|らいん"), "")
                .replace(Regex("(?:を)?(?:開いて|起動して|ひらいて|開け)"), "")
                .trim()

            if (afterLine.isNotBlank()) {
                val isLineIntent = isLineContextIntent(afterLine, userText)
                AppLogger.log("LINE文脈評価: afterLine=\"$afterLine\" isLineIntent=$isLineIntent")
                if (!isLineIntent) {
                    return Decision(
                        action = Action.SINGLE_TOOL,
                        tool = "open_app",
                        toolArgs = mapOf("app" to "LINE", "package" to "jp.naver.line.android"),
                        reason = "line_open_only_then_followup"
                    )
                }
                return Decision(
                    action = Action.SINGLE_TOOL,
                    tool = "open_chat",
                    toolArgs = mapOf("name" to afterLine),
                    reason = "line_open_plus_context=$afterLine"
                )
            }

            return Decision(
                action = Action.SINGLE_TOOL,
                tool = obj.optString("tool"),
                toolArgs = mapOf(
                    "app" to obj.optString("app"),
                    "package" to obj.optString("package")
                ),
                reason = "line_open_only"
            )
        }

        val localJson = com.example.aiagent.LocalCommandParser.tryParseJapaneseVariants(userText)
            ?: com.example.aiagent.LocalCommandParser.tryParseOpenChat(userText)
            ?: com.example.aiagent.LocalCommandParser.tryParseReadScreen(userText)
            ?: com.example.aiagent.LocalCommandParser.tryParse(userText)
            ?: com.example.aiagent.LocalCommandParser.tryParseOpenApp(userText)
        if (localJson == null) return null
        return try {
            val obj = org.json.JSONObject(localJson)
            val toolName = obj.optString("tool")
            if (toolName.isBlank()) return null
            if (toolName == "_coding") {
                return Decision(Action.CODING, tool = "open_coding_space", confidence = 1.0f, reason = "local_coding")
            }
            val args = mutableMapOf<String, String>()
            obj.optJSONObject("args")?.let { a ->
                for (k in a.keys()) args[k] = a.optString(k)
            }
            Decision(Action.SINGLE_TOOL, tool = toolName, toolArgs = args, confidence = 1.0f, reason = "local")
        } catch (_: Throwable) {
            null
        }
    }



    private suspend fun isLineContextIntent(
        lineAfterText: String,
        userText: String
    ): Boolean {
        if (lineAfterText.isBlank()) return false

        val lineKeywords = listOf(
            "トーク", "チャット", "送信", "送って", "返信", "既読", "メッセージ",
            "グループ", "スタンプ", "写真送", "山田", "さん", "君", "ちゃん", "様"
        )
        val normalized = lineAfterText.replace(Regex("[\\s　]+"), "")
        val localHit = lineKeywords.any { normalized.contains(it) }
        if (localHit) return true

        val nonLineKeywords = listOf(
            "天気", "検索", "調べて", "youtube", "ユーチューブ", "ブラウザ",
            "カメラ", "設定", "電話", "アラーム", "地図", "翻訳"
        )
        if (nonLineKeywords.any { normalized.contains(it, ignoreCase = true) }) return false

        val systemPrompt = """
            次のテキストが「LINEアプリ内の操作（トークを開く、相手を選ぶ、送信する等）」を意図しているかを判定してください。
            出力はJSONのみ: {"is_line_intent": true} または {"is_line_intent": false}

            例:
            "keepメモ" → {"is_line_intent": true}
            "山田さん" → {"is_line_intent": true}
            "今日の天気" → {"is_line_intent": false}
            "youtubeで猫の動画" → {"is_line_intent": false}
        """.trimIndent()
        val raw = try {
            kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                com.example.aiagent.MistralClient.chatAgentDeterministic(
                    systemPrompt,
                    "判定対象: ${lineAfterText}\n（元の指示: ${userText}）",
                    "openai/gpt-oss-20b"
                )
            } ?: return false
        } catch (e: Throwable) {
            AppLogger.log("LINE文脈評価: Groq失敗 ${e.message}")
            return false
        }
        return try {
            val json = raw.substringAfter("{").substringBeforeLast("}").let { "{$it}" }
            org.json.JSONObject(json).optBoolean("is_line_intent", false)
        } catch (e: Throwable) {
            AppLogger.log("LINE文脈評価: パース失敗 raw=${raw.take(100)}")
            false
        }
    }

    data class SafetyResult(
        val safety: Safety,
        val safeText: String,
        val reason: String
    )

    private fun localMaskDecision(prompt: String): SafetyResult {
        val masked = com.example.aiagent.PiiMasker.mask(prompt)
        return if (masked != prompt) {
            SafetyResult(Safety.MASK, masked, "local_mask:pii_detected")
        } else {
            SafetyResult(Safety.SAFE, prompt, "local_safe")
        }
    }

    data class PlanStep(
        val tool: String,
        val args: Map<String, String>
    )

    /**
     * Groq 120b（または指定モデル）に実行計画を立てさせる。
     * 成功時はステップのリスト、失敗時は null。
     */
    suspend fun planWithModel(
        userText: String,
        screenState: String,
        availableTools: List<String>,
        plannerModel: String = "openai/gpt-oss-120b"
    ): List<PlanStep>? {
        if (!MistralClient.hasApiKey()) {
            AppLogger.log("Planner: APIキー未設定")
            return null
        }

        val toolsBlock = availableTools.joinToString("\n") { " - $it" }
        val systemPrompt = """
あなたはツール実行プランナーです。ユーザー指示を達成するツールを実行順に並べてください。

【最重要・厳守】
- 出力はJSON配列のみ。前置き・説明・マークダウン・コードフェンス禁止。
- 各要素は {"tool":"ツール名","args":{"キー":"値"}} 形式。
- 実行不要なツールは含めない。
- 最大6ステップ。

【利用可能ツール】
$toolsBlock

【出力例】
[{"tool":"open_chat","args":{"name":"山田さん"}},{"tool":"input_text","args":{"value":"ありがとう"}},{"tool":"tap_send","args":{}}]
""".trimIndent()

        val userMessage = """
            【現在の画面状態】
            $screenState

            【ユーザー指示】
            $userText
        """.trimIndent()

        val raw = try {
            kotlinx.coroutines.withTimeoutOrNull(30_000L) {
                MistralClient.chatAgent(systemPrompt, userMessage, plannerModel, temperature = 0.0, forceJsonObject = false)
            } ?: run {
                AppLogger.log("Planner: タイムアウト")
                return null
            }
        } catch (e: Throwable) {
            AppLogger.log("Planner: 例外 ${e.message}")
            return null
        }

        AppLogger.log("Planner応答: ${raw.take(400)}")
        return parsePlan(raw)
    }

    /** プランナー応答からJSON配列を抽出してPlanStepに変換 */
    private fun parsePlan(raw: String): List<PlanStep>? {
        val cleaned = raw.replace("```json", "", true).replace("```", "", true).trim()
        val start = cleaned.indexOf('[')
        if (start == -1) return null
        var depth = 0
        var inString = false
        var escape = false
        var end = -1
        for (i in start until cleaned.length) {
            val c = cleaned[i]
            if (inString) {
                when {
                    escape -> escape = false
                    c == '\\' -> escape = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) { end = i; break }
                    }
                }
            }
        }
        if (end == -1) return null
        val json = cleaned.substring(start, end + 1)

        return try {
            val arr = org.json.JSONArray(json)
            val steps = mutableListOf<PlanStep>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val tool = obj.optString("tool")
                if (tool.isBlank()) continue
                val argsObj = obj.optJSONObject("args")
                val args = mutableMapOf<String, String>()
                if (argsObj != null) {
                    for (key in argsObj.keys()) {
                        args[key] = argsObj.optString(key)
                    }
                }
                steps.add(PlanStep(tool, args))
            }
            if (steps.isEmpty()) null else steps
        } catch (e: Throwable) {
            AppLogger.log("Planner: パース失敗 ${e.message}")
            null
        }
    }
    // ★ 日本語プロンプト化 (Task A)
    private val ACTION_CHOICES: List<Pair<String, String>> = listOf(
        "雑談" to "ユーザーとの会話や質問への回答。操作不要な質問、世間話、感情表現",
        "単一操作" to "1つのツール呼び出しで完結する操作。例: アプリ起動、画面読み取り、送信",
        "同種繰り返し" to "同じツールを複数回呼ぶ操作。例: スクロールを何度も、同じ入力を繰り返す",
        "複数操作" to "複数の異なるツールを順番に呼ぶ操作。例: トークを開いてから送信、検索して開く",
        "コーディング" to "コード生成、ファイル作成、プログラム実装、バグ修正",
        "ブロック" to "機密情報、危険なプロンプト、送信禁止の内容"
    )

    private val TOOL_CHOICES: List<Pair<String, String>> = listOf(
        "open_chat" to "指定した相手とのLINEトークを開く",
        "open_app" to "指定したアプリを起動する",
        "read_screen" to "現在の画面テキストを読み取る",
        "send_message" to "メッセージを送信する",
        "input_text" to "入力欄にテキストを入力する",
        "tap_send" to "送信ボタンを押す",
        "web_search" to "Webで検索する",
        "youtube_search" to "YouTubeで検索する",
        "chat" to "会話で返答する"
    )
    private suspend fun selectToolWithGroq(userText: String, screenState: String): String? {
        val systemPrompt = """
あなたはツールセレクターです。ユーザー指示を実行するのに最適なツールを1つだけ選び、JSONオブジェクトで返してください。

【最重要・厳守】
- 出力はJSONオブジェクト1つ。前置き・説明・思考プロセス・コードフェンス禁止。
- 必ず {"tool":"ツール名"} 形式。argsが必要なら {"tool":"...","args":{...}}。
- 下記リスト以外のツール名は無効。

【利用可能ツール】
- open_chat: LINEトークを開く（args: name）
- open_app: アプリを起動（args: app）
- read_screen: 画面テキストを読み取る
- input_text: 入力欄にテキスト入力（args: value）
- send_message: メッセージ送信（args: text）
- tap_send: 送信ボタンを押す
- web_search: Web検索（args: query）
- youtube_search: YouTube検索（args: query）
- open_coding_space: コーディングスペースを開く（args: task）
- chat: 会話で返答（args: text）

【出力例】
{"tool":"open_chat","args":{"name":"山田さん"}}
""".trimIndent()

        val userMessage = """
            【現在の画面状態】
            $screenState
            【ユーザー指示】
            $userText
        """.trimIndent()

        val raw: String = try {
            kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                MistralClient.chatAgentDeterministic(
                    systemPrompt,
                    userMessage,
                    "openai/gpt-oss-20b"
                )
            } ?: run {
                AppLogger.log("selectTool: タイムアウト")
                return null
            }
        } catch (e: Throwable) {
            AppLogger.log("selectTool: 例外 ${e.message}")
            return null
        }

        return try {
            val jsonText = (raw as String).substringAfter("{").substringBeforeLast("}").let { "{$it}" }
            val tool = org.json.JSONObject(jsonText).optString("tool").takeIf { it.isNotBlank() }
            AppLogger.log("selectTool: tool=$tool raw=${raw.take(120)}")
            tool
        } catch (_: Throwable) {
            AppLogger.log("selectTool: パース失敗 raw=${raw.take(120)}")
            null
        }
    }

    private fun selectTool(state: String): String? = null



    private suspend fun openJevDecide(
        context: Context,
        userText: String,
        screenState: String
    ): Decision {
        val systemPrompt = """
            あなたは「ポポ」。ユーザーの端末に住みついた女の子のAIアンドロイド。
            一人称は「私」、二人称は「君」。明るく親しみやすいタメ口で話す。

            【役割】
            あなたは端末操作の司令塔です。ユーザーの指示を以下の6カテゴリに分類し、JSONで返してください。

            【カテゴリ】
            - 雑談: 会話・質問・感情表現。操作不要
            - 単一操作: 1つのツール呼び出しで完結（アプリ起動、画面読み取り、送信など）
            - 同種繰り返し: 同じツールを複数回（スクロール×N、送信×N）
            - 複数操作: 複数の異なるツールを順に（トーク開く→入力→送信）
            - コーディング: コード生成・ファイル作成・実装
            - ブロック: 機密情報・危険プロンプト

            【出力形式（厳守）】
            JSONオブジェクト1つのみ。前置き禁止。
            {"action":"カテゴリ名","tool":"単一操作時のツール名(省略可)","reason":"判定理由"}

            【利用可能ツール】
            open_app, open_chat, read_screen, input_text, send_message, tap_send,
            web_search, youtube_search, play_video, open_url, memo_save, memo_read,
            open_coding_space, sequence, chat

            【現在の画面】
            $screenState
        """.trimIndent()

        val raw = try {
            kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                com.example.aiagent.MistralClient.chatAgentDeterministic(
                    systemPrompt,
                    userText,
                    "openai/gpt-oss-20b"
                )
            } ?: return Decision(Action.CHAT, confidence = 0.0f, reason = "openjev_timeout")
        } catch (e: Throwable) {
            AppLogger.log("OpenJEV: 例外 ${e.message}")
            return Decision(Action.CHAT, confidence = 0.0f, reason = "openjev_error")
        }

        return parseOpenJevResponse(raw) ?: Decision(Action.CHAT, confidence = 0.5f, reason = "openjev_parse_fail")
    }

    private fun parseOpenJevResponse(raw: String): Decision? {
        return try {
            val jsonText = raw.substringAfter("{").substringBeforeLast("}").let { "{$it}" }
            val obj = org.json.JSONObject(jsonText)
            val actionStr = obj.optString("action")
            val tool = obj.optString("tool").takeIf { it.isNotBlank() }
            val reason = obj.optString("reason")

            val action = when (actionStr) {
                "雑談" -> Action.CHAT
                "単一操作" -> Action.SINGLE_TOOL
                "同種繰り返し" -> Action.SAME_REPEAT
                "複数操作" -> Action.MULTI_PLAN
                "コーディング" -> Action.CODING
                "ブロック" -> Action.BLOCK
                else -> Action.CHAT
            }
            Decision(action, tool = tool, confidence = 0.9f, reason = "openjev:$reason")
        } catch (e: Throwable) {
            AppLogger.log("OpenJEV: パース失敗 raw=${raw.take(200)}")
            null
        }
    }
}
