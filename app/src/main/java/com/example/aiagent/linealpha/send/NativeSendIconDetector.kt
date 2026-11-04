package com.example.aiagent.linealpha.send

import android.graphics.Bitmap

object NativeSendIconDetector {

    init {
        try {
            System.loadLibrary("send_icon_detector")
        } catch (e: Throwable) {
            android.util.Log.e("AIAgent", "NativeSendIconDetector load 失敗: ${e.message}")
        }
    }

    fun detect(
        screenshot: Bitmap,
        template: Bitmap,
        roiL: Int, roiT: Int, roiR: Int, roiB: Int
    ): Triple<Float, Float, Float>? {
        val arr = try {
            nativeDetect(screenshot, template, roiL, roiT, roiR, roiB)
        } catch (_: Throwable) {
            null
        } ?: return null

        if (arr.size < 3) return null
        return Triple(arr[0], arr[1], arr[2])
    }

    private external fun nativeDetect(
        screenshot: Bitmap, template: Bitmap,
        roiL: Int, roiT: Int, roiR: Int, roiB: Int
    ): FloatArray?
}
