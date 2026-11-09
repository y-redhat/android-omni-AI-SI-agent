package com.example.aiagent

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

object ModelSetupManager {

    private const val STT_ASSET_DIR = "models/stt"
    private const val PREF_NAME = "stt_prefs"
    private const val KEY_READY = "stt_ready"

    fun sttDir(ctx: Context): File = File(ctx.filesDir, "models/stt")

    private val STT_FILES = listOf(
        "encoder-epoch-99-avg-1.int8.onnx",
        "decoder-epoch-99-avg-1.int8.onnx",
        "joiner-epoch-99-avg-1.int8.onnx",
        "tokens.txt",
        "silero_vad.onnx"
    )

    private fun isValidModelFile(file: File, minimumBytes: Long = 1024L): Boolean {
        if (!file.isFile || file.length() < minimumBytes) return false
        return try {
            file.inputStream().use { input ->
                val header = ByteArray(128)
                val count = input.read(header)
                val prefix = if (count > 0) String(header, 0, count, Charsets.UTF_8).trimStart() else ""
                !prefix.startsWith("version https://git-lfs.github.com/spec/v1")
            }
        } catch (_: Exception) {
            false
        }
    }

    fun isSttReady(ctx: Context): Boolean =
        STT_FILES.all { name ->
            val minimum = if (name.endsWith(".onnx")) 4096L else 1024L
            isValidModelFile(File(sttDir(ctx), name), minimum)
        }

    fun isSttReadyFast(ctx: Context): Boolean {
        val pref = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (!pref.getBoolean(KEY_READY, false)) return false
        return isSttReady(ctx)
    }

    suspend fun ensureSttModels(
        ctx: Context,
        onProgress: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val target = sttDir(ctx)


        if (isSttReadyFast(ctx)) {
            AppLogger.log("STT: 全ファイル既存 (高速チェック) → スキップ")
            return@withContext true
        }

        target.mkdirs()
        var allOk = true

        for (name in STT_FILES) {
            val out = File(target, name)
            val assetSize = try {
                ctx.assets.open("$STT_ASSET_DIR/$name").use { input ->
                    val size = input.available().toLong()
                    val header = ByteArray(128)
                    val count = input.read(header)
                    val prefix = if (count > 0) String(header, 0, count, Charsets.UTF_8).trimStart() else ""
                    if (size < 1024L || prefix.startsWith("version https://git-lfs.github.com/spec/v1")) {
                        throw IllegalStateException("invalid model asset (size=$size, Git LFS pointer or truncated file)")
                    }
                    size
                }
            } catch (e: Exception) {
                AppLogger.log("STTモデル資産が不正: $name (${e.message})")
                out.delete()
                allOk = false
                continue
            }

            val minimum = if (name.endsWith(".onnx")) 4096L else 1024L
            if (out.exists() && out.length() == assetSize && isValidModelFile(out, minimum)) {
                AppLogger.log("STT既存スキップ: $name (${assetSize} bytes)")
                continue
            }

            onProgress("STTモデル展開中: $name")
            try {
                ctx.assets.open("$STT_ASSET_DIR/$name").use { input ->
                    FileOutputStream(out).use { output ->
                        val buf = ByteArray(256 * 1024)
                        var n: Int
                        while (input.read(buf).also { n = it } > 0) {
                            output.write(buf, 0, n)
                        }
                    }
                }
                if (!isValidModelFile(out, minimum)) {
                    out.delete()
                    AppLogger.log("STT展開後検証失敗: $name")
                    allOk = false
                } else {
                    AppLogger.log("STT展開完了: $name ($assetSize bytes)")
                }
            } catch (e: Exception) {
                AppLogger.log("STT展開失敗 $name: ${e.message}")
                out.delete()
                allOk = false
            }
        }

        if (allOk) {
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_READY, true).apply()
        }

        allOk
    }
}
