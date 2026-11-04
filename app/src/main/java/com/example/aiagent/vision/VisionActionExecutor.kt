package com.example.aiagent.vision

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import com.example.aiagent.AppLogger
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.util.concurrent.atomic.AtomicBoolean

object VisionActionExecutor {

    suspend fun execute(
        service: AccessibilityService,
        action: ScreenAction
    ): Boolean {
        if (action.confidence < 0.5f) {
            AppLogger.log("VisionExec: confidence低い(${action.confidence}) → 実行回避")
            return false
        }
        val dm = service.resources.displayMetrics
        val absX = dm.widthPixels * action.x / 1000f
        val absY = dm.heightPixels * action.y / 1000f

        return when (action.action) {
            "tap" -> tapAt(service, absX, absY)
            "long_press" -> longPressAt(service, absX, absY, 800L)
            "drag" -> {
                val ex = dm.widthPixels * (action.endX ?: action.x) / 1000f
                val ey = dm.heightPixels * (action.endY ?: action.y) / 1000f
                dragFromTo(service, absX, absY, ex, ey)
            }
            "scroll" -> scrollAt(service, absX, absY, dm.heightPixels * 0.4f)
            "input" -> {
                if (tapAt(service, absX, absY)) {
                    delay(200)
                    setEditorText(service, action.text.orEmpty())
                } else false
            }
            else -> false
        }
    }

    private suspend fun tapAt(service: AccessibilityService, x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return dispatchWithResult(service, gesture)
    }

    private suspend fun longPressAt(service: AccessibilityService, x: Float, y: Float, ms: Long): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms))
            .build()
        return dispatchWithResult(service, gesture)
    }

    private suspend fun dragFromTo(
        service: AccessibilityService,
        sx: Float, sy: Float, ex: Float, ey: Float
    ): Boolean {
        val path = Path().apply { moveTo(sx, sy); lineTo(ex, ey) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 400))
            .build()
        return dispatchWithResult(service, gesture)
    }

    private suspend fun scrollAt(
        service: AccessibilityService,
        x: Float, y: Float, distance: Float
    ): Boolean {
        val path = Path().apply {
            moveTo(x, y); lineTo(x, (y - distance).coerceAtLeast(0f))
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        return dispatchWithResult(service, gesture)
    }

    private suspend fun setEditorText(service: AccessibilityService, text: String): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val nodes = mutableListOf<android.view.accessibility.AccessibilityNodeInfo>()
        fun collect(n: android.view.accessibility.AccessibilityNodeInfo?) {
            n ?: return
            nodes.add(n)
            for (i in 0 until n.childCount) collect(n.getChild(i))
        }
        collect(root)
        val editor = nodes.firstOrNull { it.isEditable && it.isVisibleToUser }
        if (editor == null) {
            nodes.forEach { runCatching { it.recycle() } }
            return false
        }
        val args = android.os.Bundle().apply {
            putCharSequence(
                android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
        }
        val ok = editor.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        nodes.forEach { runCatching { it.recycle() } }
        return ok
    }

    private suspend fun dispatchWithResult(
        service: AccessibilityService,
        gesture: GestureDescription
    ): Boolean = suspendCancellableCoroutine { cont ->
        val completed = AtomicBoolean(false)
        fun finish(v: Boolean) {
            if (completed.compareAndSet(false, true) && cont.isActive) cont.resume(v)
        }
        cont.invokeOnCancellation { completed.set(true) }
        val accepted = try {
            service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(g: GestureDescription) = finish(true)
                override fun onCancelled(g: GestureDescription) = finish(false)
            }, null)
        } catch (_: Throwable) { false }
        if (!accepted) finish(false)
    }
}