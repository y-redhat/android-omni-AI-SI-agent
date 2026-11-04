package com.example.aiagent

import android.app.Notification
import android.content.Intent
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.*
import java.util.ArrayDeque

class NotifListenerService : NotificationListenerService() {

    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(
        Dispatchers.IO.limitedParallelism(1) + SupervisorJob()
    )

    private val recentHashes = mutableSetOf<Int>()
    private val minuteWindow = ArrayDeque<Long>()
    private val MAX_PER_MINUTE = 3

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return

        if (!NotifSettings.isReadAllowed(applicationContext, pkg)) return

        // 重複排除
        val hash = sbn.key.hashCode()
        synchronized(recentHashes) {
            if (!recentHashes.add(hash)) return
            if (recentHashes.size > 100) recentHashes.clear()
        }

        // レート制限（3件/分）
        val now = System.currentTimeMillis()
        synchronized(minuteWindow) {
            while (minuteWindow.isNotEmpty() && now - minuteWindow.first() > 60_000) {
                minuteWindow.removeFirst()
            }
            if (minuteWindow.size >= MAX_PER_MINUTE) {
                AppLogger.log("通知: レート制限超過 → スキップ ($pkg)")
                return
            }
            minuteWindow.addLast(now)
        }

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        if (title.isBlank() && text.isBlank()) return

        scope.launch { handleNotification(pkg, title, text) }
    }

    private suspend fun handleNotification(pkg: String, title: String, text: String) {
        val appLabel = try {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(pkg, 0)
            ).toString()
        } catch (_: Exception) { pkg }

        val body = "$title: $text".take(500)

        val allowSummary = NotifSettings.isSummarizeAllowed(applicationContext, pkg)
        val isLong = body.length > 80

        val spoken: String = if (allowSummary && isLong) {
            val masked = PiiMasker.mask(body)
            val prompt = buildString {
                appendLine("以下の通知を1文で簡潔に要約してください。前置き不要、本文のみ。")
                appendLine()
                append(masked)
            }
            val summaryMasked = MistralClient.summarize(prompt)
            val summary = PiiMasker.unmask(summaryMasked)
            if (summary.isBlank()) body else summary
        } else {
            body
        }

        val finalText = "$appLabel から通知。$spoken"

        val intent = Intent(this, AgentService::class.java).apply {
            putExtra("EXTRA_SPEAK_ONLY", finalText)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}