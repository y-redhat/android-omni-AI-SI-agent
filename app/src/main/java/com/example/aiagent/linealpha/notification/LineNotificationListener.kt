package com.example.aiagent.linealpha.notification

import android.app.NotificationChannel
import android.content.Intent
import android.app.NotificationManager
import android.content.ComponentName
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.example.aiagent.linealpha.AlphaFeatureGate
import com.example.aiagent.linealpha.AlphaDependencies
import com.example.aiagent.linealpha.safety.AlphaLogger
import kotlinx.coroutines.*

class LineNotificationListener : NotificationListenerService() {

    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    @Volatile private var router: NotificationRouter? = null
    @Volatile private var archive: NotificationArchiveRepository? = null
    private val recentHashes: MutableSet<String> =
        java.util.Collections.synchronizedSet(mutableSetOf())

    override fun onCreate() {
        super.onCreate()
        com.example.aiagent.AppLogger.init(applicationContext)
        archive = NotificationArchiveRepository(applicationContext)
        createChannel()
        startForegroundSafe()
        initializeRouter()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        com.example.aiagent.AppLogger.log("通知受信: pkg=${sbn.packageName} key=${sbn.key}")
        if (sbn.packageName != SharedNotificationParser.LINE_PACKAGE) {
            com.example.aiagent.AppLogger.log("通知: LINE以外のためスキップ pkg=${sbn.packageName}")
            return
        }
        val gate = AlphaFeatureGate(this)
        com.example.aiagent.AppLogger.log("通知: alphaEnabled=${gate.isLineAlphaEnabled()} emergencyStopped=${gate.isEmergencyStopped()}")
        if (!gate.isLineAlphaEnabled() || gate.isEmergencyStopped()) {
            com.example.aiagent.AppLogger.log("通知: alphaGate OFF のためスキップ")
            return
        }
        val activeRouter = router ?: initializeRouter() ?: return

        val hash = "${sbn.key}|${sbn.postTime}"
        synchronized(recentHashes) {
            if (!recentHashes.add(hash)) {
                com.example.aiagent.AppLogger.log("通知: 重複のためスキップ hash=$hash")
                return
            }
            if (recentHashes.size > 200) {
                recentHashes.remove(recentHashes.first())
            }
        }

        scope.launch {
            try {
                val svc = com.example.aiagent.AgentAccessibilityService.instance
                val currentPkg = svc?.currentRootNode()?.packageName?.toString() ?: ""
                com.example.aiagent.AppLogger.log("通知: 現在の前面 pkg=$currentPkg")
                if (currentPkg != "jp.naver.line.android") {
                    com.example.aiagent.AppLogger.log("通知: LINEが前面でないため起動を試行")
                    val intent = packageManager.getLaunchIntentForPackage("jp.naver.line.android")
                        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    if (intent != null) {
                        try { startActivity(intent) } catch (_: Throwable) {}
                        delay(1500)
                    }
                }
            } catch (_: Throwable) {}

            try {
                val parser = SharedNotificationParser()
                parser.parse(sbn)?.let { notification ->
                    archive?.insert(notification)
                    com.example.aiagent.AppLogger.log("NotifArchive: 蓄積 ${notification.sender} → ${notification.text?.take(30)}")
                }
            } catch (e: Throwable) {
                com.example.aiagent.AppLogger.log("NotifArchive: 蓄積失敗 ${e.message}")
            }

            runCatching { activeRouter.route(sbn) }
                .onFailure { AlphaLogger.logSystemFailure("notification", it) }
        }
    }

    private fun initializeRouter(): NotificationRouter? {
        router?.let { return it }
        return try {
            AlphaDependencies.buildRouter(this).also { router = it }
        } catch (t: Throwable) {
            AlphaLogger.logSystemFailure("router_init", t)
            null
        }
    }

    override fun onListenerDisconnected() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                requestRebind(ComponentName(this, LineNotificationListener::class.java))
            } catch (_: Throwable) {}
        }
    }

    private fun startForegroundSafe() {
        try {
            val n = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("LINE通知監視")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (_: Throwable) {}
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "LINE Alpha", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onDestroy() {
        scope.cancel()
        router?.let { runCatching { it.close() } }
        router = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "line_alpha_listener"
        private const val NOTIF_ID = 1001
    }
}
