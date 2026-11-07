package com.example.aiagent


object SafetyMasker {

    data class Result(
        val safety: String,
        val safeText: String,
        val originalLength: Int,
        val maskedLength: Int,
        val reason: String
    )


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


    private fun maskAll(input: String): String {
        var out = input


        out = try {
            PiiMasker.mask(out)
        } catch (e: Throwable) {
            AppLogger.log("SafetyMasker: PiiMasker失敗 ${e.message}")
            out
        }


        out = out

            .replace(
                Regex("""([?&](?:token|api_key|access_token|key)=)[^\s&]+""", RegexOption.IGNORE_CASE),
                "$1<REDACTED>"
            )

            .replace(
                Regex("""Bearer\s+[A-Za-z0-9._\-]+"""),
                "Bearer <REDACTED>"
            )

            .replace(
                Regex("""\b[A-Za-z0-9]{32,}\b"""),
                "<LONG_TOKEN>"
            )

        return out
    }


    fun logMaskDecision(result: Result, reqId: String = "") {
        when (result.safety) {
            "SAFE" -> {  }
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