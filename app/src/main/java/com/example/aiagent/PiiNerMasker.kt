package com.example.aiagent

import android.content.Context
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.entityextraction.Entity
import com.google.mlkit.nl.entityextraction.EntityExtraction
import com.google.mlkit.nl.entityextraction.EntityExtractionParams
import com.google.mlkit.nl.entityextraction.EntityExtractionRemoteModel
import com.google.mlkit.nl.entityextraction.EntityExtractor
import com.google.mlkit.nl.entityextraction.EntityExtractorOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.CancellationException

object PiiNerMasker {
    private var extractor: EntityExtractor? = null
    @Volatile private var isMlKitReady = false
    @Volatile private var initStarted = false
    private val initMutex = Mutex()
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun isReady(): Boolean = isMlKitReady

    /** 初回の checkSafety 呼び出し時にバックグラウンドで初期化を開始する */
    fun initIfNeeded(context: Context) {
        if (isMlKitReady || initStarted) return
        synchronized(this) {
            if (isMlKitReady || initStarted) return
            initStarted = true
            initScope.launch { initialize(context) }
        }
    }

    suspend fun initialize(context: Context) {
        if (isMlKitReady) return
        initMutex.withLock {
            if (isMlKitReady) return
            val startedAt = System.currentTimeMillis()
            try {
                AppLogger.log("PiiNer: ML Kit 初期化開始")
                val remoteModel = EntityExtractionRemoteModel.Builder(
                    EntityExtractorOptions.JAPANESE
                ).build()
                val modelManager = RemoteModelManager.getInstance()

                val downloaded = modelManager.isModelDownloaded(remoteModel).await()
                if (!downloaded) {
                    AppLogger.log("PiiNer: ML Kit モデル未DL → ダウンロード開始")
                    val conditions = DownloadConditions.Builder()
                        .requireWifi()
                        .build()
                    modelManager.download(remoteModel, conditions).await()
                    AppLogger.log("PiiNer: ML Kit モデルDL完了")
                } else {
                    AppLogger.log("PiiNer: ML Kit モデルDL済み")
                }

                val e = EntityExtraction.getClient(
                    EntityExtractorOptions.Builder(EntityExtractorOptions.JAPANESE).build()
                )
                e.annotate(EntityExtractionParams.Builder("テスト").build()).await()
                extractor = e
                isMlKitReady = true
                AppLogger.log("[PERF] PiiNer initialization completed in ${System.currentTimeMillis() - startedAt}ms")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.log("[PERF] PiiNer initialization failed in ${System.currentTimeMillis() - startedAt}ms: ${e.javaClass.simpleName}: ${e.message}")
                isMlKitReady = false
                AppLogger.log("PiiNer: Desert Ant フォールバックは未実装（第1層のみで継続）")
            }
        }
    }

    suspend fun mask(text: String): String {
        if (!isMlKitReady) return text
        val e = extractor ?: return text
        return try {
            val params = EntityExtractionParams.Builder(text).build()
            val annotations = e.annotate(params).await()
            var out = text
            annotations
                .sortedByDescending { it.start }
                .forEach { ann ->
                    val entity = ann.entities.firstOrNull()
                    val tag = when (entity?.type) {
                        Entity.TYPE_ADDRESS -> "<ADDRESS>"
                        Entity.TYPE_EMAIL -> "<EMAIL>"
                        Entity.TYPE_PHONE -> "<PHONE>"
                        Entity.TYPE_URL -> "<URL>"
                        else -> "<ENTITY>"
                    }
                    out = out.substring(0, ann.start) + tag + out.substring(ann.end)
                }
            if (out != text) AppLogger.log("PiiNer: ML Kit でマスク適用")
            out
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.log("PiiNer: ML Kit 推論失敗 ${e.message}")
            text
        }
    }
}
