package com.example.aiagent.linealpha.model

data class IncomingNotification(
    val key: String,
    val packageName: String,
    val notificationId: Int,
    val postedAt: Long,
    val sender: String?,
    val text: String?,
    val conversationTitle: String?,
    val shortcutId: String?,
    val isGroup: Boolean,
    val contentHash: String
)

enum class SendState { IN_FLIGHT, SENT, UNKNOWN }

data class SendRecord(
    val id: Long = 0,
    val conversation: String,
    val replyHash: String,
    val state: SendState,
    val updatedAt: Long
)

data class TierResult(
    val tier: String,
    val success: Boolean,
    val reason: String? = null
)
