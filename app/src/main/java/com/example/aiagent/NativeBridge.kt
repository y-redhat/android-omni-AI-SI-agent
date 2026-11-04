package com.example.aiagent

import android.util.Log

object NativeBridge {
    @Volatile var llmReady = false
    @Volatile private var loadAttempted = false
    @Volatile private var loadFailed = false

    /**
     * 明示的に呼ばれたときだけロードを試みる。
     * init{} での暗黙ロードは「触った瞬間クラッシュ」の地雷なので撤去済み。
     * 現状どこからも参照されていないなら触らないのが安全。
     */
    fun ensureLoaded(): Boolean {
        if (loadFailed) return false
        if (llmReady) return true
        if (loadAttempted) return false
        loadAttempted = true
        return try {
            System.loadLibrary("agent-native")
            llmReady = true
            AppLogger.log("NativeBridge: libagent-native loaded")
            true
        } catch (e: Throwable) {
            loadFailed = true
            try { Log.e("AIAgent", "native lib load failed: ${e.message}") } catch (_: Throwable) {}
            false
        }
    }

    external fun initLlm(modelPath: String, nCtx: Int, nThreads: Int): Boolean
    external fun generateResponse(prompt: String): String
    external fun releaseResources()
}
