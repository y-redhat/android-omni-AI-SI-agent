package com.example.aiagent.laya

import com.example.aiagent.AppLogger

class LlamaBridge(private val modelPath: String, private val nCtx: Int = 2048) {
    private var ctx: Long = 0L
    var nVocab: Int = 0
        private set

    companion object {
        init {
            try { System.loadLibrary("agent-native") } catch (_: Throwable) {}
        }
        @JvmStatic
        fun logFromNative(msg: String) {
            com.example.aiagent.AppLogger.log(msg)
        }
    }

    fun load(): Boolean = try {
        ctx = nativeLoad(modelPath, nCtx)
        if (ctx != 0L) nVocab = nativeNVocab(ctx)
        ctx != 0L
    } catch (e: Throwable) {
        AppLogger.log("Llama: load螟ｱ謨・${e.message}"); false
    }

    fun generateText(prompt: String, maxTokens: Int): String? = try {
        if (ctx == 0L) null else nativeGenerate(ctx, prompt, maxTokens, this)
    } catch (e: Throwable) { AppLogger.log("Llama: generate螟ｱ謨・${e.message}"); null }

    fun getChatTemplate(): String? = try {
        if (ctx == 0L) null else nativeChatTemplate(ctx)
    } catch (_: Throwable) { null }

    private external fun nativeGenerate(ctx: Long, prompt: String, maxTokens: Int, logger: Any): String?
    private external fun nativeChatTemplate(ctx: Long): String?

    fun close() {
        if (ctx != 0L) nativeFree(ctx)
        ctx = 0L
    }

    private external fun nativeLoad(path: String, nCtx: Int): Long
    private external fun nativeNVocab(ctx: Long): Int
    private external fun nativeFree(ctx: Long)
}
