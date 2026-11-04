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

    fun isSttReady(ctx: Context): Boolean =
        STT_FILES.all { File(sttDir(ctx), it).let { f -> f.exists() && f.length() > 0 } }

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

        // 早期チェック: 全ファイルが既に存在すれば速やかに成功を返す
        if (isSttReadyFast(ctx)) {
            AppLogger.log("STT: 全ファイル既存 (高速チェック) → スキップ")
            return@withContext true
        }

        target.mkdirs()
        var allOk = true

        for (name in STT_FILES) {
            val out = File(target, name)
            val assetSize = try {
                ctx.assets.open("$STT_ASSET_DIR/$name").use { it.available().toLong() }
            } catch (e: Exception) {
                AppLogger.log("assets に $name が存在しません: ${e.message}")
                allOk = false
                continue
            }

            if (out.exists() && out.length() == assetSize && assetSize > 0) {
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
                AppLogger.log("STT展開完了: $name ($assetSize bytes)")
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
