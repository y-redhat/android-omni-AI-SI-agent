package com.example.aiagent.linealpha.send

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.example.aiagent.AgentAccessibilityService
import com.example.aiagent.linealpha.draft.DraftFallback
import com.example.aiagent.linealpha.model.SendRecord
import com.example.aiagent.linealpha.model.SendState
import com.example.aiagent.linealpha.persistence.AlphaDatabase
import com.example.aiagent.linealpha.safety.AlphaLogger
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.util.concurrent.atomic.AtomicBoolean

class PersistentSendGuard(private val db: AlphaDatabase) {
    fun close() = db.close()

    suspend fun reserve(conv: String, reply: String): Long? {
        val hash = AlphaDatabase.sha256(reply)
        val existing = db.findSendRecord(conv, hash)
        if (existing != null) return null
        val id = db.insertSendRecord(
            SendRecord(
                conversation = conv,
                replyHash = hash,
                state = SendState.IN_FLIGHT,
                updatedAt = System.currentTimeMillis()
            )
        )
        return if (id > 0) id else null
    }

    fun markSent(id: Long) = db.updateSendState(id, SendState.SENT, System.currentTimeMillis())
    fun markUnknown(id: Long) = db.updateSendState(id, SendState.UNKNOWN, System.currentTimeMillis())
}

class SafeSendCoordinator(
    private val service: AgentAccessibilityService?,
    private val locators: List<SendLocator>,
    private val sendGuard: PersistentSendGuard,
    private val draftFallback: DraftFallback
) {
    fun close() {
        locators.forEach { locator ->
            runCatching { locator.close() }
        }
        runCatching { sendGuard.close() }
        runCatching { draftFallback.close() }
    }

    suspend fun sendOnce(
        conversationId: String,
        replyText: String,
        sendContext: SendContext
    ): Boolean {
        val recordId = sendGuard.reserve(conversationId, replyText) ?: run {
            AlphaLogger.logBlocked("duplicate_send_prevented")
            return false
        }

        var clicked = false
        var baselineMessageCount: Int? = null

        for (attempt in 1..5) {
            val freshContext = refreshSendContext(sendContext)
            if (freshContext == null) {
                delay(200)
                continue
            }

            try {
                if (baselineMessageCount == null) {
                    baselineMessageCount = countMatchingMessageBubbles(freshContext.nodes, replyText)
                }

                for (locator in locators) {
                    val candidate = try {
                        locator.locate(freshContext)
                    } catch (e: Throwable) {
                        AlphaLogger.logTier(locator.tier, false, "exception:${e.javaClass.simpleName}")
                        null
                    } ?: continue

                    if (candidate.confidence < minimumConfidence(candidate.tier)) {
                        AlphaLogger.logTier(candidate.tier, false, "confidence_low:${candidate.confidence}")
                        continue
                    }

                    clicked = if (candidate.node != null) {
                        (service ?: AgentAccessibilityService.instance)
                            ?.performNodeClick(candidate.node) == true
                    } else if (candidate.centerX != null && candidate.centerY != null) {
                        dispatchTap(candidate.centerX, candidate.centerY)
                    } else false

                    if (clicked) {
                        AlphaLogger.logTier(candidate.tier, true, "attempt=$attempt")
                        break
                    }
                    AlphaLogger.logTier(candidate.tier, false, "click_failed")
                }
            } finally {
                recycleNodes(freshContext.nodes.drop(1))
            }

            if (clicked) break
            delay(200)
        }

        if (!clicked) {
            sendGuard.markUnknown(recordId)
            draftFallback.saveDraftWithoutRawLogging(replyText, "all_send_tiers_failed")
            return false
        }

        delay(1500)
        if (verifyMessageBubbleAppeared(replyText, baselineMessageCount ?: 0)) {
            sendGuard.markSent(recordId)
            return true
        }

        sendGuard.markUnknown(recordId)
        AlphaLogger.logBlocked("send_unverified_after_click")
        draftFallback.saveDraftWithoutRawLogging(replyText, "send_unverified_after_click")
        return false
    }

    private fun refreshSendContext(original: SendContext): SendContext? {
        val currentService = service ?: AgentAccessibilityService.instance ?: return null
        val root = currentService.rootInActiveWindow ?: return null
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        return try {
            collectNodes(root, nodes)
            val editor = nodes.firstOrNull { it.isEditable && it.isVisibleToUser }
            val composerBounds = Rect()
            if (editor != null) editor.getBoundsInScreen(composerBounds)
            else composerBounds.set(original.composerBounds)
            SendContext(nodes, composerBounds)
        } catch (_: Throwable) {
            recycleNodes(nodes.drop(1))
            null
        }
    }

    private suspend fun verifyMessageBubbleAppeared(replyText: String, baselineCount: Int): Boolean {
        val currentService = service ?: AgentAccessibilityService.instance ?: return false

        val currentText = currentService.currentEditorText().orEmpty()
        if (currentText.isBlank()) {
            delay(1200) // 送信完了アニメーション待ち
            return true
        }

        val root = currentService.rootInActiveWindow ?: return false
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        return try {
            collectNodes(root, nodes)
            countMatchingMessageBubbles(nodes, replyText) > baselineCount
        } catch (_: Throwable) {
            false
        } finally {
            recycleNodes(nodes.drop(1))
        }
    }

    private fun countMatchingMessageBubbles(
        nodes: List<AccessibilityNodeInfo>,
        replyText: String
    ): Int = nodes.count { node ->
        try {
            if (node.isEditable) return@count false
            val text = node.text?.toString()?.trim().orEmpty()
            text == replyText || (text.contains(replyText) && text.length < replyText.length + 20)
        } catch (_: Throwable) {
            false
        }
    }

    private fun collectNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        node ?: return
        out.add(node)
        for (index in 0 until node.childCount) {
            collectNodes(node.getChild(index), out)
        }
    }

    private fun recycleNodes(nodes: List<AccessibilityNodeInfo>) {
        nodes.forEach { node ->
            try { node.recycle() } catch (_: Throwable) {}
        }
    }

    private suspend fun dispatchTap(x: Float, y: Float): Boolean {
        val currentService = service ?: AgentAccessibilityService.instance ?: return false
        return suspendCancellableCoroutine { cont ->
            val completed = AtomicBoolean(false)
            fun resumeOnce(result: Boolean) {
                if (completed.compareAndSet(false, true) && cont.isActive) {
                    cont.resume(result)
                }
            }
            cont.invokeOnCancellation { completed.set(true) }
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
                .build()
            val accepted = try {
                currentService.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription) { resumeOnce(true) }
                    override fun onCancelled(g: GestureDescription) { resumeOnce(false) }
                }, null)
            } catch (_: Throwable) {
                false
            }
            if (!accepted) resumeOnce(false)
        }
    }

    private fun minimumConfidence(tier: String): Float = when (tier) {
        "SEND_TIER_1_DESCRIPTION" -> 0.90f
        "SEND_TIER_2_RESOURCE" -> 0.75f
        "SEND_TIER_3_VISION" -> 0.82f
        "SEND_TIER_4_OCR_RELATIVE" -> 0.50f
        "SEND_TIER_5_RATIO" -> 0.35f
        else -> 1.0f
    }
}
