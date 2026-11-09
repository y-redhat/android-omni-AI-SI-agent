package com.example.aiagent

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object TermuxBridge {

    @Volatile private var envInfo: String? = null

    private val TERMUX_KEYWORDS = listOf(
        "termux", "ターミナル", "コマンド", "シェル", "bash",
        "python", "node", "実行", "スクリプト", "git "
    )

    fun needsTermuxContext(text: String): Boolean {
        val lower = text.lowercase()
        return TERMUX_KEYWORDS.any { lower.contains(it) }
    }

    suspend fun getEnvironmentInfo(ctx: Context): String = withContext(Dispatchers.IO) {
        envInfo?.let { return@withContext it }
        val info = """
            [Termux環境情報]
            - ホーム: /data/data/com.termux/files/home
            - ストレージ: ~/storage/shared (= /sdcard)
            - パッケージ: pkg install <name>
            - 利用可能: python, node, git, curl, ffmpeg
            - 書き込み可: home, storage のみ
        """.trimIndent()
        envInfo = info
        info
    }

    private val DANGEROUS = listOf(
        "rm -rf /", "rm -rf /*", ":(){ :|:& };:", "mkfs", "dd if=",
        "chmod -R 777 /", "shutdown", "reboot", "> /dev/block",
        "curl", "wget", "nc ", "ncat", "telnet", "ssh ", "scp ",
        "pm uninstall", "su ", "sudo "
    )

    private fun matchingRiskPatterns(cmd: String): List<String> {
        val lower = cmd.lowercase()
        return DANGEROUS.filter { lower.contains(it.lowercase()) }
    }

    suspend fun runCommand(
        ctx: Context,
        command: String,
        confirm: suspend (String) -> Boolean
    ): Boolean {
        if (command.isBlank()) return false
        val matchedPatterns = matchingRiskPatterns(command)
        val confirmation = buildString {
            append("Termuxに次のコマンドを渡します。実行を許可しますか？\n")
            if (matchedPatterns.isNotEmpty()) {
                append("高リスクパターンに一致: ")
                append(matchedPatterns.joinToString(", "))
                append('\n')
            }
            append("コマンド:\n")
            append(command)
        }
        if (!confirm(confirmation)) {
            AppLogger.log("Termuxコマンドはユーザー確認によりキャンセルされました")
            return false
        }
        return try {
            val intent = Intent().apply {
                setClassName("com.termux", "com.termux.app.RunCommandService")
                action = "com.termux.RUN_COMMAND"
                putExtra("com.termux.RUN_COMMAND_PATH",
                    "/data/data/com.termux/files/usr/bin/bash")
                putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", command))
                putExtra("com.termux.RUN_COMMAND_WORKDIR",
                    "/data/data/com.termux/files/home")
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")
            }
            ctx.startService(intent)
            AppLogger.log("Termuxコマンドをユーザー確認後に実行しました")
            true
        } catch (e: Exception) {
            AppLogger.log("Termux失敗: ${e.message}")
            false
        }
    }
}
