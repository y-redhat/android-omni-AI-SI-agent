package com.example.aiagent

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

object MemoStore {

    private const val MAX_MEMO_LENGTH = 2000
    private const val MAX_CONTEXT_CHARS = 3000

    private val dateFmt = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.JAPAN)

    fun memoDir(ctx: Context): File = File(ctx.filesDir, "memos").apply { mkdirs() }

    /** 保存。衝突時は連番付与 */
    fun save(ctx: Context, content: String): File? {
        val trimmed = content.trim().take(MAX_MEMO_LENGTH)
        if (trimmed.length < 2) return null

        val dir = memoDir(ctx)
        val base = "memo_${dateFmt.format(Date())}"
        var file = File(dir, "$base.txt")
        var i = 2
        while (file.exists()) {
            file = File(dir, "${base}_$i.txt")
            i++
            if (i > 100) return null
        }

        return try {
            file.writeText(trimmed)
            file
        } catch (e: Exception) {
            AppLogger.log("メモ保存失敗: ${e.message}")
            null
        }
    }

    fun delete(ctx: Context, query: String): Int {
        val files = memoDir(ctx).listFiles() ?: return 0
        var count = 0
        files.forEach { f ->
            try {
                if (f.readText().contains(query)) {
                    if (f.delete()) count++
                }
            } catch (_: Exception) {}
        }
        return count
    }

    fun loadForContext(ctx: Context): String {
        val files = memoDir(ctx).listFiles()?.sortedByDescending { it.name } ?: return ""
        if (files.isEmpty()) return ""

        val sb = StringBuilder()
        var total = 0
        for (f in files) {
            val text = try { f.readText().trim() } catch (_: Exception) { continue }
            if (text.isEmpty()) continue
            val block = "[メモ ${f.nameWithoutExtension}]\n$text\n"
            if (total + block.length > MAX_CONTEXT_CHARS) {
                sb.append("（古いメモは省略）\n")
                break
            }
            sb.append(block)
            total += block.length
        }
        return sb.toString()
    }

    fun listAll(ctx: Context): List<File> =
        memoDir(ctx).listFiles()?.sortedByDescending { it.name } ?: emptyList()

    fun getCount(ctx: Context): Int = memoDir(ctx).listFiles()?.size ?: 0
}
