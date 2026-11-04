package com.example.aiagent.linealpha.send

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class OcrRelativeSendLocator(
    private val serviceProvider: () -> AccessibilityService?
) : SendLocator {

    constructor(service: AccessibilityService) : this({ service })

    override val tier = "SEND_TIER_4_OCR_RELATIVE"

    private val screenshot = ScreenshotProvider(serviceProvider)
    private val recognizerDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    }

    override suspend fun locate(context: SendContext): SendCandidate? {
        val recognizer = runCatching { recognizerDelegate.value }.getOrNull() ?: return null
        val shot = screenshot.capture() ?: return null
        val composer = context.composerBounds
        var crop: Bitmap? = null
        try {
            val cropRight = (composer.right + composer.width() * 0.15f).toInt()
                .coerceAtMost(shot.width)
            val cropLeft = composer.right.coerceIn(0, shot.width - 1)
            val cropTop = composer.top.coerceIn(0, shot.height - 1)
            val cropWidth = (cropRight - composer.right).coerceAtLeast(1)
            val cropHeight = composer.height().coerceAtLeast(1)

            if (cropLeft + cropWidth > shot.width || cropTop + cropHeight > shot.height) {
                return null
            }

            crop = Bitmap.createBitmap(shot, cropLeft, cropTop, cropWidth, cropHeight)
            val image = InputImage.fromBitmap(crop, 0)
            val texts = suspendCancellableCoroutine<List<String>> { cont ->
                recognizer.process(image)
                    .addOnSuccessListener { result ->
                        if (cont.isActive) {
                            cont.resume(result.textBlocks.flatMap { b -> b.lines.map { it.text } })
                        }
                    }
                    .addOnFailureListener { if (cont.isActive) cont.resume(emptyList()) }
            }

            val hasSendHint = texts.any { it.contains("送信") || it.contains("Send") || it.contains("send") }
            val confidence = if (hasSendHint) 0.55f else 0.35f
            val cx = (composer.right + composer.width() * 0.08f).coerceAtMost(shot.width - 1f)
            val cy = composer.centerY().toFloat()
            return SendCandidate(tier, centerX = cx, centerY = cy, confidence = confidence)
        } finally {
            crop?.recycle()
            shot.recycle()
        }
    }

    override fun close() {
        if (recognizerDelegate.isInitialized()) {
            runCatching { recognizerDelegate.value.close() }
        }
    }
}
