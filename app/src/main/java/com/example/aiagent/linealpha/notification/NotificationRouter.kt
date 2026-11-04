package com.example.aiagent.linealpha.notification

import android.service.notification.StatusBarNotification
import com.example.aiagent.linealpha.AutoReplyPipeline

class NotificationRouter(
    private val pipeline: AutoReplyPipeline
) {
    private val parser = SharedNotificationParser()

    fun close() = pipeline.close()

    suspend fun route(sbn: StatusBarNotification) {
        val notification = parser.parse(sbn) ?: return
        pipeline.enqueue(notification)
    }
}
