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
 * Beam 1.0 コーディングエージェント用クライアント。
 * OpenAI互換の Chat Completions API を叩く。
 */
object BeamClient {

    private const val PREF = "beam_prefs"
    private const val KEY_ENDPOINT = "beam_endpoint"
    private const val KEY_MODEL = "beam_model"

    // デフォルトは Baseten（1M context）
    private const val DEFAULT_ENDPOINT = "https://inference.baseten.co/v1/chat/completions"
    private const val DEFAULT_MODEL = "reflection/Beam-1.0"

    @Volatile private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun getApiKey(): String = appContext?.let { com.example.aiagent.SecureStore.getBeamKey(it) } ?: ""

    fun setApiKey(key: String) {
        appContext?.let { com.example.aiagent.SecureStore.setBeamKey(it, key) }
    }

    fun getEndpoint(): String =
        appContext?.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            ?.getString(KEY_ENDPOINT, DEFAULT_ENDPOINT) ?: DEFAULT_ENDPOINT

    fun setEndpoint(endpoint: String) {
        val trimmed = endpoint.trim()
        if (!trimmed.startsWith("https://")) {
            AppLogger.log("Beam: 非HTTPSエンドポイント拒否 $trimmed")
            return
        }
        appContext?.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            ?.edit()?.putString(KEY_ENDPOINT, trimmed)?.apply()
    }

    fun getModel(): String =
        appContext?.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            ?.getString(KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL

    fun setModel(model: String) {
        appContext?.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            ?.edit()?.putString(KEY_MODEL, model.trim())?.apply()
    }

    fun hasApiKey(): Boolean = getApiKey().isNotBlank()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)   // コーディングは長め
        .callTimeout(180, TimeUnit.SECONDS)
        .build()

    /**
     * Beam に1ターン送信し、応答テキストを返す。
     * システムプロンプトと会話履歴（messages配列）をまとめて渡す。
     */
    suspend fun chat(
        systemPrompt: String,
        messages: List<Pair<String, String>>,  // (role, content)
        maxTokens: Int = 4000,
        temperature: Double = 0.2
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val apiKey = getApiKey()
            if (apiKey.isBlank()) throw IllegalStateException("Beam APIキー未設定")

            val messagesArr = JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", systemPrompt))
                messages.forEach { (role, content) ->
                    put(JSONObject().put("role", role).put("content", content))
                }
            }

            val body = JSONObject().apply {
                put("model", getModel())
                put("messages", messagesArr)
                put("temperature", temperature)
                put("max_tokens", maxTokens)
            }

            val request = Request.Builder()
                .url(getEndpoint())
                .addHeader("Authorization", "Bearer $apiKey")
                .addHeader("Content-Type", "application/json")
                .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    throw IllegalStateException("Beam HTTP ${response.code}: ${bodyStr.take(300)}")
                }
                val content = JSONObject(bodyStr)
                    .getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .optString("content", "")
                if (content.isBlank()) throw IllegalStateException("Beam content空")
                return@runCatching content
            }
        }.onFailure { e ->
            AppLogger.log("BeamClient.chat失敗: ${e.message}")
        }
    }
}
