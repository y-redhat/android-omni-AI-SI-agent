package com.example.aiagent.linealpha

import com.example.aiagent.AppLogger
import com.example.aiagent.linealpha.context.ConversationContextCollector
import android.content.Context
import com.example.aiagent.LayaRouter
import com.example.aiagent.SafetyMasker
import com.example.aiagent.linealpha.context.ContextVerifier
import com.example.aiagent.linealpha.draft.DraftRepository
import com.example.aiagent.linealpha.input.InputRequest
import com.example.aiagent.linealpha.input.TextInputCoordinator
import com.example.aiagent.linealpha.model.IncomingNotification
import com.example.aiagent.linealpha.safety.AutoReplySafetyGate
import com.example.aiagent.linealpha.safety.ExternalTextDecision
import com.example.aiagent.linealpha.safety.GateDecision
import com.example.aiagent.linealpha.safety.ReplyTextDecision
import com.example.aiagent.linealpha.safety.SensitiveTextGuard
import com.example.aiagent.linealpha.send.SafeSendCoordinator

class AutoReplyPipeline(
    private val ctx: Context,
    private val gate: AlphaFeatureGate,
    private val safetyGate: AutoReplySafetyGate,
    private val sensitiveGuard: SensitiveTextGuard,
    private val contextCollector: ConversationContextCollector,
    private val contextVerifier: ContextVerifier,
    private val replyGenerator: ReplyGenerator,
    private val inputCoordinator: TextInputCoordinator,
    private val sendCoordinator: SafeSendCoordinator,
    private val drafts: DraftRepository
) {
    fun close() = sendCoordinator.close()

    suspend fun enqueue(notification: IncomingNotification) {
        AppLogger.log("AutoReply: enqueue開始 key=${notification.key} text=${notification.text?.take(30)}")
        if (!gate.isLineAlphaEnabled()) {
            AppLogger.log("AutoReply: alphaGate OFF")
            return
        }
        if (FaceMapper.isOwnMessage(notification.text)) {
            AppLogger.log("AutoReply: 自分送信のためスキップ text=${notification.text?.take(30)}")
            return
        }

        try {
            val archive = com.example.aiagent.linealpha.notification.NotificationArchiveRepository(ctx)
            val conv = notification.conversationTitle ?: notification.sender ?: "unknown"
            val existing = archive.getRecent(conv, 1)
            if (existing.isEmpty()) {
                archive.insert(notification)
            }
        } catch (_: Throwable) {}

        val convName = notification.conversationTitle ?: notification.sender
        if (!PerConversationGate.shouldReply(ctx, convName)) {
            AppLogger.log("AutoReply: トーク「${convName}」は対象外のためスキップ")
            return
        }

        val text = notification.text ?: run {
            AppLogger.log("AutoReply: text が null")
            return
        }
        when (val d = sensitiveGuard.prepareForExternalAi(text)) {
            is ExternalTextDecision.Block -> {
                AppLogger.log("AutoReply: SensitiveBlock reason=${d.reasonCode}")
            drafts.saveBlocked(notification.contentHash, d.reasonCode)
                return
            }
            is ExternalTextDecision.Allow -> { }
        }


        val context = contextCollector.collect(notification) ?: run {
            drafts.saveBlocked(notification.contentHash, "context_unavailable")
            return
        }

        try {
            if (!contextVerifier.notificationMatchesScreen(notification, context)) {
                drafts.saveBlocked(context.fingerprint, "notification_screen_mismatch")
                return
            }

            val snapshot = context.toRuntimeSnapshot(isGroup = notification.isGroup)
            when (val g = safetyGate.check(snapshot)) {
                is GateDecision.Block -> {
                    drafts.saveBlocked(context.fingerprint, g.reasonCode)
                    return
                }
                GateDecision.Allow -> Unit
            }

            val maskedPrompt = context.toMaskedPrompt(notification)

            // Laya判定 + SafetyMasker
            val safetyCheck = LayaRouter.checkSafety(ctx, maskedPrompt)
            val maskResult = SafetyMasker.apply(safetyCheck, maskedPrompt)
            SafetyMasker.logMaskDecision(maskResult, "autoreply")

            when (maskResult.safety) {
                "BLOCK" -> {
                    drafts.saveBlocked(context.fingerprint, "laya_safety_blocked")
                    return
                }
                "MASK" -> {
                    AppLogger.log("AutoReply: MASK発生 → 置換後で返信生成")
                }
                else -> { /* SAFE: そのまま */ }
            }

            val safePrompt = maskResult.safeText
            if (safePrompt.isBlank()) {
                drafts.saveBlocked(context.fingerprint, "safety_empty")
                return
            }

            val reply = replyGenerator.generate(safePrompt)

            // ★ 追加1: 生成結果をログに出す
            AppLogger.log("AutoReply: generate結果 len=${reply.length} hasLabel=${FaceMapper.isOwnMessage(reply)} hasKaomoji=${reply.trim().startsWith("(")}")

            if (reply.isBlank()) {
                AppLogger.log("AutoReply: 返信が空のため中止")
                drafts.saveBlocked(context.fingerprint, "empty_generation")
                return
            }

            // ★ 追加2: 顔文字を毎回確実に付与（感情ごとの face は generate 済みのものを維持）
            val coreMessage = if (FaceMapper.isOwnMessage(reply)) {
                reply.substringAfter(FaceMapper.AGENT_LABEL).trim()
            } else {
                reply.trim()
            }
            val formattedReply = if (coreMessage.isBlank()) {
                reply
            } else if (FaceMapper.isOwnMessage(reply) && reply.trim().startsWith("(")) {
                // 既に kaomoji + label 付き → そのまま（感情ごとの face を維持）
                reply
            } else {
                AppLogger.log("AutoReply: ラベル/顔文字未付与のためFaceMapperを適用")
                FaceMapper.format("smile", coreMessage)
            }

            // ★ 修正3: 2回目のprepareReplyForSendingを削除（1回だけで十分）
            val finalReply = when (val r = sensitiveGuard.prepareReplyForSending(formattedReply)) {
                is ReplyTextDecision.Block -> {
                    drafts.saveBlocked(context.fingerprint, r.reasonCode)
                    return
                }
                is ReplyTextDecision.ManualReview -> {
                    drafts.saveForManualReview(context.fingerprint, r.redactedText, r.reasonCode)
                    return
                }
                is ReplyTextDecision.Allow -> r.text
            }

            AppLogger.log("AutoReply: 送信直前 len=${finalReply.length} prefix=${finalReply.take(20)}")

            val inputResult = inputCoordinator.inject(
                InputRequest(finalReply, context.editorNode)
            )
            if (!inputResult.success) {
                drafts.saveForManualReview(context.fingerprint, finalReply, "input_failed")
                return
            }

            val sent = sendCoordinator.sendOnce(context.fingerprint, finalReply, context.toSendContext())
            if (sent) {
                AppLogger.log("AutoReply: 送信成功 fp=${context.fingerprint.take(8)}")
            } else {
                drafts.saveForManualReview(context.fingerprint, finalReply, "send_failed")
                AppLogger.log("AutoReply: 送信失敗 → 下書き保存")
            }
        } finally {
            context.recycle()
        }
    }
}
