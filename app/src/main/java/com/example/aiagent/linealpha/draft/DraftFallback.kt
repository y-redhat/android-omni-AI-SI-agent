package com.example.aiagent.linealpha.draft

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import com.example.aiagent.linealpha.safety.AlphaLogger

class DraftNotifier(private val ctx: Context) {
    private val channelId = "line_alpha_draft"

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "LINE Alpha 下書き", NotificationManager.IMPORTANCE_DEFAULT)
            ctx.getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    fun notifyManualReview(reasonCode: String) {
        ensureChannel()
        val n = NotificationCompat.Builder(ctx, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("自動返信を下書きに保存しました")
            .setContentText("理由: $reasonCode")
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java)
            ?.notify(reasonCode.hashCode(), n)
    }
}

class DraftFallback(
    private val drafts: DraftRepository,
    private val notifier: DraftNotifier
) {
    fun close() = drafts.close()

    fun saveDraftWithoutRawLogging(text: String, reasonCode: String) {
        drafts.saveForManualReview("unknown", text, reasonCode)
        notifier.notifyManualReview(reasonCode)
        AlphaLogger.logBlocked("fallback_to_draft:$reasonCode")
    }
}
