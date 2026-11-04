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

    private fun isDangerous(cmd: String): Boolean {
        val lower = cmd.lowercase()
        return DANGEROUS.any { lower.contains(it.lowercase()) }
    }

    fun runCommand(ctx: Context, command: String): Boolean {
        if (isDangerous(command)) {
            AppLogger.log("Termux: 危険コマンドブロック $command")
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
            AppLogger.log("Termux: $command")
            true
        } catch (e: Exception) {
            AppLogger.log("Termux失敗: ${e.message}")
            false
        }
    }
}
