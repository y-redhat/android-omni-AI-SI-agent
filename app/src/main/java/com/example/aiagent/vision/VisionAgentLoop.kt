package com.example.aiagent.vision

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import com.example.aiagent.AppLogger
import com.example.aiagent.linealpha.send.ScreenshotProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

data class LoopStep(
    val index: Int,
    val action: ScreenAction,
    val screenChanged: Boolean
)

sealed class LoopResult {
    data class Success(val summary: String, val steps: List<LoopStep>) : LoopResult()
    data class Failed(val reason: String, val steps: List<LoopStep>) : LoopResult()
    data class Blocked(val reason: String) : LoopResult()
    object Interrupted : LoopResult()
}

class VisionAgentLoop(
    private val serviceProvider: () -> AccessibilityService?,
    private val maxSteps: Int = 15,
    private val maxDurationMs: Long = 60_000L,
    private val maxSameScreen: Int = 3,
    private val maxSameAction: Int = 3,
    private val useSetOfMark: Boolean = false
) {
    @Volatile var shouldStop = java.util.concurrent.atomic.AtomicBoolean(false)
        private set

    fun stop() = shouldStop.set(true)

    private val decider = VisionActionDecider(serviceProvider)
    private val screenshot = ScreenshotProvider(serviceProvider)

    suspend fun run(
        goal: String,
        onProgress: (String) -> Unit = {}
    ): LoopResult = withContext(Dispatchers.IO) {
        val service = serviceProvider() ?: return@withContext LoopResult.Failed("Service未接続", emptyList())

        if (VisionSafetyGuard.isDangerousGoal(goal)) {
            return@withContext LoopResult.Blocked("危険なゴールを検出: $goal")
        }

        com.example.aiagent.vision.VisionSettings.recordRun(service.applicationContext)

        val startTime = System.currentTimeMillis()
        val history = mutableListOf<LoopStep>()
        var lastHash: String? = null
        var sameScreenCount = 0
        var lastActionKey: String? = null
        var sameActionCount = 0
        var consecutiveDeciderFails = 0
        var useSoM = useSetOfMark

        for (step in 1..maxSteps) {
            if (shouldStop.get()) return@withContext LoopResult.Interrupted
            if (System.currentTimeMillis() - startTime > maxDurationMs) {
                return@withContext LoopResult.Failed("タイムアウト (${maxDurationMs}ms)", history)
            }

            val foregroundPkg = service.rootInActiveWindow?.packageName?.toString()
            if (VisionSafetyGuard.isBlockedPackage(service.applicationContext, foregroundPkg)) {
                return@withContext LoopResult.Blocked("ブロック対象アプリ: $foregroundPkg")
            }

            val shot = screenshot.capture() ?: return@withContext LoopResult.Failed("スクショ失敗", history)
            val hash = hashOf(shot)
            if (hash == lastHash) sameScreenCount++ else sameScreenCount = 0
            if (sameScreenCount >= maxSameScreen) {
                shot.recycle()
                return@withContext LoopResult.Failed("画面が変化しない (${maxSameScreen}回連続)", history)
            }
            lastHash = hash
            shot.recycle()

            onProgress("Step $step: 判断中...")
            val decision = decider.decide(goal, history, useSoM)
            if (decision == null) {
                consecutiveDeciderFails++
                if (consecutiveDeciderFails >= 2 && !useSoM) {
                    useSoM = true
                    com.example.aiagent.AppLogger.log("VisionLoop: Set-of-Markに自動切替")
                }
                if (consecutiveDeciderFails >= 3) {
                    return@withContext LoopResult.Failed("VLM判断が${consecutiveDeciderFails}回連続失敗", history)
                }
                delay(500)
                continue
            }
            consecutiveDeciderFails = 0

            AppLogger.log("VisionLoop[$step]: action=${decision.action} conf=${decision.confidence} reason=${decision.reason.take(80)}")

            when (decision.action) {
                "done" -> return@withContext LoopResult.Success(decision.text ?: "完了", history)
                "failed", "none" -> return@withContext LoopResult.Failed(decision.reason.ifBlank { "VLMが失敗を報告" }, history)
            }

            val actionKey = "${decision.action}|${decision.x}|${decision.y}"
            if (actionKey == lastActionKey) sameActionCount++ else sameActionCount = 0
            if (sameActionCount >= maxSameAction) {
                return@withContext LoopResult.Failed("同一アクション${maxSameAction}回連続", history)
            }
            lastActionKey = actionKey

            onProgress("Step $step: ${decision.action} (${decision.x}, ${decision.y})")
            val ok = VisionActionExecutor.execute(service, decision)

            delay(600)
            val afterShot = screenshot.capture()
            val afterHash = afterShot?.let { hashOf(it) }
            afterShot?.recycle()
            val changed = afterHash != null && afterHash != hash

            history.add(LoopStep(step, decision, changed))
            AppLogger.log("VisionLoop[$step]: executed=$ok changed=$changed")
        }

        return@withContext LoopResult.Failed("最大${maxSteps}ステップ到達", history)
    }

    private fun hashOf(bmp: Bitmap): String {
        val small = Bitmap.createScaledBitmap(bmp, 64, 128, false)
        return try {
            val baos = java.io.ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.PNG, 100, baos)
            java.security.MessageDigest.getInstance("MD5")
                .digest(baos.toByteArray()).joinToString("") { "%02x".format(it) }
        } finally {
            small.recycle()
        }
    }
}