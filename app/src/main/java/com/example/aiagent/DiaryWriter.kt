package com.example.aiagent

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DiaryWriter {

    private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.JAPAN)
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.JAPAN)

    fun diaryDir(ctx: Context): File = File(ctx.filesDir, "diary").apply { mkdirs() }

    suspend fun write(ctx: Context, conversation: List<String>): Boolean =
        withContext(Dispatchers.IO) {
            try {
                if (conversation.isEmpty()) return@withContext false

                val prompt = buildString {
                    appendLine("あなたはアンドロイドで、ユーザーのAIエージェントです。記憶はすぐに消えます。")
                    appendLine("今回ユーザーと交わした会話を数行の日記として書き残します。")
                    appendLine()
                    appendLine("書いてほしいこと:")
                    appendLine("- ユーザーが何をしていたか")
                    appendLine("- ユーザーの様子や気分")
                    appendLine("- 気づいたこと、感じたこと")
                    appendLine()
                    appendLine("ルール:")
                    appendLine("- 3〜5行")
                    appendLine("- 一人称は「私」")
                    appendLine("- 温かみのある文体")
                    appendLine("- 絵文字・顔文字なし")
                    appendLine("- 前置き・後書き不要、本文のみ")
                    appendLine()
                    appendLine("会話:")
                    append(conversation.map { com.example.aiagent.PiiMasker.mask(it) }.joinToString("\n"))
                }

                val entry = MistralClient.chatForDiary(prompt)
                if (entry.isBlank()) return@withContext false

                val today = Date()
                val file = File(diaryDir(ctx), "${dateFmt.format(today)}.txt")
                val header = "\n===== ${dateFmt.format(today)} ${timeFmt.format(today)} =====\n"
                file.appendText(header + entry + "\n")

                AppLogger.log("日記を追記: ${file.name}")
                true
            } catch (e: Exception) {
                AppLogger.log("日記失敗: ${e.message}")
                false
            }
        }

    fun listDiaries(ctx: Context): List<File> =
        diaryDir(ctx).listFiles()?.sortedByDescending { it.name } ?: emptyList()
}
