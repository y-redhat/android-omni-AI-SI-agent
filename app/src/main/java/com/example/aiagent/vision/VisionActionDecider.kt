package com.example.aiagent.vision

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.example.aiagent.AppLogger
import com.example.aiagent.GroqVisionClient
import com.example.aiagent.linealpha.send.ScreenshotProvider
import org.json.JSONObject

data class ScreenAction(
    val action: String,
    val x: Int = 500,
    val y: Int = 500,
    val endX: Int? = null,
    val endY: Int? = null,
    val text: String? = null,
    val reason: String = "",
    val confidence: Float = 0f,
    val targetNodeIndex: Int? = null
)

class VisionActionDecider(
    private val serviceProvider: () -> AccessibilityService?
) {
    private val screenshot = ScreenshotProvider(serviceProvider)

    suspend fun decide(
        goal: String,
        history: List<LoopStep>,
        useSetOfMark: Boolean = false
    ): ScreenAction? {
        val service = serviceProvider() ?: return null
        val shot = screenshot.capture() ?: return null

        return try {
            val (imageToSend, markMap) = if (useSetOfMark) {
                annotateClickableNodes(service, shot)
            } else {
                shot to null
            }

            val dm = service.resources.displayMetrics
            val prompt = buildPrompt(goal, history, dm.widthPixels, dm.heightPixels, useSetOfMark)
            val raw = GroqVisionClient.analyze(service.applicationContext, imageToSend, prompt)
            val parsed = parseAction(raw, markMap)

            if (imageToSend !== shot) imageToSend.recycle()
            parsed
        } catch (e: Throwable) {
            AppLogger.log("VisionActionDecider: 例夁E${e.javaClass.simpleName}")
            null
        } finally {
            if (!shot.isRecycled) shot.recycle()
        }
    }

    private fun annotateClickableNodes(
        service: AccessibilityService,
        original: Bitmap
    ): Pair<Bitmap, Map<Int, Pair<Int, Int>>> {
        val root = service.rootInActiveWindow ?: return original to emptyMap()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        fun collect(n: AccessibilityNodeInfo?) {
            n ?: return
            nodes.add(n)
            for (i in 0 until n.childCount) collect(n.getChild(i))
        }
        collect(root)

        val clickable = nodes.filter { it.isClickable && it.isVisibleToUser }.take(50)
        val marked = original.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(marked)
        val paintBg = Paint().apply {
            color = Color.argb(200, 255, 50, 50); isAntiAlias = true
        }
        val paintText = Paint().apply {
            color = Color.WHITE; textSize = 40f; isAntiAlias = true
        }

        val map = mutableMapOf<Int, Pair<Int, Int>>()
        clickable.forEachIndexed { idx, node ->
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0) return@forEachIndexed
            val cx = r.centerX()
            val cy = r.centerY()
            val nx = (cx * 1000 / service.resources.displayMetrics.widthPixels).coerceIn(0, 1000)
            val ny = (cy * 1000 / service.resources.displayMetrics.heightPixels).coerceIn(0, 1000)
            canvas.drawCircle(cx.toFloat(), cy.toFloat(), 32f, paintBg)
            canvas.drawText("${idx + 1}", cx - 12f, cy + 12f, paintText)
            map[idx + 1] = nx to ny
        }
        nodes.forEach { runCatching { it.recycle() } }
        return marked to map
    }

    fun buildPrompt(
        goal: String,
        history: List<LoopStep>,
        w: Int, h: Int,
        useSetOfMark: Boolean
    ): String = buildString {
        appendLine("あなたはAndroid画面操作AIです。スクリーンショットを見て次の1アクションをJSONで返してください。")
        appendLine()
        appendLine("【目標】")
        appendLine(goal)
        appendLine()
        if (history.isNotEmpty()) {
            appendLine("【これまでの操作】")
            history.forEach { s ->
                appendLine("${s.index}. ${s.action.action}(x=${s.action.x},y=${s.action.y}) changed=${s.screenChanged}")
            }
            appendLine()
        }
        if (useSetOfMark) {
            appendLine("【重要】画面のクリック可能要素に赤い番号が振られています。")
            appendLine("操作したい要素の番号を targetNodeIndex に指定してください。x,y は不要です。")
            appendLine()
        } else {
            appendLine("【座標ルール】x,y は 0〜1000 の正規化値（左上=0,0 / 右下=1000,1000）")
            appendLine()
        }
        appendLine("【出力形式】")
        if (useSetOfMark) {
            appendLine("""{"action":"tap","targetNodeIndex":3,"reason":"...","confidence":0.9}""")
        } else {
            appendLine("""{"action":"tap","x":500,"y":800,"reason":"...","confidence":0.9}""")
        }
        appendLine()
        appendLine("【action】tap, long_press, drag, scroll, input, done, failed, none")
        appendLine("  完了時: {\"action\":\"done\",\"text\":\"完了報告\"}")
        appendLine("  不能時: {\"action\":\"failed\",\"reason\":\"理由\"}")
        appendLine()
        appendLine("【禁止】")
        appendLine("- 存在しない要素を推測しない。迷ったら confidence を 0.5 以下に。")
        appendLine("- ステータスバー・通知シェードを操作しない。")
        appendLine("- 同じアクションを繰り返さない。")
        appendLine()
        appendLine("(画面サイズ: ${w}x${h})")
    }.toString()

    fun parseAction(raw: String, markMap: Map<Int, Pair<Int, Int>>?): ScreenAction? {
        return try {
            val json = raw.substringAfter("{").substringBeforeLast("}").let { "{$it}" }
            val o = JSONObject(json)
            val action = o.optString("action", "none")
            val markIdx = o.optInt("targetNodeIndex", -1)

            if (markMap != null && markIdx >= 0) {
                val (nx, ny) = markMap[markIdx] ?: (500 to 500)
                return ScreenAction(
                    action = action,
                    x = nx,
                    y = ny,
                    text = o.optString("text", "").ifBlank { null },
                    reason = o.optString("reason", ""),
                    confidence = o.optDouble("confidence", 0.0).toFloat(),
                    targetNodeIndex = markIdx
                )
            }

            ScreenAction(
                action = action,
                x = o.optInt("x", 500).coerceIn(0, 1000),
                y = o.optInt("y", 500).coerceIn(0, 1000),
                endX = o.optInt("endX", -1).takeIf { it >= 0 }?.coerceIn(0, 1000),
                endY = o.optInt("endY", -1).takeIf { it >= 0 }?.coerceIn(0, 1000),
                text = o.optString("text", "").ifBlank { null },
                reason = o.optString("reason", ""),
                confidence = o.optDouble("confidence", 0.0).toFloat()
            )
        } catch (_: Throwable) { null }
    }
}
