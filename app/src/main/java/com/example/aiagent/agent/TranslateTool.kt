package com.example.aiagent.agent

import org.json.JSONObject

class TranslateTool : Tool {
    override val name = "translate"
    override val description = "テキストを指定言語へ翻訳する。翻訳先は言語コード（例: en, ja, ko）"
    override val schema = params(
        Triple("text", "翻訳する文", true),
        Triple("to", "翻訳先言語コード（既定: en）", false),
        Triple("from", "翻訳元言語コード（省略時は自動判定）", false)
    )

    override suspend fun run(args: JSONObject, env: ToolEnv): ToolResult {
        val text = args.optString("text").trim()
        if (text.isBlank()) return ToolResult.fail("翻訳する文章が空です")
        val target = args.optString("to").ifBlank { "en" }
        return Translator.translate(text, target, args.optString("from").ifBlank { null })
            .fold(
                onSuccess = ToolResult::ok,
                onFailure = { error ->
                    ToolResult.fail("翻訳できませんでした: ${error.message ?: error.javaClass.simpleName}")
                }
            )
    }
}