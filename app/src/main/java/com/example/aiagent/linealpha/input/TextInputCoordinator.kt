package com.example.aiagent.linealpha.input

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.example.aiagent.linealpha.model.TierResult
import com.example.aiagent.linealpha.safety.AlphaLogger
import com.example.aiagent.linealpha.safety.EditorStatePort
import kotlinx.coroutines.delay

data class InputRequest(
    val text: String,
    val editor: AccessibilityNodeInfo?
)

interface TextInjector {
    val tier: String
    suspend fun inject(request: InputRequest): TierResult
}

class SetTextInjector : TextInjector {
    override val tier = "INPUT_TIER_2_SET_TEXT"

    override suspend fun inject(request: InputRequest): TierResult {
        val editor = request.editor ?: return TierResult(tier, false, "editor_not_found")
        if (!editor.isEditable) return TierResult(tier, false, "not_editable")

        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                request.text
            )
        }
        val ok = editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        val verified = ok && (editor.text?.toString()?.contains(request.text) == true)
        if (!verified) {
            com.example.aiagent.AppLogger.log("SetTextInjector: text_mismatch (ok=$ok, actual=${editor.text?.toString()?.take(40)})")
        }
        return TierResult(tier, verified, if (verified) null else "text_mismatch")
    }
}

class ClipboardInjector(private val context: Context) : TextInjector {
    override val tier = "INPUT_TIER_3_CLIPBOARD"

    override suspend fun inject(request: InputRequest): TierResult {
        val editor = request.editor ?: return TierResult(tier, false, "editor_not_found")
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return TierResult(tier, false, "no_clipboard")

        val previous = cm.primaryClip

        cm.setPrimaryClip(ClipData.newPlainText("reply", request.text))
        return try {
            editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val ok = editor.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            TierResult(tier, ok, if (ok) null else "paste_rejected")
        } finally {
            try {
                if (previous != null) {
                    cm.setPrimaryClip(previous)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    cm.clearPrimaryClip()
                }
            } catch (_: Throwable) {}
        }
    }
}

class AccessibilityImeInjector(
    private val serviceProvider: () -> AccessibilityService?
) : TextInjector {
    constructor(service: AccessibilityService) : this({ service })

    override val tier = "INPUT_TIER_4_ACCESSIBILITY_IME"

    override suspend fun inject(request: InputRequest): TierResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return TierResult(tier, false, "api_below_33")
        }
        val editor = request.editor ?: return TierResult(tier, false, "editor_not_found")
        editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        editor.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        delay(150)

        val service = serviceProvider()
            ?: return TierResult(tier, false, "accessibility_service_unavailable")
        val inputMethod = try { service.inputMethod } catch (_: Throwable) { null }
            ?: return TierResult(tier, false, "input_method_unavailable")
        val connection = inputMethod.currentInputConnection
            ?: return TierResult(tier, false, "connection_unavailable")

        return try {
            connection.setSelection(0, Int.MAX_VALUE)
            connection.deleteSurroundingText(Int.MAX_VALUE, Int.MAX_VALUE)
            connection.commitText(
                request.text,
                1,
                android.view.inputmethod.TextAttribute.Builder().build()
            )
            runCatching {
                connection.javaClass.methods
                    .firstOrNull { it.name == "finishComposingText" && it.parameterCount == 0 }
                    ?.invoke(connection)
            }
            delay(150)
            val success = editor.text?.toString()?.contains(request.text) == true
            TierResult(tier, success, if (success) null else "commit_failed")
        } catch (e: Throwable) {
            TierResult(tier, false, "exception:${e.javaClass.simpleName}")
        }
    }
}

class TextInputCoordinator(
    private val injectors: List<TextInjector>,
    private val editorPort: EditorStatePort
) {
    suspend fun inject(request: InputRequest): TierResult {
        val editor = request.editor ?: return TierResult("INPUT", false, "no_editor")

        val previousText = runCatching { editorPort.readText(editor) }.getOrDefault("")

        for (injector in injectors) {
            val result = runCatching { injector.inject(request) }.getOrElse {
                TierResult(injector.tier, false, it.javaClass.simpleName)
            }
            AlphaLogger.logTier(result.tier, result.success, result.reason)
            if (result.success) return result
        }

        if (previousText.isNotEmpty()) {
            runCatching { editorPort.restoreText(editor, previousText) }
        }
        return TierResult("INPUT_FALLBACK", false, "all_input_tiers_failed")
    }
}
