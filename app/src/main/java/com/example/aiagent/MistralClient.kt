package com.example.aiagent

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class ToolCall(val id: String, val name: String, val args: JSONObject)
data class LlmTurn(val content: String, val toolCalls: List<ToolCall>)

object MistralClient {
    @Volatile private var appContext: Context? = null
    private const val URL = "https://api.groq.com/openai/v1/chat/completions"
    private const val MAX_COMPLETION_TOKENS = 3000
    fun init(context: Context) { appContext = context.applicationContext }
    fun getApiKey(): String = appContext?.let { SecureStore.getGroqKey(it) } ?: ""
    fun hasApiKey(): Boolean = getApiKey().startsWith("gsk_")
    private val client = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(18, TimeUnit.SECONDS).retryOnConnectionFailure(true).build()
    private val lastCallTime = AtomicLong(0)
    private const val MIN_INTERVAL_MS = 3000L
    private fun groqModelOrFallback(override: String? = null): String {
        if (!override.isNullOrBlank()) return override
        val sel = AgentSettings.selectedModel.value
        return if (sel.startsWith("sarashina")) "openai/gpt-oss-20b" else sel
    }

    suspend fun chatWithTools(
        messages: JSONArray, tools: JSONArray, model: String? = null, temperature: Double = 0.2
    ): Result<LlmTurn> = withContext(Dispatchers.IO) {
        runCatching {
            val apiKey = getApiKey()
            if (!hasApiKey()) throw IllegalStateException("Groq API key missing")
            val json = JSONObject().apply {
                put("model", groqModelOrFallback(model))
                put("messages", messages)
                put("tools", tools)
                put("tool_choice", "auto")
                put("temperature", temperature)
                put("max_completion_tokens", 1200)
                put("reasoning_effort", "low")
            }
            val req = Request.Builder().url(URL)
                .addHeader("Authorization", "Bearer $apiKey").addHeader("Content-Type", "application/json")
                .post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            val longClient = client.newBuilder().readTimeout(30, TimeUnit.SECONDS).callTimeout(35, TimeUnit.SECONDS).build()
            longClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: ""
                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}: ${body.take(200)}")
                val msg = JSONObject(body).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                val content = if (msg.isNull("content")) "" else msg.getString("content")
                val calls = mutableListOf<ToolCall>()
                msg.optJSONArray("tool_calls")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val c = arr.getJSONObject(i)
                        val fn = c.getJSONObject("function")
                        val args = try { JSONObject(fn.optString("arguments", "{}").ifBlank { "{}" }) }
                                   catch (_: Throwable) { JSONObject() }
                        calls += ToolCall(c.getString("id"), fn.getString("name"), args)
                    }
                }
                LlmTurn(content, calls)
            }
        }
    }
    suspend fun validateKey(key: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url("https://api.groq.com/openai/v1/models").addHeader("Authorization", "Bearer ${key.trim()}").build()
            client.newCall(req).execute().use { resp ->
                when { resp.isSuccessful -> Result.success("OK"); resp.code == 401 -> Result.failure(Exception("key invalid")); else -> Result.failure(Exception("HTTP ${resp.code}")) }
            }
        } catch (e: Exception) { Result.failure(Exception("comm fail: ${e.message}")) }
    }
    suspend fun chat(prompt: String, modelOverride: String? = null): String = withContext(Dispatchers.IO) {
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", prompt))
        chatMessages(messages, modelOverride)
    }
    suspend fun chatAgent(systemPrompt: String, userMessage: String, modelOverride: String? = null, temperature: Double = 0.1, forceJsonObject: Boolean = true): String = withContext(Dispatchers.IO) {
        val apiKey = getApiKey()
        if (!hasApiKey()) return@withContext "{\"tool\":\"chat\",\"text\":\"Groq API key missing\"}"
        val modelName = groqModelOrFallback(modelOverride)
        val json = JSONObject().apply {
            put("model", modelName)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", systemPrompt))
                put(JSONObject().put("role", "user").put("content", userMessage))
            })
            put("temperature", temperature)
            put("max_tokens", 800)
            put("reasoning_effort", "low")
            if (forceJsonObject) put("response_format", JSONObject().put("type", "json_object"))
        }
        val request = Request.Builder().url(URL).addHeader("Authorization", "Bearer $apiKey").addHeader("Content-Type", "application/json")
            .post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        client.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string() ?: ""
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
            val content = JSONObject(bodyStr).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "")
            if (content.isBlank()) throw IllegalStateException("content empty")
            content
        }
    }
    suspend fun chatAgentDeterministic(systemPrompt: String, userMessage: String, modelOverride: String? = null): String =
        chatAgent(systemPrompt, userMessage, modelOverride, temperature = 0.0)
    private suspend fun chatMessages(messages: JSONArray, modelOverride: String?): String {
        val apiKey = getApiKey()
        if (!hasApiKey()) { AppLogger.log("Groq API error: key missing"); return "{\"tool\":\"chat\",\"text\":\"Groq API key missing\"}" }
        val modelName = groqModelOrFallback(modelOverride)
        val now = System.currentTimeMillis()
        val elapsed = now - lastCallTime.get()
        if (elapsed < MIN_INTERVAL_MS) delay(MIN_INTERVAL_MS - elapsed)
        lastCallTime.set(System.currentTimeMillis())
        AppLogger.log("Groq API request sending ($modelName)...")
        var lastError: Exception? = null
        for (attempt in 1..3) {
            try {
                val result = executeRequest(messages, modelName, apiKey)
                AppLogger.log("Groq API response OK (len=${result.length})")
                return result
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lastError = e
                val isRateLimit = e.message?.contains("429") == true
                val retryDelay = if (isRateLimit) 5000L * attempt else 1000L * attempt
                AppLogger.log("Groq API attempt $attempt failed: ${e.message}")
                if (attempt < 3) delay(retryDelay)
            }
        }
        val errMsg = lastError?.message ?: "unknown error"
        AppLogger.log("Groq API all retries failed: $errMsg")
        if (errMsg.contains("length", ignoreCase = true)) return "{\"tool\":\"error\",\"code\":\"truncated\",\"text\":\"truncated\"}"
        return "{\"tool\":\"chat\",\"text\":\"API fail: ${errMsg.take(80)}\"}"
    }
    private fun executeRequest(messages: JSONArray, modelName: String, apiKey: String): String {
        val json = JSONObject().apply {
            put("model", modelName)
            put("messages", messages)
            put("temperature", 0.1)
            put("max_completion_tokens", MAX_COMPLETION_TOKENS)
            put("reasoning_effort", "low")
            put("include_reasoning", false)
        }
        val request = Request.Builder().url(URL).addHeader("Authorization", "Bearer $apiKey").addHeader("Content-Type", "application/json")
            .post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        client.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string() ?: ""
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}: ${bodyStr.take(200)}")
            val choice = JSONObject(bodyStr).getJSONArray("choices").getJSONObject(0)
            val finishReason = choice.optString("finish_reason", "?")
            val messageObj = choice.getJSONObject("message")
            val content = messageObj.optString("content", "")
            AppLogger.log("Groq finish=$finishReason contentLen=${content.length}")
            if (finishReason == "length") throw IllegalStateException("length: truncated")
            if (content.isBlank()) throw IllegalStateException("content empty (finish=$finishReason)")
            return content
        }
    }
    suspend fun chatForDiary(prompt: String): String = withContext(Dispatchers.IO) {
        val apiKey = getApiKey()
        if (!hasApiKey()) return@withContext ""
        try {
            val json = JSONObject().apply {
                put("model", groqModelOrFallback())
                put("messages", JSONArray().apply { put(JSONObject().put("role", "user").put("content", prompt)) })
                put("temperature", 0.85)
                put("max_tokens", 800)
                put("reasoning_effort", "low")
            }
            val request = Request.Builder().url(URL).addHeader("Authorization", "Bearer $apiKey").addHeader("Content-Type", "application/json")
                .post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use ""
                JSONObject(response.body?.string() ?: "").getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
            }
        } catch (e: Exception) { AppLogger.log("diary gen fail: ${e.message}"); "" }
    }
    suspend fun summarize(prompt: String): String = withContext(Dispatchers.IO) {
        val apiKey = getApiKey()
        if (!apiKey.startsWith("gsk_")) return@withContext ""
        try {
            val json = JSONObject().apply {
                put("model", groqModelOrFallback())
                put("messages", JSONArray().apply { put(JSONObject().put("role", "user").put("content", prompt)) })
                put("temperature", 0.2)
                put("max_tokens", 400)
                put("reasoning_effort", "low")
            }
            val req = Request.Builder().url(URL).addHeader("Authorization", "Bearer $apiKey").addHeader("Content-Type", "application/json")
                .post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                JSONObject(resp.body?.string() ?: "").getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
            }
        } catch (e: Exception) { AppLogger.log("summarize fail: ${e.message}"); "" }
    }
    suspend fun searchWithBrowser(query: String): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val apiKey = getApiKey()
            if (!hasApiKey()) throw IllegalStateException("Groq API key missing")
            val json = JSONObject().apply {
                put("model", groqModelOrFallback())
                put("messages", JSONArray().apply { put(JSONObject().apply { put("role", "user"); put("content", query) }) })
                put("temperature", 1)
                put("max_completion_tokens", 2048)
                put("tools", JSONArray().apply { put(JSONObject().put("type", "browser_search")) })
                put("tool_choice", "required")
            }
            val request = Request.Builder().url(URL).addHeader("Authorization", "Bearer $apiKey").addHeader("Content-Type", "application/json")
                .post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}: ${bodyStr.take(200)}")
                val content = JSONObject(bodyStr).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "")
                content.split("\n\n").map { it.trim() }.filter { it.isNotBlank() }
            }
        }
    }
}