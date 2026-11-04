package com.example.aiagent.agent

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await

object Translator {
    private fun supported(code: String): Boolean =
        TranslateLanguage.getAllLanguages().contains(code)

    suspend fun translate(text: String, target: String, source: String? = null): Result<String> =
        try {
            Result.success(translateInternal(text, target, source))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    private suspend fun translateInternal(text: String, target: String, source: String?): String {
        require(supported(target)) { "オフライン翻訳は未対応の言語です($target)" }
        val sourceCode = source ?: run {
            val identifier = LanguageIdentification.getClient()
            try {
                val detected = identifier.identifyLanguage(text).await()
                require(detected != "und" && supported(detected)) {
                    "翻訳元の言語を判定できないか、未対応です($detected)"
                }
                detected
            } finally {
                identifier.close()
            }
        }
        require(supported(sourceCode)) { "オフライン翻訳は未対応の言語です($sourceCode→$target)" }
        if (sourceCode == target) return text

        val translator = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(sourceCode)
                .setTargetLanguage(target)
                .build()
        )
        return try {
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            translator.translate(text).await()
        } finally {
            translator.close()
        }
    }
}
