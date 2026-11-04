package com.example.aiagent.linealpha.context

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import com.example.aiagent.AgentAccessibilityService
import com.example.aiagent.AppLogger
import com.example.aiagent.linealpha.model.IncomingNotification
import com.example.aiagent.linealpha.safety.RuntimeSnapshot
import com.example.aiagent.linealpha.send.ScreenshotProvider
import com.example.aiagent.linealpha.send.SendContext
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

data class CollectedContext(
    val fingerprint: String,
    val editorNode: AccessibilityNodeInfo?,
    val nodes: List<AccessibilityNodeInfo>,
    val composerBounds: Rect,
    val conversationTitle: String?
) {
    fun toSendContext(): SendContext = SendContext(nodes, composerBounds)

    fun toRuntimeSnapshot(isGroup: Boolean = false): RuntimeSnapshot {
        val svc = AgentAccessibilityService.instance
        val km = svc?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val unlocked = km?.isKeyguardLocked?.not() ?: true
        val activePackageName = try {
            svc?.rootInActiveWindow?.let { root ->
                try {
                    root.packageName?.toString()
                } finally {
                    root.recycle()
                }
            }
        } catch (_: Throwable) { null }
        return RuntimeSnapshot(
            packageName = activePackageName.orEmpty(),
            isAppForeground = activePackageName == "jp.naver.line.android",
            screenUnlocked = unlocked,
            isGroupConversation = isGroup
        )
    }

    suspend fun toMaskedPrompt(notification: IncomingNotification): String {
        val convName = conversationTitle ?: notification.sender ?: "相手"

        val archiveRepo = try {
            com.example.aiagent.linealpha.notification.NotificationArchiveRepository(
                AgentAccessibilityService.instance?.applicationContext
                    ?: throw IllegalStateException("context unavailable")
            )
        } catch (_: Throwable) { null }

        val archived = archiveRepo?.getRecent(convName, limit = 10) ?: emptyList()

        val screenPrompt = extractFromNodes(notification)
        val screenLineCount = screenPrompt?.lines()?.count { it.isNotBlank() } ?: 0

        val ocrPrompt = if (screenLineCount < 5) {
            extractFromOcr(notification).also {
                if (it != null) AppLogger.log("Context: OCR併用 (画面=${screenLineCount}行)")
            }
        } else null

        if (archived.isEmpty() && screenPrompt == null && ocrPrompt == null) {
            AppLogger.log("Context: 全層空 → スクロール1回試行")
            try {
                AgentAccessibilityService.instance?.scroll(forward = false)
                kotlinx.coroutines.delay(400)
                val retriedPrompt = extractFromNodes(notification)
                if (retriedPrompt != null) {
                    AppLogger.log("Context: スクロール後のノード取得成功")
                    return buildMergedPrompt(convName, archived, retriedPrompt, null, notification)
                }
            } catch (_: Throwable) {}
        }

        return buildMergedPrompt(convName, archived, screenPrompt, ocrPrompt, notification)
    }

    private fun buildMergedPrompt(
        convName: String,
        archived: List<Pair<String, String>>,
        screenPrompt: String?,
        ocrPrompt: String?,
        notification: IncomingNotification
    ): String = buildString {
        appendLine("[会話相手: $convName]")
        if (notification.isGroup) {
            appendLine("[最新発言者: ${notification.sender ?: "不明"}]")
        }
        appendLine()

        if (archived.isNotEmpty()) {
            appendLine("[過去の通知履歴（参考・古い順）]")
            archived.forEach { (sender, text) ->
                appendLine("$sender: $text")
            }
            appendLine()
        }

        if (screenPrompt != null) {
            appendLine("[現在の画面（直近）]")
            appendLine(screenPrompt)
            appendLine()
        }

        if (ocrPrompt != null) {
            appendLine("[画面OCR（補完）]")
            appendLine(ocrPrompt.take(800))
            appendLine()
        }

        appendLine("[返信対象の最新メッセージ]")
        appendLine("${notification.sender ?: convName}: ${notification.text.orEmpty()}")
        appendLine()
        append("この会話の流れを踏まえて、$convName に返信してください。")
    }

    private fun extractFromNodes(notification: IncomingNotification): String? {
        val service = AgentAccessibilityService.instance
        val conversationName = conversationTitle ?: notification.sender ?: "相手"
        val incomingName = if (notification.isGroup) notification.sender ?: "相手" else conversationName
        val screenWidth = service?.resources?.displayMetrics?.widthPixels ?: 1080
        val screenHeight = service?.resources?.displayMetrics?.heightPixels
            ?: nodes.mapNotNull { node ->
                runCatching { Rect().also(node::getBoundsInScreen).bottom }.getOrNull()
            }.maxOrNull() ?: return null
        val context = com.example.aiagent.linealpha.LineContext.fromNodes(
            nodes = nodes,
            screenW = screenWidth,
            screenH = screenHeight,
            titleHint = conversationName,
            composerTop = composerBounds.top
        ) ?: return null
        val transcript = context.transcript(20)
        if (transcript.isBlank()) return null

        return buildString {
            appendLine("[会話相手: $conversationName]")
            if (notification.isGroup) appendLine("[最新発言者: $incomingName]")
            appendLine("[これまでの会話（画面上から時系列）]")
            appendLine(transcript)
            appendLine()
            appendLine("[返信対象の最新メッセージ]")
            appendLine("$incomingName: ${notification.text.orEmpty()}")
            appendLine()
            append("この会話の流れを踏まえて、$conversationName に返信してください。")
        }
    }

    private suspend fun extractFromOcr(notification: IncomingNotification): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val service = AgentAccessibilityService.instance ?: return null
        val screenshot = ScreenshotProvider(service).capture() ?: return null
        val recognizer = TextRecognition.getClient(
            JapaneseTextRecognizerOptions.Builder().build()
        )
        var cropped: Bitmap? = null

        return try {
            val cropTop = (screenshot.height * 0.20f).toInt().coerceIn(0, screenshot.height - 1)
            val cropBottom = (composerBounds.top - 50).coerceIn(cropTop + 1, screenshot.height)
            cropped = Bitmap.createBitmap(
                screenshot, 0, cropTop, screenshot.width, cropBottom - cropTop
            )
            val resultLines = suspendCancellableCoroutine<List<String>> { continuation ->
                recognizer.process(InputImage.fromBitmap(cropped!!, 0))
                    .addOnSuccessListener { result ->
                        if (continuation.isActive) {
                            continuation.resume(result.textBlocks.flatMap { block ->
                                block.lines.map { it.text.trim() }.filter { it.isNotBlank() }
                            })
                        }
                    }
                    .addOnFailureListener {
                        if (continuation.isActive) continuation.resume(emptyList())
                    }
            }
            if (resultLines.isEmpty()) return null

            val conversationName = conversationTitle ?: notification.sender ?: "相手"
            val incomingName = if (notification.isGroup) notification.sender ?: "相手" else conversationName
            buildString {
                appendLine("[会話相手: $conversationName]")
                appendLine("[会話履歴（OCR読み取り、発言者の区別は不確実）]")
                resultLines.takeLast(20).forEach { appendLine(it) }
                appendLine()
                appendLine("[返信対象の最新メッセージ]")
                appendLine("$incomingName: ${notification.text.orEmpty()}")
                appendLine()
                append("OCR履歴の発言者を断定せず、最新メッセージに返信してください。")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } finally {
            recognizer.close()
            cropped?.recycle()
            screenshot.recycle()
        }
    }

    private fun buildFallbackPrompt(notification: IncomingNotification): String {
        val conversationName = conversationTitle ?: notification.sender ?: "相手"
        return "[会話相手: $conversationName]\n" +
                "[画面から会話履歴を取得できませんでした]\n" +
                "[返信対象の最新メッセージ]\n" +
                "$conversationName: ${notification.text.orEmpty()}\n" +
                "このメッセージだけに、文脈を推測せず返信してください。"
    }

    fun recycle() {
        nodes.forEach {
            try {
                it.recycle()
            } catch (_: Throwable) {}
        }
    }
}

