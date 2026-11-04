package com.example.aiagent.laya

import android.content.Context
import androidx.work.*
import com.example.aiagent.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream

object LfmModelUrls {
    // ★ 公式のLFM2.5-350M-GGUFリポジトリに変更
    private const val BASE = "https://huggingface.co/LiquidAI/LFM2.5-350M-GGUF/resolve/main"
    val FILES = listOf(
        "$BASE/LFM2.5-350M-Q4_K_M.gguf" to "lfm2.5-350m-q4km.gguf"
    )
    const val DIR = "lfm_models"
}

class LfmModelDownloadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private val client = OkHttpClient()
    override suspend fun doWork(): Result {
        val dir = File(applicationContext.filesDir, LfmModelUrls.DIR).apply { mkdirs() }
        // 旧Q4モデルを自動削除
        listOf("lfm-1.2b-jp-q4km.gguf", "lfm-1.2b-jp-q3km.gguf", "lfm-1.2b-jp-q2k.gguf", "sarashina-0.5b-q4km.gguf").forEach { oldName ->
            val old = File(dir, oldName)
            if (old.exists()) {
                AppLogger.log("LFM DL: 旧モデル削除 ${old.name}")
                old.delete()
            }
        }
        return try {
            for ((url, name) in LfmModelUrls.FILES) {
                val dest = File(dir, name)
                if (dest.exists() && dest.length() > 1_000_000) {
                    AppLogger.log("LFM DL: skip $name")
                    continue
                }
                AppLogger.log("LFM DL: start $name")
                client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
                    val body = resp.body ?: throw RuntimeException("empty body")
                    val tmp = File(dir, "$name.tmp")
                    FileOutputStream(tmp).use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(8192)
                            var bytes = 0L
                            var n: Int
                            while (input.read(buf).also { n = it } != -1) {
                                out.write(buf, 0, n); bytes += n
                                if (bytes % (10 * 1024 * 1024) == 0L) AppLogger.log("LFM DL: $bytes")
                            }
                        }
                    }
                    if (dest.exists()) dest.delete()
                    tmp.renameTo(dest)
                }
            }
            LfmDecisionEngine.initialize(applicationContext)
            Result.success()
        } catch (e: Throwable) {
            AppLogger.log("LFM DL失敗: ${e.message}")
            Result.retry()
        }
    }
}