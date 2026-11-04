package com.example.aiagent.linealpha.send

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

data class SendContext(
    val nodes: List<AccessibilityNodeInfo>,
    val composerBounds: Rect
) {
    fun isInComposerRegion(node: AccessibilityNodeInfo): Boolean {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)

        val verticalPadding = 60
        val inVerticalBand = bounds.top >= composerBounds.top - verticalPadding &&
                bounds.bottom <= composerBounds.bottom + verticalPadding
        val isToRightOfComposer = bounds.left >= composerBounds.right - 20
        val isOverlappingComposer = Rect.intersects(composerBounds, bounds)

        return inVerticalBand && (isToRightOfComposer || isOverlappingComposer)
    }
}

data class SendCandidate(
    val tier: String,
    val node: AccessibilityNodeInfo? = null,
    val centerX: Float? = null,
    val centerY: Float? = null,
    val confidence: Float
)

interface SendLocator {
    val tier: String
    suspend fun locate(context: SendContext): SendCandidate?
    fun close() {}
}

class DescriptionSendLocator : SendLocator {
    override val tier = "SEND_TIER_1_DESCRIPTION"
    private val labels = setOf("送信", "send", "发送", "傳送", "보내기")

    override suspend fun locate(context: SendContext): SendCandidate? =
        context.nodes.asSequence()
            .filter { it.isVisibleToUser && it.isClickable }
            .filter {
                it.contentDescription?.toString()?.trim()?.lowercase() in labels
            }
            .filter(context::isInComposerRegion)
            .map { SendCandidate(tier, node = it, confidence = 0.95f) }
            .maxByOrNull { it.confidence }
}

class ResourceSendLocator : SendLocator {
    override val tier = "SEND_TIER_2_RESOURCE"

    override suspend fun locate(context: SendContext): SendCandidate? =
        context.nodes.asSequence()
            .filter { it.isVisibleToUser && it.isClickable }
            .filter(context::isInComposerRegion)
            .filter { node ->
                val id = node.viewIdResourceName.orEmpty().lowercase()
                id.contains("send") || id.contains("submit")
            }
            .map { SendCandidate(tier, node = it, confidence = 0.80f) }
            .maxByOrNull { it.confidence }
}
