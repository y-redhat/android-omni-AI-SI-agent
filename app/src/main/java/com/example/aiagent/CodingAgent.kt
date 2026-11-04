package com.example.aiagent

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Beam 1.0 をコーディングエージェントとして動かすループ。
 * - Beamは「次のアクション」をJSONで返す
 * - ツール実行結果を会話履歴に積み、再びBeamに渡す
 * - 完了JSON（{"tool":"done","summary":"..."}）または最大イテレーションで終了
 */
object CodingAgent {

    private const val MAX_ITERATIONS = 15
    private const val WORKSPACE_DIR = "coding_workspace"

    /** 作業ディレクトリ（アプリ内部） */
    fun workspaceDir(context: Context): File =
        File(context.filesDir, WORKSPACE_DIR).apply { mkdirs() }

    /**
     * コーディングタスクを実行する。
     * @param onLog 進捗ログのコールバック（UIに流す用）
     */
    suspend fun run(
        context: Context,
        userText: String,
        onLog: (String) -> Unit = {}
    ): String = withContext(Dispatchers.IO) {
        if (!BeamClient.hasApiKey()) {
            val msg = "Beam APIキーが未設定だよ。設定画面で設定してね。"
            onLog(msg)
            return@withContext msg
        }

        val workDir = workspaceDir(context)
        val systemPrompt = buildSystemPrompt(workDir.absolutePath)
        val messages = mutableListOf<Pair<String, String>>()
        val safeUserText = com.example.aiagent.PiiMasker.mask(userText)
        messages.add("user" to "タスク: $safeUserText")

        onLog("CodingAgent: 開始 タスク=「${safeUserText.take(60)}」")

        var lastSummary = ""
        for (iteration in 1..MAX_ITERATIONS) {
            onLog("--- Iteration $iteration/$MAX_ITERATIONS ---")

            val response = BeamClient.chat(systemPrompt, messages).getOrElse { e ->
                val err = "Beam呼び出し失敗: ${e.message}"
                onLog(err)
                return@withContext err
            }
            onLog("Beam応答: ${response.take(200)}")

            val action = parseAction(response)
            if (action == null) {
                messages.add("assistant" to response)
                messages.add("user" to "次のアクションをJSONで返してください。形式: {\"tool\":\"...\",\"args\":{...}}")
                continue
            }

            val tool = action.optString("tool")
            val args = action.optJSONObject("args") ?: JSONObject()

            when (tool) {
                "done" -> {
                    lastSummary = action.optString("summary", "完了したよ。")
                    onLog("CodingAgent: 完了 summary=${lastSummary.take(100)}")
                    return@withContext lastSummary
                }
                "write_file" -> {
                    val relPath = args.optString("path")
                    val content = args.optString("content")
                    val result = writeFile(workDir, relPath, content)
                    onLog("write_file[$relPath] ${result.take(80)}")
                    messages.add("assistant" to response)
                    messages.add("user" to "[write_file結果] $result")
                }
                "read_file" -> {
                    val relPath = args.optString("path")
                    val result = readFile(workDir, relPath)
                    onLog("read_file[$relPath] ${result.take(80)}")
                    messages.add("assistant" to response)
                    messages.add("user" to "[read_file結果]\n$result")
                }
                "list_files" -> {
                    val subPath = args.optString("path", "")
                    val result = listFiles(workDir, subPath)
                    onLog("list_files ${result.take(120)}")
                    messages.add("assistant" to response)
                    messages.add("user" to "[list_files結果]\n$result")
                }
                "run_command" -> {
                    val cmd = args.optString("command")
                    val result = runShell(context, cmd)
                    onLog("run_command[${cmd.take(40)}] ${result.take(80)}")
                    messages.add("assistant" to response)
                    messages.add("user" to "[run_command結果]\n$result")
                }
                else -> {
                    onLog("未知ツール: $tool")
                    messages.add("assistant" to response)
                    messages.add("user" to "未知のツールです。利用可能: write_file, read_file, list_files, run_command, done")
                }
            }
            delay(300)
        }

        val timeoutMsg = "最大イテレーション($MAX_ITERATIONS)到達。途中結果: ${lastSummary.ifBlank { "未完了" }}"
        onLog(timeoutMsg)
        timeoutMsg
    }

