package com.example.aiagent.linealpha.send

import android.accessibilityservice.AccessibilityService
import com.example.aiagent.AppLogger

class RatioSendLocator(
    private val serviceProvider: () -> AccessibilityService?,
    private val store: CalibrationStore
) : SendLocator {

    constructor(service: AccessibilityService, store: CalibrationStore) : this({ service }, store)

    override val tier = "SEND_TIER_5_RATIO"

    override suspend fun locate(context: SendContext): SendCandidate? {
        val service = serviceProvider() ?: return null
        val dm = service.resources.displayMetrics
        val orientation = service.resources.configuration.orientation
        val fontBucket = (service.resources.configuration.fontScale * 10).toInt()

        val ratio = store.load(orientation, dm.widthPixels, dm.heightPixels, fontBucket)
            ?: return null

        val cx = dm.widthPixels * ratio.xRatio
        val cy = dm.heightPixels * ratio.yRatio

        if (cx !in 0f..dm.widthPixels.toFloat() || cy !in 0f..dm.heightPixels.toFloat()) return null

        AppLogger.log("RatioTier: ratio=(${ratio.xRatio},${ratio.yRatio}) → ($cx,$cy)")
        return SendCandidate(tier, centerX = cx, centerY = cy, confidence = 0.40f)
    }
}
