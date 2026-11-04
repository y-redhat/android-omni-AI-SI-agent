package com.example.aiagent.agent

import android.content.Context
import kotlin.collections.linkedMapOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

enum class Risk { READ, ACT, SEND, DESTRUCTIVE }

data class ToolResult(
    val ok: Boolean, val output: String = "", val error: String? = null, val hint: String? = null
) {
    fun forLlm(): String =
        if (ok) "OK: ${output.take(3500)}"
        else "ERROR: ${error ?: "unknown"}" + (hint?.let { "\nHINT: $it" } ?: "")
    companion object {
        fun ok(o: String = "完了") = ToolResult(true, o)
        fun fail(e: String, hint: String? = null) = ToolResult(false, error = e, hint = hint)
    }
}

class ToolEnv(
    val context: Context,
    val userText: String,
    val allowSend: Boolean,
    val speak: (String) -> Unit,
    val ask: suspend (String) -> String?,
    val confirm: suspend (String) -> Boolean
)

interface Tool {
    val name: String
    val description: String
    val risk: Risk get() = Risk.ACT
    val schema: JSONObject
    suspend fun run(args: JSONObject, env: ToolEnv): ToolResult
}

fun params(vararg p: Triple<String, String, Boolean>) = JSONObject().apply {
    put("type", "object")
    put("properties", JSONObject().apply {
        p.forEach { (n, d, _) -> put(n, JSONObject().put("type", "string").put("description", d)) }
    })
    put("required", JSONArray(p.filter { it.third }.map { it.first }))
}

object ToolRegistry {
    private val map = linkedMapOf<String, Tool>()
    @Volatile private var openAiToolsCache: JSONArray? = null
    @Volatile private var readyDeferred = CompletableDeferred<Unit>()
    private var registrationFailed = false

    @Synchronized fun register(t: Tool) {
        map[t.name] = t
        openAiToolsCache = null
    }
    @Synchronized fun get(n: String) = map[n]
    @Synchronized fun all() = map.values.toList()
    @Synchronized fun openAiTools(): JSONArray {
        openAiToolsCache?.let { return it }
        return JSONArray().apply {
            all().forEach { t ->
                put(JSONObject().put("type", "function").put("function",
                    JSONObject().put("name", t.name).put("description", t.description)
                        .put("parameters", t.schema)))
            }
        }.also { openAiToolsCache = it }
    }

    fun openAiToolsCached(): JSONArray = openAiTools()

    @Synchronized fun beginRegistration() {
        if (registrationFailed) {
            readyDeferred = CompletableDeferred()
            registrationFailed = false
        }
    }

    suspend fun awaitReady(timeoutMs: Long = 15_000L) {
        val ready = withTimeoutOrNull(timeoutMs) { readyDeferred.await() }
        check(ready != null) { "ツール登録が${timeoutMs}ms以内に完了しませんでした" }
    }

    @Synchronized fun markReady() {
        registrationFailed = false
        if (!readyDeferred.isCompleted) readyDeferred.complete(Unit)
    }

    @Synchronized fun markFailed(error: Throwable) {
        if (!readyDeferred.isCompleted) {
            registrationFailed = true
            readyDeferred.completeExceptionally(error)
        }
    }
}

class LegacyTool(
    override val name: String, override val description: String,
    override val risk: Risk, override val schema: JSONObject,
    private val exec: suspend (JSONObject, Boolean) -> String
) : Tool {
    override suspend fun run(args: JSONObject, env: ToolEnv): ToolResult {
        val a = JSONObject(args.toString()).put("tool", name)
        val r = exec(a, env.allowSend)
        return if (r.startsWith("失敗") || r.startsWith("送信ブロック") || r.startsWith("ブロック"))
            ToolResult.fail(r) else ToolResult.ok(r)
    }
}
