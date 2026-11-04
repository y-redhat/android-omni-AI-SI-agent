package com.example.aiagent

import android.content.Context

object SearchTool {

    suspend fun search(
        context: Context,
        query: String,
        maxResults: Int = 5
    ): SearchResult? {
        val rawResults = tryGroqSearch(query)?.take(maxResults.coerceAtLeast(1)) ?: return null
        if (rawResults.isEmpty()) return null

        val reranked = applyRerank(query, rawResults)

        return SearchResult(
            query = query,
            documents = reranked,
            source = if (reranked !== rawResults) "groq+sarashina" else "groq"
        )
    }

    private suspend fun tryGroqSearch(query: String): List<String>? {
        return try {
            val result = MistralClient.searchWithBrowser(query)
            result.getOrNull()
        } catch (e: Throwable) {
            AppLogger.log("検索: Groq失敗 ${e.message}")
            null
        }
    }

    private suspend fun applyRerank(query: String, docs: List<String>): List<String> {
        if (docs.size < 2 || !SarashinaClient.hasApiKey()) return docs
        return SarashinaClient.rerank(query, docs, topN = minOf(3, docs.size))
            .getOrElse { e ->
                AppLogger.log("Rerank失敗（結果はそのまま使用）: ${e.message}")
                docs
            }
    }

    data class SearchResult(
        val query: String,
        val documents: List<String>,
        val source: String
    )
}