    private fun buildSystemPrompt(workDir: String): String = """
        あなたはコーディングエージェント「Beam」。ユーザーのタスクを自律的に完了してください。

        【作業ディレクトリ】
        $workDir

        【出力形式（厳守）】
        必ずJSONオブジェクト1つのみ。説明文禁止。
        各ターンで「次に実行するアクション」を1つだけ返してください。

        完了したら: {"tool":"done","summary":"完了報告文"}

        【利用可能ツール】
        - {"tool":"write_file","args":{"path":"相対パス","content":"ファイル内容"}}
        - {"tool":"read_file","args":{"path":"相対パス"}}
        - {"tool":"list_files","args":{"path":"サブディレクトリ(省略可)"}}
        - {"tool":"run_command","args":{"command":"シェルコマンド"}}
        - {"tool":"done","args":{}}

        【ルール】
        - パスは作業ディレクトリからの相対パス
        - ファイル生成後、必要ならrun_commandでテスト
        - テスト失敗時は修正して再実行
        - 最大15ターンで完了させる（超過すると強制終了）
        - 中間報告は不要、最終的なsummaryだけ返す

        【例】
        タスク「FizzBuzz.pyを作成」
        → {"tool":"write_file","args":{"path":"FizzBuzz.py","content":"for i in range(1,101):\n    ..."}}
        （次のターンで結果を受け取り）
        → {"tool":"done","summary":"FizzBuzz.pyを作成しました"}
    """.trimIndent()

    private fun parseAction(raw: String): JSONObject? {
        val cleaned = raw.replace("```json", "", true).replace("```", "", true).trim()
        val start = cleaned.indexOf('{')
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
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) { end = i; break }
                    }
                }
            }
        }
        if (end == -1) return null
        return try {
            JSONObject(cleaned.substring(start, end + 1))
        } catch (e: Throwable) { null }
    }

    private fun writeFile(workDir: File, relPath: String, content: String): String {
        return try {
            val safe = sanitizePath(relPath)
            val f = File(workDir, safe)
            f.parentFile?.mkdirs()
            f.writeText(content)
            "成功: ${f.relativeTo(workDir).path} (${content.length}文字)"
        } catch (e: Throwable) {
            "失敗: ${e.message}"
        }
    }

    private fun readFile(workDir: File, relPath: String): String {
        return try {
            val safe = sanitizePath(relPath)
            val f = File(workDir, safe)
            if (!f.exists()) "失敗: ファイル不在 $relPath"
            else f.readText().take(8000)
        } catch (e: Throwable) {
            "失敗: ${e.message}"
        }
    }

    private fun listFiles(workDir: File, subPath: String): String {
        return try {
            val target = if (subPath.isBlank()) workDir else File(workDir, sanitizePath(subPath))
            if (!target.exists()) return "失敗: パス不在"
            target.listFiles()?.joinToString("\n") { f ->
                val rel = f.relativeTo(workDir).path
                if (f.isDirectory) "[DIR] $rel" else "[FILE] $rel (${f.length()}B)"
            } ?: "空"
        } catch (e: Throwable) {
            "失敗: ${e.message}"
        }
    }

    private val DANGEROUS_COMMANDS = listOf(
        "rm -rf /", "rm -rf /*", ":(){ :|:& };:", "mkfs", "dd if=",
        "chmod -R 777 /", "shutdown", "reboot"
    )

    private fun isDangerous(cmd: String): Boolean {
        val lower = cmd.lowercase()
        return DANGEROUS_COMMANDS.any { lower.contains(it.lowercase()) }
    }

    private fun runShell(context: Context, cmd: String): String {
        if (isDangerous(cmd)) {
            return "失敗: 危険なコマンドのため実行拒否（$cmd）"
        }
        return try {
            if (!TermuxBridge.runCommand(context, cmd)) {
                "失敗: Termuxコマンド送信できず"
            } else {
                "成功: コマンド送信完了（結果はTermux側で確認）"
            }
        } catch (e: Throwable) {
            "失敗: ${e.message}"
        }
    }

    /** パストラバーサル防止 */
    private fun sanitizePath(path: String): String {
        val p = path.replace("\\", "/").trimStart('/')
        if (p.contains("..")) throw IllegalArgumentException("不正なパス: $path")
        return p
    }
}
