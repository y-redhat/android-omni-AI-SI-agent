package com.example.aiagent

object OpIntent {
    private val operationPattern = Regex(
        "開いて|開く|起動|検索|調べ|送って|送信|返信|入力|タップ|押して|スクロール|" +
            "戻って|ホーム|読んで|画面|メモ|翻訳|訳して|スキル|コーディング|再生|" +
            "LINE|ライン|トーク|YouTube|ユーチューブ|設定|実行|実装|作って|消して|ファイル",
        RegexOption.IGNORE_CASE
    )

    fun looksLikeOperation(text: String): Boolean = operationPattern.containsMatchIn(text)
}
