package com.example.aiagent.linealpha.send

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class ScreenshotProvider(private val serviceProvider: () -> AccessibilityService?) {

    constructor(service: AccessibilityService) : this({ service })

    suspend fun capture(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val service = serviceProvider() ?: return null

        return suspendCancellableCoroutine { cont ->
            try {
                service.takeScreenshot(
                    android.view.Display.DEFAULT_DISPLAY,
                    service.mainExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val buffer = result.hardwareBuffer
                            var wrapped: Bitmap? = null
                            val copy = try {
                                wrapped = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                            } catch (_: Throwable) {
                                null
                            } finally {
                                wrapped?.recycle()
                                buffer.close()
                            }
                            if (cont.isActive) cont.resume(copy) else copy?.recycle()
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }
}
