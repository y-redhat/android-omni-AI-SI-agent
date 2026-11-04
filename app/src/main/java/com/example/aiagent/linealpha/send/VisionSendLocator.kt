package com.example.aiagent.linealpha.send

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect

class VisionSendLocator(
    private val serviceProvider: () -> AccessibilityService?,
    private val templateResId: Int,
    private val threshold: Float = 0.82f
) : SendLocator {

    constructor(
        service: AccessibilityService,
        templateResId: Int,
        threshold: Float = 0.82f
    ) : this({ service }, templateResId, threshold)

    override val tier = "SEND_TIER_3_VISION"

    private val screenshot = ScreenshotProvider(serviceProvider)
    private val templateLock = Any()
    private var templateCached: Bitmap? = null
    private var closed = false

    override suspend fun locate(context: SendContext): SendCandidate? {
        val shot = screenshot.capture() ?: return null
        return try {
            synchronized(templateLock) {
                if (closed) return@synchronized null
                val service = serviceProvider() ?: return@synchronized null
                val tpl = templateCached ?: loadTemplate(service)?.also { templateCached = it }
                    ?: return@synchronized null

                val roi = Rect(
                    (context.composerBounds.right - 20).coerceAtLeast(0),
                    (context.composerBounds.top - 60).coerceAtLeast(0),
                    shot.width,
                    (context.composerBounds.bottom + 60).coerceAtMost(shot.height)
                )
                if (roi.width() < tpl.width || roi.height() < tpl.height) {
                    return@synchronized null
                }

                val result = NativeSendIconDetector.detect(
                    shot, tpl,
                    roi.left, roi.top, roi.right, roi.bottom
                ) ?: return@synchronized null
                val (cx, cy, confidence) = result
                if (confidence < threshold) return@synchronized null
                SendCandidate(tier = tier, centerX = cx, centerY = cy, confidence = confidence)
            }
        } finally {
            shot.recycle()
        }
    }

    private fun loadTemplate(ctx: Context): Bitmap? {
        val source = try {
            BitmapFactory.decodeResource(ctx.resources, templateResId) ?: return null
        } catch (_: Throwable) {
            return null
        }
        return try {
        var left = source.width
        var top = source.height
        var right = -1
        var bottom = -1
        for (y in 0 until source.height) {
            for (x in 0 until source.width) {
                val color = source.getPixel(x, y)
                val brightness = (
                    android.graphics.Color.red(color) +
                            android.graphics.Color.green(color) +
                            android.graphics.Color.blue(color)
                    ) / 3
                if (brightness > 24) {
                    left = minOf(left, x)
                    top = minOf(top, y)
                    right = maxOf(right, x)
                    bottom = maxOf(bottom, y)
                }
            }
        }
        if (right < left || bottom < top) {
            source
        } else {
            Bitmap.createBitmap(source, left, top, right - left + 1, bottom - top + 1)
                .also { source.recycle() }
        }
        } catch (_: Throwable) {
            if (!source.isRecycled) source.recycle()
            null
        }
    }

    override fun close() {
        synchronized(templateLock) {
            closed = true
            templateCached?.takeUnless { it.isRecycled }?.recycle()
            templateCached = null
        }
    }
}
