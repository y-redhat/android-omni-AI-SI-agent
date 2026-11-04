package com.example.aiagent.linealpha.input

import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.aiagent.linealpha.model.TierResult
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class HeadlessImeBridge(
    private val context: Context,
    private val timeoutMs: Long = 1_500L
) : TextInjector {

    override val tier = "INPUT_TIER_5_SELECTED_IME"

    private val pending = mutableMapOf<String, (Boolean) -> Unit>()

    override suspend fun inject(request: InputRequest): TierResult {
        val editor = request.editor ?: return TierResult(tier, false, "editor_not_found")

        editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        editor.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        val reqId = System.currentTimeMillis().toString()
        val ok = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Boolean> { cont ->
                pending[reqId] = { success -> cont.resume(success) }
                sendCommitIntent(reqId, request.text)
                cont.invokeOnCancellation { pending.remove(reqId) }
            }
        } ?: false

        pending.remove(reqId)
        return TierResult(
            tier, ok,
            if (ok) null else "ime_timeout_or_not_selected"
        )
    }

    private fun sendCommitIntent(reqId: String, text: String) {
        val intent = Intent(ACTION_COMMIT_TEXT).apply {
            setPackage(IME_PACKAGE)
            putExtra(EXTRA_TEXT, text)
            putExtra(EXTRA_REQUEST_ID, reqId)
        }
        context.sendBroadcast(intent)
    }

    fun onResult(reqId: String, success: Boolean) {
        pending.remove(reqId)?.invoke(success)
    }

    companion object {
        const val ACTION_COMMIT_TEXT = "com.example.aiagent.HEADLESS_IME_COMMIT"
        const val IME_PACKAGE = "com.example.aiagent.headlessime"
        const val EXTRA_TEXT = "text"
        const val EXTRA_REQUEST_ID = "req_id"
    }
}
