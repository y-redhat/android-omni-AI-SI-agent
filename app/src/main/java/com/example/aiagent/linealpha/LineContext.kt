package com.example.aiagent.linealpha

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import com.example.aiagent.AgentAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

object LineContext {
    const val LINE_PKG = "jp.naver.line.android"

    enum class Side { ME, THEM, SYSTEM }

    data class Msg(val side: Side, val text: String, val time: String?, val top: Int)

    data class Ctx(val title: String, val msgs: List<Msg>, val draft: String) {
        fun transcript(max: Int = 30) = msgs.takeLast(max).joinToString("\n") {
            val who = when (it.side) {
                Side.ME -> "自分"
                Side.THEM -> "相手"
                Side.SYSTEM -> "--"
            }
            "$who: ${it.text}${it.time?.let { time -> " ($time)" } ?: ""}"
        }
    }

    private data class Node(
        val label: String,
        val bounds: Rect,
        val editable: Boolean,
        val clickable: Boolean,
        val role: String,
        val hint: String
    )

    private val timeRe = Regex("^\\d{1,2}:\\d{2}$")
    private val readRe = Regex("^既読( ?\\d+)?$|^未読$")
    private val dateRe = Regex("^((\\d{4}/)?\\d{1,2}/\\d{1,2}.*|今日|昨日|.*年.*月.*日.*|[月火水木金土日]曜日)$")
    private val ignoreRe = Regex("メッセージを入力|Message|^Search$")

    fun read(service: AccessibilityService): Ctx? {
        val root = service.rootInActiveWindow ?: return null
        val owned = mutableListOf<AccessibilityNodeInfo>()
        try {
            collect(root, owned)
            if (root.packageName?.toString() != LINE_PKG) return null
            return fromNodes(
                owned,
                service.resources.displayMetrics.widthPixels,
                service.resources.displayMetrics.heightPixels
            )
        } finally {
            owned.forEach { runCatching { it.recycle() } }
        }
    }

    fun fromNodes(
        nodes: List<AccessibilityNodeInfo>,
        screenW: Int,
        screenH: Int,
        titleHint: String? = null,
        composerTop: Int? = null
    ): Ctx? {
        if (screenW <= 0 || screenH <= 0) return null
        val snapshots = nodes.mapNotNull { node ->
            runCatching {
                if (!node.isVisibleToUser) return@mapNotNull null
                val bounds = Rect().also(node::getBoundsInScreen)
                val text = node.text?.toString()?.trim().orEmpty()
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) text else ""
                val contentDescription = node.contentDescription?.toString()?.trim().orEmpty()
                val label = text.takeIf { it.isNotBlank() && it != hint }
                    ?: contentDescription
                val role = node.className?.toString()?.substringAfterLast('.')?.lowercase().orEmpty()
                    .let { if (it.contains("image")) "image" else it }
                Node(label, bounds, node.isEditable, node.isClickable, role, hint)
            }.getOrNull()
        }
        return parse(snapshots, screenW, screenH, titleHint, composerTop)
    }

    suspend fun readWithHistory(service: AgentAccessibilityService, pages: Int): Ctx? {
        val base = read(service) ?: return null
        var all = base.msgs
        val pageCount = pages.coerceIn(0, 3)
        try {
            repeat(pageCount) {
                service.scroll(false)
                delay(350)
                val older = read(service) ?: return@repeat
                val known = all.map { it.side to it.text }.toSet()
                all = older.msgs.filter { (it.side to it.text) !in known } + all
            }
        } finally {
            withContext(NonCancellable) {
                repeat(pageCount) {
                    service.scroll(true)
                    delay(200)
                }
            }
        }
        return base.copy(msgs = all)
    }

    private fun parse(
        nodes: List<Node>,
        screenW: Int,
        screenH: Int,
        titleHint: String?,
        composerTop: Int?
    ): Ctx? {
        val input = nodes.filter { it.editable }.maxByOrNull { it.bounds.bottom }
        val listBottom = composerTop ?: input?.bounds?.top ?: (screenH * 0.9f).toInt()
        val listTop = (screenH * 0.12f).toInt()
        val title = titleHint?.takeIf { it.isNotBlank() } ?: nodes
            .filter {
                it.label.isNotBlank() && it.bounds.top >= screenH * 0.03f &&
                    it.bounds.bottom <= listTop + screenH * 0.04f
            }
            .minByOrNull { it.bounds.top }?.label ?: "不明"

        val area = nodes.filter {
            !it.editable && it.bounds.top >= listTop && it.bounds.bottom <= listBottom &&
                !ignoreRe.containsMatchIn(it.label) &&
                !(it.clickable && it.role.contains("button") && it.label.length < 3 &&
                    !timeRe.matches(it.label) && it.bounds.width() < screenW * 0.2f)
        }
        val times = area.filter { timeRe.matches(it.label) }
        val bubbles = area.filter {
            it.label.isNotBlank() && !timeRe.matches(it.label) && !readRe.matches(it.label)
        }.distinctBy { it.label to it.bounds.top / 8 }

        val messages = bubbles.sortedBy { it.bounds.top }.mapNotNull { bubble ->
            if (dateRe.matches(bubble.label)) {
                return@mapNotNull Msg(Side.SYSTEM, bubble.label, null, bubble.bounds.top)
            }
            val leftGap = bubble.bounds.left
            val rightGap = screenW - bubble.bounds.right
            var side = if (rightGap < leftGap * 0.6f) Side.ME else Side.THEM
            val time = times.minByOrNull {
                kotlin.math.abs(it.bounds.centerY() - bubble.bounds.centerY())
            }?.takeIf {
                kotlin.math.abs(it.bounds.centerY() - bubble.bounds.centerY()) < bubble.bounds.height()
            }
            if (time != null) {
                side = if (time.bounds.centerX() < bubble.bounds.centerX()) Side.ME else Side.THEM
            }
            val text = if (bubble.role == "image") {
                when {
                    bubble.label.contains("スタンプ") -> "[スタンプ]"
                    bubble.label.contains("写真") || bubble.label.contains("画像") -> "[画像]"
                    else -> return@mapNotNull null
                }
            } else bubble.label
            Msg(side, text, time?.label, bubble.bounds.top)
        }
        val draft = input?.label.orEmpty().takeIf { input?.hint != it }.orEmpty()
        return Ctx(title, messages, draft)
    }

    private fun collect(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        out += node
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { collect(it, out) }
        }
    }
}
