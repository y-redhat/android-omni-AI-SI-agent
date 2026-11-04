package com.example.aiagent.linealpha.notification

import android.app.Notification
import android.os.Build
import android.service.notification.StatusBarNotification
import com.example.aiagent.linealpha.model.IncomingNotification
import java.security.MessageDigest

class SharedNotificationParser {

    fun parse(sbn: StatusBarNotification): IncomingNotification? {
        if (sbn.packageName != LINE_PACKAGE) return null
        val extras = sbn.notification?.extras ?: return null

        var text: String? = null
        var sender: String? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val messages = Notification.MessagingStyle.Message
                .getMessagesFromBundleArray(
                    extras.getParcelableArray(Notification.EXTRA_MESSAGES)
                ).orEmpty()

            val latestIncoming = messages.filter {
                it.senderPerson != null
            }.maxByOrNull { it.timestamp }

            if (messages.isNotEmpty() && latestIncoming == null) return null

            text = latestIncoming?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            sender = latestIncoming?.senderPerson?.name?.toString()?.trim()
        }

        if (text == null) {
            text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        }
        if (sender == null) {
            sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        }

        if (text.isNullOrBlank()) return null

        val conversationTitle = extras
            .getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?.toString()?.trim()

        val shortcutId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val method = sbn.javaClass.getMethod("getShortcutId")
                method.invoke(sbn) as? String
            } catch (_: Throwable) { null }
        } else null

        val isGroup = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)
        } else false

        val canonical = buildString {
            append(sbn.packageName).append('|')
            append(sbn.id).append('|')
            append(shortcutId ?: "").append('|')
            append(sender ?: "").append('|')
            append(conversationTitle ?: "").append('|')
            append(text)
        }

        return IncomingNotification(
            key = sbn.key,
            packageName = sbn.packageName,
            notificationId = sbn.id,
            postedAt = sbn.postTime,
            sender = sender,
            text = text,
            conversationTitle = conversationTitle,
            shortcutId = shortcutId,
            isGroup = isGroup,
            contentHash = canonical.sha256()
        )
    }

    private fun String.sha256(): String =
        MessageDigest.getInstance("SHA-256")
            .digest(toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        const val LINE_PACKAGE = "jp.naver.line.android"
    }
}
