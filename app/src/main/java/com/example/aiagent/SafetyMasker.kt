package com.example.aiagent

/**
 * 送信前のマスク置換を担うローカルエンジン。
 * LayaRouter.checkSafety の判定結果に応じて置換する。
 *
 * 役割:
 *  - SAFE   : そのまま返す
 *  - MASK   : PiiMasker + ローカル正規表現で置換
 *  - BLOCK  : 空文字を返す（送信禁止）
 */
object SafetyMasker {

    data class Result(
        val safety: String,       // "SAFE" / "MASK" / "BLOCK"
        val safeText: String,     // 置換後（BLOCK時は空）
        val originalLength: Int,
        val maskedLength: Int,
        val reason: String
    )

    /** Laya判定の SafetyResult を受けて、置換を実行 */
    fun apply(layaResult: LayaRouter.SafetyResult, original: String): Result {
        return when (layaResult.safety) {
            LayaRouter.Safety.SAFE -> Result(
                safety = "SAFE",
                safeText = original,
                originalLength = original.length,
                maskedLength = original.length,
                reason = layaResult.reason
            )

            LayaRouter.Safety.MASK -> {
                Result(
                    safety = "MASK",
                    safeText = layaResult.safeText,
                    originalLength = original.length,
                    maskedLength = layaResult.safeText.length,
                    reason = layaResult.reason
                )
            }

            LayaRouter.Safety.BLOCK -> Result(
                safety = "BLOCK",
                safeText = "",
                originalLength = original.length,
                maskedLength = 0,
                reason = layaResult.reason
            )
        }
    }

    /** 全ての置換処理を実行 */
    private fun maskAll(input: String): String {
        var out = input

        // 1. PiiMasker でメール・電話・郵便・カード・ID を <XXX> プレースホルダに
        out = try {
            PiiMasker.mask(out)
        } catch (e: Throwable) {
            AppLogger.log("SafetyMasker: PiiMasker失敗 ${e.message}")
            out
        }

        // 2. 追加の正規表現マスク（PiiMaskerが対応していないもの）
        out = out
            // URL内のクエリパラメータ (token, api_key等)
            .replace(
                Regex("""([?&](?:token|api_key|access_token|key)=)[^\s&]+""", RegexOption.IGNORE_CASE),
                "$1<REDACTED>"
            )
            // Bearer トークン
            .replace(
                Regex("""Bearer\s+[A-Za-z0-9._\-]+"""),
                "Bearer <REDACTED>"
            )
            // 長い英数字連続（APIキー候補、12文字以上? タスク指定は32文字以上）
            .replace(
                Regex("""\b[A-Za-z0-9]{32,}\b"""),
                "<LONG_TOKEN>"
            )

        return out
    }

    /** マスク発生時のログ（原文は書かない、統計のみ） */
    fun logMaskDecision(result: Result, reqId: String = "") {
        when (result.safety) {
            "SAFE" -> { /* 通常時はログなし */ }
            "MASK" -> {
                AppLogger.log(
                    "[$reqId] SafetyMasker: MASK 元長=${result.originalLength} " +
                    "後長=${result.maskedLength} reason=${result.reason} " +
                    "削減率=${((1.0 - result.maskedLength.toDouble() / result.originalLength.coerceAtLeast(1)) * 100).toInt()}%"
                )
            }
            "BLOCK" -> {
                AppLogger.log("[$reqId] SafetyMasker: BLOCK reason=${result.reason}")
            }
        }
    }
}