package com.example.aiagent

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Sarashina API クライアント。
 *
 * 設計方針:
 * - すべてのメソッドは例外を投げず、Result<T> を返す
 * - system ロール非対応のモデル向けに、user メッセージ内にコンテキストを結合
 * - APIキー未設定・通信失敗・タイムアウト、すべて graceful に失敗する
 */
object SarashinaClient {

    private const val BASE_URL = "https://api.sarashina.ai/v1"
    private const val CHAT_URL = "$BASE_URL/chat/completions"
    private const val RERANK_URL = "$BASE_URL/rerank"

    private const val MODEL_MINI = "sarashina3-mini"
    private const val MODEL_NANO = "sarashina3-nano"
    private const val MODEL_RERANK = "sarashina3-rerank"

    @Volatile private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun getApiKey(): String =
        appContext?.let { SecureStore.getSarashinaKey(it) } ?: ""

    fun hasApiKey(): Boolean = getApiKey().isNotBlank()

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // ============================================================
    // 対話（Sarashina3-mini）
    // ============================================================

    suspend fun chat(
        systemPrompt: String,
        userMessage: String,
        history: List<String> = emptyList()
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val key = getApiKey()
            if (key.isBlank()) throw IllegalStateException("Sarashina APIキー未設定")

            // ★ system ロールを使わず、user メッセージの先頭に結合する
            val combined = buildString {
                if (systemPrompt.isNotBlank()) {
                    append(systemPrompt)
                    append("\n\n---\n\n")
                }
                if (history.isNotEmpty()) {
                    append("[これまでの会話]\n")
                    history.forEach { append(it).append('\n') }
                    append("\n---\n\n")
                }
                append("User: ")
                append(userMessage)
            }

            val messages = JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", combined)
                })
            }

            // ★ model と messages のみ。余計なパラメータは一切送らない
            val body = JSONObject().apply {
                put("model", MODEL_MINI)
                put("messages", messages)
            }

            executeChatRequest(body, key)
        }
    }

    // ============================================================
    // ツール呼び出し（Sarashina3-nano）
    // ============================================================

    suspend fun chatForTools(
        systemPrompt: String,
        userMessage: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val key = getApiKey()
            if (key.isBlank()) throw IllegalStateException("Sarashina APIキー未設定")

            val combined = buildString {
                if (systemPrompt.isNotBlank()) {
                    append(systemPrompt)
                    append("\n\n---\n\n")
                }
                append("User: ")
                append(userMessage)
            }

            val messages = JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", combined)
                })
            }

            val body = JSONObject().apply {
                put("model", MODEL_NANO)
                put("messages", messages)
            }

            executeChatRequest(body, key)
        }
    }

    private fun executeChatRequest(body: JSONObject, apiKey: String): String {
        val request = Request.Builder()
            .url(CHAT_URL)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string() ?: ""
    
            if (!response.isSuccessful) {
                throw IllegalStateException("Sarashina HTTP ${response.code}: ${bodyStr.take(200)}")
            }
            val content = JSONObject(bodyStr)
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .optString("content", "")
            if (content.isBlank()) throw IllegalStateException("Sarashina content空")
            return content
        }
    }

    // ============================================================
    // リランキング（Sarashina3-rerank）
    // ============================================================

    suspend fun rerank(
        query: String,
        documents: List<String>,
        topN: Int = 3
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val key = getApiKey()
            if (key.isBlank()) throw IllegalStateException("Sarashina APIキー未設定")
            if (documents.isEmpty()) return@runCatching emptyList()

            val body = JSONObject().apply {
                put("model", MODEL_RERANK)
                put("query", query)
                put("documents", JSONArray(documents))
                put("top_n", topN)
            }

            val request = Request.Builder()
                .url(RERANK_URL)
                .addHeader("Authorization", "Bearer $key")
                .addHeader("Content-Type", "application/json")
                .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    throw IllegalStateException("Sarashina rerank HTTP ${response.code}")
                }
                val results = JSONObject(bodyStr).getJSONArray("results")
                val sorted = mutableListOf<String>()
                for (i in 0 until results.length()) {
                    val idx = results.getJSONObject(i).optInt("index", -1)
                    if (idx in documents.indices) sorted.add(documents[idx])
                }
                sorted
            }
        }
    }
}