class ConversationContextCollector {

    fun collect(notification: IncomingNotification): CollectedContext? {
        val service = AgentAccessibilityService.instance ?: return null
        val rootNode = service.rootInActiveWindow ?: return null
        val isLineForeground = try {
            rootNode.packageName?.toString() == "jp.naver.line.android"
        } catch (_: Throwable) {
            false
        }
        if (!isLineForeground) {
            rootNode.recycle()
            return null
        }

        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        traverseNodes(rootNode, allNodes)

        val editorNode = allNodes.firstOrNull { it.isEditable && it.isVisibleToUser }

        val composerBounds = Rect()
        if (editorNode != null) {
            editorNode.getBoundsInScreen(composerBounds)
        } else {
            composerBounds.set(0, 1000, 1080, 1920)
        }

        return CollectedContext(
            fingerprint = notification.contentHash,
            editorNode = editorNode,
            nodes = allNodes,
            composerBounds = composerBounds,
            conversationTitle = notification.conversationTitle ?: notification.sender
        )
    }

    private fun traverseNodes(node: AccessibilityNodeInfo?, list: MutableList<AccessibilityNodeInfo>) {
        node ?: return
        list.add(node)
        for (i in 0 until node.childCount) {
            traverseNodes(node.getChild(i), list)
        }
    }
}

class ContextVerifier {
    fun notificationMatchesScreen(
        notification: IncomingNotification,
        context: CollectedContext
    ): Boolean {
        if (notification.packageName != "jp.naver.line.android") return false

        val expected = notification.conversationTitle?.takeIf { it.isNotBlank() }
            ?: notification.sender
        if (expected.isNullOrBlank()) return false

        val screenHeight = context.nodes.mapNotNull { node ->
            val r = Rect()
            try {
                node.getBoundsInScreen(r)
                r.bottom
            } catch (_: Throwable) { null }
        }.maxOrNull() ?: return false

        val titleBarBottom = (screenHeight * 0.20f).toInt()

        val titleCandidates = context.nodes.mapNotNull { node ->
            val r = Rect()
            try {
                if (!node.isVisibleToUser) return@mapNotNull null
                node.getBoundsInScreen(r)
                if (r.bottom > titleBarBottom) return@mapNotNull null
                node.text?.toString()?.trim()?.takeIf { it.isNotBlank() }
            } catch (_: Throwable) { null }
        }

        return titleCandidates.any { title -> titleMatches(title, expected) }
    }

    private fun titleMatches(candidate: String, expected: String): Boolean {
        val normalizedCandidate = candidate.replace(Regex("\\s+"), "").trim()
        val normalizedExpected = expected.replace(Regex("\\s+"), "").trim()
        if (normalizedCandidate.contains(normalizedExpected, ignoreCase = true)) return true

        val visiblePrefix = when {
            normalizedCandidate.endsWith("…") -> normalizedCandidate.dropLast(1)
            normalizedCandidate.endsWith("...") -> normalizedCandidate.dropLast(3)
            else -> return false
        }
        return visiblePrefix.length >= 4 &&
                normalizedExpected.startsWith(visiblePrefix, ignoreCase = true)
    }
}
