package com.example.aiagent.linealpha.safety

import android.view.accessibility.AccessibilityNodeInfo
import com.example.aiagent.AppLogger

object AlphaLogger {
    fun logTier(tier: String, success: Boolean, reason: String?) {
        AppLogger.log("TIER[$tier] success=$success reason=${reason ?: "-"}")
    }

    fun logBlocked(reasonCode: String) {
        AppLogger.log("BLOCKED reason=$reasonCode")
    }

    fun logSystemFailure(stage: String, t: Throwable) {
        AppLogger.log("FAIL[$stage] ${t.javaClass.simpleName}: ${t.message}")
    }
}

interface EditorStatePort {
    suspend fun readText(editor: AccessibilityNodeInfo): String
    suspend fun restoreText(editor: AccessibilityNodeInfo, text: String)
}

sealed class ExternalTextDecision {
    data class Allow(val textToSend: String) : ExternalTextDecision()
    data class Block(val reasonCode: String) : ExternalTextDecision()
}

sealed class ReplyTextDecision {
    data class Allow(val text: String) : ReplyTextDecision()
    data class ManualReview(val redactedText: String, val reasonCode: String) : ReplyTextDecision()
    data class Block(val reasonCode: String) : ReplyTextDecision()
}

class SensitiveTextGuard {
    private val email = Regex("""(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b""")
    private val phone = Regex("""(?<!\d)(?:\+?\d{1,3}[ .-]?)?\(?\d{2,4}\)?[ .-]\d{2,4}[ .-]\d{3,4}(?!\d)""")
    private val card = Regex("""(?<!\d)(?:\d[ -]?){13,19}(?!\d)""")
    private val password = Regex("""(?i)(?:password|passwd|passcode|パスワード|暗証番号)\s*(?:is|は|[:：=])\s*["']?([^\s,;，；"'`]{3,})""")
    private val otp = Regex("""(?i)(?:認証コード|確認コード|ワンタイム(?:パスワード)?|security code|verification code|one[- ]time password|\bOTP\b)\s*(?:(?:is|は|[:：=])\s*)?(\d{4,8})""")
    private val privateKey = Regex("""(?i)-----BEGIN (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----|(?:秘密鍵|private\s*key)""")
    private val recovery = Regex("""(?i)(?:recovery\s*phrase|seed\s*phrase|シードフレーズ|リカバリーフレーズ|復元フレーズ)""")
    private val token = Regex("""(?i)(?:api[_ -]?key|access[_ -]?token|refresh[_ -]?token|bearer|secret[_ -]?key)\s*(?:は|[:：=])\s*["']?([A-Za-z0-9._~+/=-]{8,})""")
    private val myNumber = Regex("""(?i)(?:マイナンバー|個人番号)\s*(?:は|[:：=])?\s*(\d{4}[ -]?\d{4}[ -]?\d{4})""")
    private val myNumberWithContext = Regex("""(?i)(?:マイナンバー|個人番号|mynumber).{0,10}\d{4}[\s\-]?\d{4}[\s\-]?\d{4}""")
    private val passport = Regex("""(?i)(?:passport|パスポート).{0,10}[A-Z]{1,2}\d{7,8}""")
    private val driverLicense = Regex("""(?i)(?:免許証|運転免許).{0,10}\d{12}""")
    private val bankAccount = Regex("""(?i)(?:口座番号|bank account).{0,10}\d{7,9}""")
    private val healthInsurance = Regex("""(?i)(?:保険証|健康保険).{0,10}\d{4,10}""")
    private val gpsCoordinates = Regex("""(?:lat|lon|緯度|経度)\s*[:：=]?\s*-?\d{1,3}\.\d+""")
    private val deviceId = Regex("""(?i)(?:device[\s_]?id|advertising[\s_]?id|android[\s_]?id|imei)\s*[:：=]?\s*[0-9a-f\-]{8,}""")

    fun prepareForExternalAi(text: String): ExternalTextDecision = try {
        when {
            text.isBlank() -> ExternalTextDecision.Block("empty_text")
            isBlockingSensitive(text) -> ExternalTextDecision.Block("sensitive_detected")
            else -> ExternalTextDecision.Allow(text)
        }
    } catch (_: Exception) { ExternalTextDecision.Block("sensitive_inspection_failed") }

    fun prepareReplyForSending(text: String): ReplyTextDecision = try {
        when {
            text.isBlank() -> ReplyTextDecision.Block("empty_reply")
            isBlockingSensitive(text) -> ReplyTextDecision.Block("sensitive_reply_blocked")
            else -> ReplyTextDecision.Allow(text)
        }
    } catch (_: Exception) { ReplyTextDecision.Block("sensitive_inspection_failed") }

    private fun isBlockingSensitive(text: String): Boolean {
        if (email.containsMatchIn(text)) return true
        if (phone.containsMatchIn(text)) return true
        if (password.containsMatchIn(text)) return true
        if (otp.containsMatchIn(text)) return true
        if (privateKey.containsMatchIn(text)) return true
        if (recovery.containsMatchIn(text)) return true
        if (token.containsMatchIn(text)) return true
        if (myNumber.containsMatchIn(text)) return true
        card.findAll(text).forEach { m ->
            val digits = m.value.filter(Char::isDigit)
            if (digits.length in 13..19 && passesLuhn(digits)) return true
        }
        if (myNumberWithContext.containsMatchIn(text)) return true
        if (passport.containsMatchIn(text)) return true
        if (driverLicense.containsMatchIn(text)) return true
        if (bankAccount.containsMatchIn(text)) return true
        if (healthInsurance.containsMatchIn(text)) return true
        if (gpsCoordinates.containsMatchIn(text)) return true
        if (deviceId.containsMatchIn(text)) return true
        return false
    }

    private fun passesLuhn(digits: String): Boolean {
        var sum = 0; var double = false
        for (ch in digits.reversed()) {
            var n = ch.digitToInt()
            if (double) { n *= 2; if (n > 9) n -= 9 }
            sum += n; double = !double
        }
        return sum % 10 == 0
    }
}

data class RuntimeSnapshot(
    val packageName: String,
    val isAppForeground: Boolean,
    val screenUnlocked: Boolean = true,
    val isGroupConversation: Boolean = false
)

data class AlphaRuntimePolicy(
    val automaticSendEnabled: Boolean = true,
    val requireUnlockedScreen: Boolean = true,
    val requireLineInForeground: Boolean = false,  // ← 緩和（通知受信時にLINE自動起動を別途追加）
    val allowGroupAutoReply: Boolean = false
)

sealed class GateDecision {
    object Allow : GateDecision()
    data class Block(val reasonCode: String) : GateDecision()
}

class AutoReplySafetyGate(private val policy: AlphaRuntimePolicy = AlphaRuntimePolicy()) {
    fun check(snapshot: RuntimeSnapshot): GateDecision {
        if (!policy.automaticSendEnabled) return GateDecision.Block("auto_send_disabled")
        if (policy.requireUnlockedScreen && !snapshot.screenUnlocked) return GateDecision.Block("screen_locked")
        if (policy.requireLineInForeground && !snapshot.isAppForeground) return GateDecision.Block("line_not_foreground")
        if (!policy.allowGroupAutoReply && snapshot.isGroupConversation) return GateDecision.Block("group_auto_reply_disabled")
        if (snapshot.packageName != "jp.naver.line.android") {
            return GateDecision.Block("not_line_app")
        }
        return GateDecision.Allow
    }
}
