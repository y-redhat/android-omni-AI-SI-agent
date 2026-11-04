package com.example.aiagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class AgentAccessibilityService : AccessibilityService() {

    data class ScreenElement(
        val id: Int,
        val role: String,
        val label: String,
        val x: Int,
        val y: Int
    )

    private val observedElements = mutableMapOf<Int, AccessibilityNodeInfo>()
    private val elementIdCounter = java.util.concurrent.atomic.AtomicInteger(0)

    companion object {
        @Volatile
        private var instanceRef: WeakReference<AgentAccessibilityService>? = null

        val instance: AgentAccessibilityService?
            get() = instanceRef?.get()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        serviceInfo = info
        instanceRef = WeakReference(this)
        runCatching {
            AppLogger.init(applicationContext)
            AppLogger.log("AgentAccessibilityService connected")
        }.onFailure { error ->
            Log.e("AgentAccessibility", "log fail", error)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun rootForPackage(packageName: String): AccessibilityNodeInfo? {
        val active = currentRootNode()
        if (active?.packageName?.toString() == packageName) return active
        try {
            windows?.forEach { w ->
                val root = w.root
                if (root?.packageName?.toString() == packageName) return root
            }
        } catch (_: Throwable) {}
        return null
    }

    private fun activeRoot(): AccessibilityNodeInfo? = try {
        rootInActiveWindow ?: windows.firstNotNullOfOrNull { window ->
            runCatching { window.root }.getOrNull()
        }
    } catch (_: Throwable) { null }

    fun currentRootNode(): AccessibilityNodeInfo? = try {
        rootInActiveWindow
    } catch (_: Throwable) { null }

    private fun isHintText(node: AccessibilityNodeInfo): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && runCatching { node.isShowingHintText }.getOrDefault(false)

    private fun realText(node: AccessibilityNodeInfo): String =
        if (isHintText(node)) "" else runCatching { node.text?.toString().orEmpty() }.getOrDefault("")

    private fun findMainEditor(root: AccessibilityNodeInfo, nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
            .getOrNull()
            ?.takeIf { node -> runCatching { node.isEditable }.getOrDefault(false) }
            ?.let { return it }
        return nodes.asSequence().filter { node ->
            runCatching { node.isEditable && node.isVisibleToUser }.getOrDefault(false)
        }.maxByOrNull { node -> Rect().also { node.getBoundsInScreen(it) }.bottom }
    }

    fun currentEditorText(): String? {
        val root = rootForPackage("jp.naver.line.android") ?: return null
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        return try {
            collectAllNodes(root, nodes)
            findMainEditor(root, nodes)?.let { editor ->
                runCatching { editor.refresh() }
                realText(editor).trim()
            }
        } catch (_: Throwable) { null }
        finally {
            nodes.filter { it !== root }.forEach { runCatching { it.recycle() } }
        }
    }

    fun setEditorText(text: String): Boolean {
        val root = currentRootNode() ?: run {
            AppLogger.log("[LINE-INPUT] setEditorText: root=null")
            return false
        }
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, nodes)
        val editor = nodes.firstOrNull {
            try { it.isEditable && it.isVisibleToUser } catch (_: Throwable) { false }
        }
        if (editor == null) {
            AppLogger.log("[LINE-INPUT] setEditorText: editor=null (nodes=${nodes.size})")
            return false
        }
        val args = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        AppLogger.log("[LINE-INPUT] setEditorText: len=${text.length} success=$ok")
        return ok
    }

    fun tapByText(text: String, partialMatch: Boolean = true, allowScroll: Boolean = false): Boolean {
        val root = activeRoot() ?: return false

        val exact = root.findAccessibilityNodeInfosByText(text)
        exact?.firstOrNull {
            it.isClickable && (partialMatch || it.text?.toString()?.trim() == text.trim())
        }?.let { return clickNode(it) }

        if (partialMatch) {
            val candidate = findByTextOrDesc(root, text)
            candidate?.let { return clickNode(it) }
        }

        if (!allowScroll) return false
        scroll(true)
        return false
    }

    @Suppress("UNUSED_PARAMETER")
    fun tapByAnyText(texts: List<String>, timeoutMs: Long = 3000): Boolean {
        for (text in texts) {
            if (tapByText(text, partialMatch = true)) return true
        }
        return false
    }

    fun inputText(target: String, value: String): Boolean {
        val root = activeRoot() ?: return false
        val nodes = root.findAccessibilityNodeInfosByText(target)
        val node = nodes?.firstOrNull() ?: findByTextOrDesc(root, target) ?: return false

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    suspend fun tapSendButton(): Boolean {
        val root = currentRootNode() ?: run {
            AppLogger.log("[LINE-SEND] tapSendButton: root=null")
            return false
        }
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, nodes)

        val editorBefore = findMainEditor(root, nodes)?.let { editor ->
            runCatching { editor.refresh() }
            realText(editor)
        }.orEmpty()
        if (editorBefore.isBlank()) {
            AppLogger.log("[LINE-SEND] 入力欄が空のため送信中止")
            return false
        }

        val candidates = nodes.filter { node ->
            try {
                node.isVisibleToUser && node.isClickable && (
                    node.contentDescription?.toString()?.let { cd ->
                        cd.contains("送信") || cd.contains("Send", ignoreCase = true)
                    } == true ||
                    node.viewIdResourceName?.contains("send", ignoreCase = true) == true
                )
            } catch (_: Throwable) { false }
        }
        AppLogger.log("[LINE-SEND] 候補数=${candidates.size} 全ノード=${nodes.size}")

        // 1. contentDescription / viewId の候補を最優先
        candidates.firstOrNull()?.let { node ->
            val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            AppLogger.log("[LINE-SEND] 候補クリック: cd=${node.contentDescription} id=${node.viewIdResourceName} success=$clicked")
            if (clicked) {
                delay(500)
                if (verifySendCompleted()) {
                    AppLogger.log("[LINE-SEND] 候補クリックで送信成功")
                    return true
                }
            }
        }

        // 2. 新規取得した精密座標の1回タップ
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()

        // 開発者機能で取得した座標 (Xv, Yv)
        // ※ 座標の基準（中心 or 左上）が不明なため、複数の解釈を試す
        val calibratedPoints = listOf(
            // パターンA: Xv, Yvが「画面の幅・高さに対する絶対比率(0.0〜1.0)」の場合
            Pair(w * 0.007f, h * -0.001f),
            Pair(w * 0.180f, h * -0.166f),
            // パターンB: Xv, Yvが「中心(0.5, 0.5)からのオフセット比率」の場合
            Pair(w * (0.5f + 0.007f), h * (0.5f + -0.001f)),
            Pair(w * (0.5f + 0.180f), h * (0.5f + -0.166f)),
            // パターンC: 単純に負の値を反転させる（Yvが下方向からの距離などの場合）
            Pair(w * 0.007f, h * 1.0f + (h * -0.001f)),
            Pair(w * 0.180f, h * 1.0f + (h * -0.166f))
        )

        for ((index, point) in calibratedPoints.withIndex()) {
            val x = point.first
            val y = point.second
            if (x < 0 || x > w || y < 0 || y > h) continue

            AppLogger.log("[LINE-SEND] 精密座標タップ (試行${index + 1}): (${x.toInt()}, ${y.toInt()})")
            if (dispatchTapAt(x, y)) {
                delay(600) // 送信アニメーション待ち
                if (verifySendCompleted()) {
                    AppLogger.log("[LINE-SEND] 精密座標で送信成功 (${x.toInt()}, ${y.toInt()})")
                    return true
                }
            }
        }

        // 3. 座標フォールバック（総当たり）
        val editor = nodes.firstOrNull {
            try { it.isEditable && it.isVisibleToUser } catch (_: Throwable) { false }
        }
        if (editor == null) {
            AppLogger.log("[LINE-SEND] フォールバック不可: editor=null")
            return false
        }

        val eb = android.graphics.Rect()
        editor.getBoundsInScreen(eb)
        val editorHeight = eb.height().coerceAtLeast(1)
        val xFixed = (w - 40f).coerceAtLeast(eb.right + 10f)

        val yCandidates = listOf(
            eb.centerY().toFloat(),
            eb.centerY() - editorHeight * 0.5f,
            eb.centerY() + editorHeight * 0.5f,
            eb.centerY() - editorHeight.toFloat(),
            eb.centerY() + editorHeight.toFloat(),
            eb.top.toFloat(),
            eb.bottom.toFloat()
        ).filter { it in 0f..h }

        AppLogger.log("[LINE-SEND] 刻み座標フォールバック開始: x=$xFixed ySteps=${yCandidates.size}")

        val startTime = System.currentTimeMillis()
        val maxDurationMs = 6000L
        var attempt = 0

        for ((yi, y) in yCandidates.withIndex()) {
            if (System.currentTimeMillis() - startTime > maxDurationMs) break
            attempt++
            val x = xFixed
            AppLogger.log("[LINE-SEND] 刻み[$attempt] (${x.toInt()}, ${y.toInt()})")
            if (dispatchTapAt(x, y)) {
                delay(500)
                if (verifySendCompleted()) {
                    AppLogger.log("[LINE-SEND] 刻み[$attempt] で送信成功")
                    return true
                }
            }
        }

        AppLogger.log("[LINE-SEND] 全候補で送信失敗")
        return false
    }


    fun verifySendCompleted(): Boolean {
        val root = try { rootForPackage("jp.naver.line.android") } catch (_: Throwable) { null } ?: return false
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        return try {
            collectAllNodes(root, nodes)
            val editor = findMainEditor(root, nodes)
            val hasUndo = nodes.any { node ->
                val description = node.contentDescription?.toString().orEmpty()
                description.contains("送信取り消し") || description.contains("取消", ignoreCase = true) ||
                    description.contains("Undo", ignoreCase = true)
            }
            hasUndo
        } catch (_: Throwable) {
            false
        } finally {
            nodes.filter { it !== root }.forEach { node -> runCatching { node.recycle() } }
        }
    }

    private fun dispatchTapAt(x: Float, y: Float): Boolean {
        val path = android.graphics.Path().apply { moveTo(x, y) }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 50))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    suspend fun dispatchGestureWithTimeout(
        gesture: GestureDescription,
        timeoutMs: Long = 3000L
    ): Boolean {
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val completed = AtomicBoolean(false)
                fun finish(value: Boolean) {
                    if (completed.compareAndSet(false, true) && continuation.isActive) {
                        continuation.resume(value)
                    }
                }
                continuation.invokeOnCancellation { completed.set(true) }
                val accepted = try {
                    dispatchGesture(gesture, object : GestureResultCallback() {
                        override fun onCompleted(g: GestureDescription) = finish(true)
                        override fun onCancelled(g: GestureDescription) = finish(false)
                    }, null)
                } catch (_: Throwable) { false }
                if (!accepted) finish(false)
            }
        } ?: false
    }

    private suspend fun dispatchTapAtSuspend(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
            .build()
        return dispatchGestureWithTimeout(gesture)
    }

    fun performNodeClick(node: AccessibilityNodeInfo): Boolean = clickNode(node)

    fun observeElements(maxCount: Int = 30): List<ScreenElement> {
        val root = currentRootNode() ?: return emptyList()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, nodes)

        synchronized(observedElements) {
            // 蜑榊屓ｮ弱峨recycle帙★蜿ら繧貞繧九□
            // ootInActiveWindow逕ｱ譚･ｮ繧ｭ｣す･ｨ蜷御ｸ繧､ｳ繧ｹ繧ｿｳ繧ｹｮ蜿ｯ閭ｽ諤ｧ後≠繧九◆繧ｼ
            observedElements.clear()
        }
        val result = mutableListOf<ScreenElement>()

        for (node in nodes) {
            if (result.size >= maxCount) break
            try {
                if (!node.isVisibleToUser) continue
                val label = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").trim()
                val clickable = node.isClickable
                val editable = node.isEditable
                if (label.isEmpty() && !clickable && !editable) continue

                val bounds = android.graphics.Rect()
                node.getBoundsInScreen(bounds)
                if (bounds.width() <= 0 || bounds.height() <= 0) continue

                val role = when {
                    editable -> "input"
                    clickable -> "button"
                    else -> "text"
                }
                val id = elementIdCounter.incrementAndGet()
                synchronized(observedElements) { observedElements[id] = node }
                result.add(ScreenElement(id, role, label, bounds.centerX(), bounds.centerY()))
            } catch (_: Throwable) {}
        }
        return result
    }

    fun tapObservedElement(id: Int): Boolean {
        val node = synchronized(observedElements) { observedElements[id] }
        if (node == null) {
            AppLogger.log("[LINE-TAP] tapObservedElement: id=$id not found (observed=${observedElements.size})")
            return false
        }
        return try {
            if (node.isClickable) {
                val ok = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                AppLogger.log("[LINE-TAP] id=$id self-click success=$ok")
                return ok
            }
            var current: AccessibilityNodeInfo? = node.parent
            while (current != null) {
                if (current.isClickable) {
                    val ok = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    AppLogger.log("[LINE-TAP] id=$id parent-click success=$ok")
                    return ok
                }
                current = current.parent
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            AppLogger.log("[LINE-TAP] id=$id fallback-click success=$ok")
            ok
        } catch (e: Throwable) {
            AppLogger.log("[LINE-TAP] id=$id exception=${e.javaClass.simpleName}")
            false
        }
    }

    private fun collectAllNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        node ?: return
        out.add(node)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            collectAllNodes(child, out)
        }
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            current = current.parent
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun findByTextOrDesc(node: AccessibilityNodeInfo, text: String): AccessibilityNodeInfo? {
        val t = text.trim()
        if (t.isEmpty()) return null
        if (node.text?.contains(t, true) == true || node.contentDescription?.contains(t, true) == true) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findByTextOrDesc(child, text)
            if (found != null) return found
        }
        return null
    }

    fun scroll(forward: Boolean) {
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val root = rootInActiveWindow ?: return

        if (root.isScrollable) {
            root.performAction(action)
            return
        }

        val scrollableNode = findScrollableNode(root)
        if (scrollableNode != null) {
            scrollableNode.performAction(action)
            return
        }

        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val startY = dm.heightPixels * 0.7f
        val endY = if (forward) startY - 600f else startY + 600f

        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }

        val stroke = GestureDescription.StrokeDescription(path, 0, 300)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun findScrollableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            val res = findScrollableNode(child)
            if (res != null) return res
        }
        return null
    }

    override fun onDestroy() {
        runCatching { AppLogger.log("AgentAccessibilityService destroyed") }
        if (instance === this) {
            instanceRef?.clear()
            instanceRef = null
        }
        super.onDestroy()
    }
}
