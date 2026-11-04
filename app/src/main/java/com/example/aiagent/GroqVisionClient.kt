package com.example.aiagent

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

object GroqVisionClient {

    private const val URL = "https://api.groq.com/openai/v1/chat/completions"
    private const val VISION_MODEL = "qwen/qwen3.8-27b"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()

    suspend fun analyze(
        context: Context,
        bitmap: Bitmap,
        userText: String
    ): String = withContext(Dispatchers.IO) {
        val apiKey = MistralClient.getApiKey()
        if (!apiKey.startsWith("gsk_")) return@withContext "APIキー未設定"

        val scaled = resizeIfNeeded(bitmap, 1024)
        try {
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 70, baos)
            val base64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            val dataUrl = "data:image/jpeg;base64,$base64"

            val systemPrompt = """
                あなたは「ポポ」。ユーザーの友達AIです。
                送られてきた画像を見て、ユーザーの質問に自然な日本語で答えてください。
                タメ口で、1〜2文、助詞を省略しない完全な文で。
            """.trimIndent()

            val messages = JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", JSONArray().apply {
                        put(JSONObject().apply {
                            put("type", "text")
                            put("text", userText.ifBlank { "この画像について教えて。" })
                        })
                        put(JSONObject().apply {
                            put("type", "image_url")
                            put("image_url", JSONObject().put("url", dataUrl))
                        })
                    })
                })
            }

            val json = JSONObject().apply {
                put("model", VISION_MODEL)
                put("messages", messages)
                put("max_tokens", 500)
                put("temperature", 0.3)
            }

            try {
                val req = Request.Builder()
                    .url(URL)
                    .addHeader("Authorization", "Bearer $apiKey")
                    .addHeader("Content-Type", "application/json")
                    .post(json.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val body = resp.body?.string() ?: ""
                        AppLogger.log("Vision HTTP ${resp.code} model=$VISION_MODEL url=$URL body=${body.take(300)}")
                        return@withContext "画像の解析に失敗しちゃった（HTTP ${resp.code}）"
                    }
                    JSONObject(resp.body?.string() ?: "")
                        .getJSONArray("choices")
                        .getJSONObject(0)
                        .getJSONObject("message")
                        .getString("content")
                        .trim()
                }
            } catch (e: Exception) {
                AppLogger.log("Vision例外: ${e.message}")
                "画像の解析中にエラーが発生したよ"
            }
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        }
    }

    private fun resizeIfNeeded(bmp: Bitmap, maxSize: Int): Bitmap {
        val w = bmp.width
        val h = bmp.height
        if (w <= maxSize && h <= maxSize) return bmp
        val ratio = minOf(maxSize.toFloat() / w, maxSize.toFloat() / h)
        return Bitmap.createScaledBitmap(bmp, (w * ratio).toInt(), (h * ratio).toInt(), true)
    }
}
