package com.example.aiagent

import android.accessibilityservice.AccessibilityService
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.ExistingWorkPolicy
import com.example.aiagent.laya.LfmModelDownloadWorker
import com.example.aiagent.linealpha.FaceMapper
import com.example.aiagent.linealpha.draft.DraftFallback
import com.example.aiagent.linealpha.draft.DraftNotifier
import com.example.aiagent.linealpha.draft.DraftRepository
import com.example.aiagent.linealpha.persistence.AlphaDatabase
import com.example.aiagent.linealpha.send.CalibrationStore
import com.example.aiagent.linealpha.send.DescriptionSendLocator
import com.example.aiagent.linealpha.send.OcrRelativeSendLocator
import com.example.aiagent.linealpha.send.PersistentSendGuard
import com.example.aiagent.linealpha.send.RatioSendLocator
import com.example.aiagent.linealpha.send.ResourceSendLocator
import com.example.aiagent.linealpha.send.SafeSendCoordinator
import com.example.aiagent.linealpha.send.SendContext
import com.example.aiagent.linealpha.send.SendLocator
import com.example.aiagent.linealpha.send.VisionSendLocator
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class AgentService : Service(), TextToSpeech.OnInitListener {

    companion object {
        @Volatile var instance: AgentService? = null
    }

    @Volatile private var currentVisionLoop: com.example.aiagent.vision.VisionAgentLoop? = null

    fun stopVisionLoop() {
        currentVisionLoop?.stop()
        currentVisionLoop = null
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    @Volatile private var ttsInitRequested = false
    @Volatile private var ttsInitStartedAt = 0L
    private val ttsInitLock = Any()
    private data class PendingSpeech(val text: String, val queueMode: Int, val logLabel: String)
    private val pendingSpeech = ArrayDeque<PendingSpeech>()
    private val pendingSpeechLock = Any()
    @Volatile private var isDestroying = false
    private val voiceEngineStart = Runnable {
        val startedAt = System.currentTimeMillis()
        startVoiceEngine()
        AppLogger.log("[PERF] delayed voiceEngine initialization ${System.currentTimeMillis() - startedAt}ms")
    }
    private var voiceEngine: LocalVoiceEngine? = null
    @Volatile private var safeSendCoordinator: SafeSendCoordinator? = null
    @Volatile private var coordinatorOwner: WeakReference<AgentAccessibilityService>? = null
    @Volatile private var activePromptId = 0

    @Volatile private var ttsSpeaking = false
    private var ttsTimeoutJob: Job? = null

    private val promptMutex = Mutex()
    private val lastPromptTime = AtomicLong(0L)
    private val promptCounter = AtomicInteger(0)
    private val MIN_PROMPT_INTERVAL_MS = 1500L
    private val pendingAnswerLock = Any()
    @Volatile private var pendingAnswer: CompletableDeferred<String>? = null

    // ★ コンテキスト管理
    private val conversationHistory = mutableListOf<String>()
    private val PROMPT_LIMIT = 10
    @Volatile private var promptInCycle = 0
    @Volatile private var isDiaryWriting = false
    private val historyLock = Any()
    private val pendingPromptLock = Any()
    private val pendingPrompts = ArrayDeque<String>()
    private val drainingPendingPrompts = java.util.concurrent.atomic.AtomicBoolean(false)

    // ★ ウェイクワード内部状態
    private enum class WakeState { STANDBY, ARMED }
    @Volatile private var wakeState = WakeState.STANDBY
    @Volatile private var armedUntil = 0L
    private val ARMED_DURATION_MS = 15_000L

    override fun onCreate() {
        super.onCreate()
        val createStart = System.currentTimeMillis()
        var perfMark = createStart
        fun perfMark(label: String) {
            val now = System.currentTimeMillis()
            AppLogger.log("[PERF] AgentService.$label +${now - perfMark}ms")
            perfMark = now
        }
        instance = this
        AppLogger.init(applicationContext)
        Perf.load(applicationContext)
        AppLogger.log("===== AgentService.onCreate =====")
        perfMark("logger/settings")

        // ★ 未捕捉例外ハンドラ（ファイル直書き → 遅延kill でログを残す）
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val full = try { throwable.stackTraceToString() } catch (_: Throwable) { "no stack" }
            if (BuildConfig.DEBUG) {
                try {
                    java.io.File(filesDir, "agent.log")
                        .appendText("\n!!! FATAL on ${thread.name}\n$full\n")
                } catch (_: Throwable) {}
            }
            try { android.util.Log.e("AIAgent", "FATAL", throwable) } catch (_: Throwable) {}

            // ファイルI/O完了を待つため kill を遅延
            try {
                Handler(Looper.getMainLooper()).postDelayed({
                    android.os.Process.killProcess(android.os.Process.myPid())
                }, 800)
            } catch (_: Throwable) {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
        perfMark("exception-handler")

        val appRegStart = System.currentTimeMillis()
        AppRegistry.scanAsync(applicationContext) {
            AppLogger.log("AppRegistry: scan complete (${System.currentTimeMillis() - appRegStart}ms)")
        }
        perfMark("AppRegistry.scanAsync scheduled")

        val savedMode = AgentSettings.loadListeningMode(applicationContext)
        AgentSettings.setListeningMode(savedMode)
        AppLogger.log("ListeningMode: $savedMode")

        createNotificationChannel()
        perfMark("listening-mode/channel")

        val notification = NotificationCompat.Builder(this, "AGENT_CHANNEL")
            .setContentTitle("AIエージェント稼働中")
            .setContentText("Groq APIモード")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        // ★ FGS開始を防御
        val fgStart = System.currentTimeMillis()
        try {
            startForeground(1, notification)
            AppLogger.log("startForeground 成功 (${System.currentTimeMillis() - fgStart}ms)")
        } catch (e: Throwable) {
            AppLogger.log("startForeground失敗: ${e.stackTraceToString().take(400)}")
            stopSelf()
            return
        }
        perfMark("startForeground")

        // TTS は初回 speak() 時に遅延生成
        AppLogger.log("[PERF] TTS initialization deferred until first utterance")
        perfMark("TTS deferred")

        // registerTools は Default スレッドで非同期実行
        val regStart = System.currentTimeMillis()
        AppLogger.log("[PERF] registerTools scheduled")
        com.example.aiagent.agent.ToolRegistry.beginRegistration()
        serviceScope.launch(Dispatchers.Default) {
            try {
                registerTools()
                com.example.aiagent.agent.ToolRegistry.markReady()
                AppLogger.log("registerTools done: ${System.currentTimeMillis() - regStart}ms")
            } catch (e: Throwable) {
                AppLogger.log("registerTools失敗:\n${e.stackTraceToString()}")
                com.example.aiagent.agent.ToolRegistry.markFailed(e)
            }
        }
        perfMark("registerTools scheduled")

        mainHandler.postDelayed(voiceEngineStart, 3000L)
        AppLogger.log("[PERF] voiceEngine scheduled after 3000ms")
        perfMark("voiceEngine scheduled")

        // PiiNerMasker は初回 checkSafety 時に遅延初期化（initIfNeeded）
        AppLogger.log("[PERF] PiiNer initialization deferred until safety check")
        perfMark("PiiNer deferred")

        mainHandler.postDelayed({
            val idleStart = System.currentTimeMillis()
            try {
                PersonalityEngine.startIdleWatcher { comment ->
                    mainHandler.post { speak(comment) }
                }
                AppLogger.log("[PERF] IdleWatcher started after ${idleStart - createStart}ms")
            } catch (e: Throwable) {
                AppLogger.log("idleWatcher起動失敗: ${e.message}")
            }
        }, 10000)
        AppLogger.log("[PERF] IdleWatcher scheduled after 10000ms")

        AppLogger.log("AgentService.onCreate total: ${System.currentTimeMillis() - createStart}ms")
        AppLogger.log("AgentService: サービス起動（Groq APIモード）")
    }

    private fun handleWakeWordMode(text: String) {
        if (capturePendingAnswer(text)) return
        if (ttsSpeaking || tts?.isSpeaking == true) return

        when (wakeState) {
            WakeState.STANDBY -> {
                if (!WakeWordDetector.containsWakeWord(text)) {
                    AppLogger.log("STANDBY: 破棄「$text」")
                    return
                }
                AppLogger.log("Wake word 検出: 「$text」")
                wakeState = WakeState.ARMED
                armedUntil = System.currentTimeMillis() + ARMED_DURATION_MS
                speak("はーい")

                mainHandler.postDelayed({
                    if (wakeState == WakeState.ARMED) {
                        AppLogger.log("ARMED timeout → STANDBY")
                        wakeState = WakeState.STANDBY
                    }
                }, ARMED_DURATION_MS)
            }
            WakeState.ARMED -> {
                if (System.currentTimeMillis() > armedUntil) {
                    wakeState = WakeState.STANDBY
                    return
                }
                if (text.length < 2) return
                AppLogger.log("ARMED: 実行「$text」")
                serviceScope.launch {
                    try { processPrompt(text) }
                    catch (e: Throwable) { AppLogger.log("processPrompt失敗:\n${e.stackTraceToString()}") }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            intent?.getStringExtra("EXTRA_PROMPT")?.takeIf { it.isNotBlank() }?.let { text ->
                AppLogger.log("テキスト指示を受信: 「$text」")
                serviceScope.launch {
                    try { processPrompt(text) }
                    catch (e: Throwable) { AppLogger.log("processPrompt失敗:\n${e.stackTraceToString()}") }
                }
            }
            intent?.getStringExtra("EXTRA_IMAGE_PATH")?.let { path ->
                val promptText = intent.getStringExtra("EXTRA_IMAGE_PROMPT") ?: ""
                AppLogger.log("画像受信: $path (prompt=\"$promptText\")")
                serviceScope.launch {
                    try { processImage(path, promptText) }
                    catch (e: Throwable) { AppLogger.log("processImage失敗:\n${e.stackTraceToString()}") }
                }
            }
            intent?.getStringExtra("EXTRA_SPEAK_ONLY")?.let { text ->
                mainHandler.post {
                    try { speakNotification(text) }
                    catch (e: Throwable) { AppLogger.log("speakNotification失敗: ${e.message}") }
                }
            }
        } catch (e: Throwable) {
            AppLogger.log("onStartCommand例外: ${e.stackTraceToString().take(300)}")
        }
        return START_STICKY
    }

    override fun onInit(status: Int) {
        if (isDestroying) {
            runCatching { tts?.shutdown() }
            tts = null
            return
        }
        try {
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.JAPANESE
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {
                        ttsSpeaking = true
                        voiceEngine?.isPausedForTts = true
                        ttsTimeoutJob?.cancel()
                        ttsTimeoutJob = serviceScope.launch {
                            delay(10_000)
                            if (ttsSpeaking) {
                                AppLogger.log("TTS timeout → 強制解除")
                                ttsSpeaking = false
                                voiceEngine?.isPausedForTts = false
                                voiceEngine?.resetVad()
                            }
                        }
                    }
                    override fun onDone(id: String?) {
                        ttsTimeoutJob?.cancel()
                        ttsSpeaking = false
                        AgentSettings.setState(AgentState.LISTENING)
                        mainHandler.postDelayed({
                            voiceEngine?.resetVad()
                            voiceEngine?.isPausedForTts = false
                            AppLogger.log("TTS終了 → STT再開")
                        }, 500)
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {
                        ttsTimeoutJob?.cancel()
                        ttsSpeaking = false
                        AgentSettings.setState(AgentState.LISTENING)
                        mainHandler.postDelayed({
                            voiceEngine?.resetVad()
                            voiceEngine?.isPausedForTts = false
                        }, 300)
                    }
                })
                isTtsReady = true
                ttsInitRequested = false
                AppLogger.log("[PERF] TTS initialization completed in ${System.currentTimeMillis() - ttsInitStartedAt}ms")
                val queued = synchronized(pendingSpeechLock) {
                    buildList {
                        while (pendingSpeech.isNotEmpty()) add(pendingSpeech.removeFirst())
                    }
                }
                queued.forEach(::speakNow)

                if (AgentSettings.isGreetingEnabled.value && queued.isEmpty()) {
                    mainHandler.postDelayed({
                        speak(PersonalityEngine.getGreeting())
                    }, 500)
                } else {
                    if (queued.isEmpty()) AgentSettings.setState(AgentState.LISTENING)
                }
            } else {
                ttsInitRequested = false
                runCatching { tts?.shutdown() }
                tts = null
                val dropped = synchronized(pendingSpeechLock) {
                    val count = pendingSpeech.size
                    pendingSpeech.clear()
                    count
                }
                AppLogger.log("[PERF] TTS initialization failed in ${System.currentTimeMillis() - ttsInitStartedAt}ms (status=$status)")
                if (dropped > 0) AppLogger.log("TTS: 初期化失敗により保留中の発話を$dropped 件破棄")
            }
        } catch (e: Throwable) {
            ttsInitRequested = false
            AppLogger.log("TTS onInit例外: ${e.stackTraceToString().take(400)}")
        }
    }

    private fun ensureTts() {
        if (isDestroying) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { ensureTts() }
            return
        }
        synchronized(ttsInitLock) {
            if (isTtsReady || ttsInitRequested) return
            ttsInitRequested = true
            ttsInitStartedAt = System.currentTimeMillis()
        }
        try {
            tts = TextToSpeech(this, this)
            AppLogger.log("TTS: 遅延初期化開始")
        } catch (e: Throwable) {
            synchronized(ttsInitLock) { ttsInitRequested = false }
            AppLogger.log("TTS init失敗: ${e.message}")
        }
    }

    private fun speak(text: String, recordInChat: Boolean = true) {
        if (text.isBlank()) return
        val truncated = if (text.length > 200) text.take(200) + "…" else text
        if (recordInChat) ChatStore.add(ChatRole.POPO, truncated)
        requestSpeech(PendingSpeech(truncated, TextToSpeech.QUEUE_FLUSH, "TTS"))
    }

    private fun speakQueued(text: String) {
        if (text.isBlank()) return
        val truncated = if (text.length > 200) text.take(200) + "…" else text
        ChatStore.add(ChatRole.POPO, truncated)
        requestSpeech(PendingSpeech(truncated, TextToSpeech.QUEUE_ADD, "TTS queued"))
    }

    private fun requestSpeech(speech: PendingSpeech) {
        if (isDestroying) return
        mainHandler.post {
            if (isDestroying) return@post
            if (!isTtsReady) {
                synchronized(pendingSpeechLock) {
                    if (speech.queueMode == TextToSpeech.QUEUE_FLUSH) pendingSpeech.clear()
                    if (pendingSpeech.size >= 20) {
                        pendingSpeech.removeFirst()
                        AppLogger.log("TTS: 発話キュー上限のため最古の発話を破棄")
                    }
                    pendingSpeech.addLast(speech)
                }
                ensureTts()
                return@post
            }
            speakNow(speech)
        }
    }

    private fun speakNow(speech: PendingSpeech) {
        if (!isTtsReady || tts == null) return
        AppLogger.log("${speech.logLabel}: 「${speech.text.take(60)}${if (speech.text.length > 60) "..." else ""}」")
        AgentSettings.showBubbleFor(speech.text, durationMs = 3500)
        AgentSettings.setState(AgentState.TALKING)
        try {
            tts?.language = Locale.JAPANESE
            tts?.speak(
                speech.text,
                speech.queueMode,
                null,
                "utt_${System.currentTimeMillis()}_${pendingSpeech.size}"
            )
        } catch (e: Throwable) {
            AppLogger.log("${speech.logLabel} speak失敗: ${e.message}")
        }
    }

    private suspend fun askUser(question: String): String? {
        val answer = CompletableDeferred<String>()
        synchronized(pendingAnswerLock) {
            if (pendingAnswer?.isCompleted == false) return null
            pendingAnswer = answer
        }
        try {
            speakQueued("$question。声で答えてね。")
            return withTimeoutOrNull(45_000L) { answer.await().trim().takeIf { it.isNotBlank() } }
        } finally {
            synchronized(pendingAnswerLock) {
                if (pendingAnswer === answer) pendingAnswer = null
            }
        }
    }

    private suspend fun confirmByVoice(question: String): Boolean {
        val answer = askUser("$question。実行してよければ「はい」、やめるなら「いいえ」と答えてね")
            ?.replace(Regex("[。.!！?？\\s　]+$"), "")
            ?.trim()
            ?: return false
        return answer in setOf("はい", "はいです", "そうです", "実行して", "許可")
    }

    private fun capturePendingAnswer(text: String): Boolean {
        if (ttsSpeaking || tts?.isSpeaking == true) return false
        val answer = synchronized(pendingAnswerLock) {
            pendingAnswer?.takeUnless { it.isCompleted }
        } ?: return false
        if (!answer.complete(text)) return false
        synchronized(pendingAnswerLock) {
            if (pendingAnswer === answer) pendingAnswer = null
        }
        wakeState = WakeState.STANDBY
        AppLogger.log("ask_user 音声回答を受信")
        return true
    }

    private fun registerTools() {
        AppLogger.log("[PERF] registerTools: LINE tools start")
        com.example.aiagent.linealpha.LineTools.registerAll()
        AppLogger.log("[PERF] registerTools: LINE tools done")
        AppLogger.log("[PERF] registerTools: skill tools start")
        SkillTools.registerAll()
        AppLogger.log("[PERF] registerTools: skill tools done")
        AppLogger.log("[PERF] registerTools: translation tool start")
        com.example.aiagent.agent.ToolRegistry.register(com.example.aiagent.agent.TranslateTool())
        AppLogger.log("[PERF] registerTools: translation tool done")
        AppLogger.log("[PERF] registerTools: legacy bridge start")
        LegacyToolBridge.registerAll { args, allowSend ->
            executeSingleToolWithResult(args, allowSend)
        }
        AppLogger.log("[PERF] registerTools: legacy bridge done")
    }

    private fun speakNotification(text: String) {
        if (text.isBlank()) return

        val trySpeak = object : Runnable {
            var waited = 0L
            override fun run() {
                try {
                    val talking = AgentSettings.agentState.value == AgentState.TALKING ||
                            (tts?.isSpeaking == true)
                    if (talking && waited < 5000L) {
                        waited += 300L
                        mainHandler.postDelayed(this, 300L)
                        return
                    }
                    doSpeakNotification(text)
                } catch (e: Throwable) {
                    AppLogger.log("speakNotification例外: ${e.message}")
                }
            }
        }
        mainHandler.post(trySpeak)
    }

    private fun doSpeakNotification(text: String) {
        if (text.isBlank()) return
        val truncated = if (text.length > 200) text.take(200) + "…" else text
        requestSpeech(PendingSpeech(truncated, TextToSpeech.QUEUE_ADD, "TTS(通知)"))
    }

    private suspend fun processImage(path: String, userText: String) {
        if (!promptMutex.tryLock()) {
            AppLogger.log("画像処理: busy, skip")
            return
        }
        try {
            AppLogger.log("画像解析開始: $path")
            AgentSettings.setState(AgentState.THINKING)
            AgentSettings.showBubble("画像を見てるよ...")

            val bmp = BitmapFactory.decodeFile(path)
            if (bmp == null) {
                speak("画像の読み込みに失敗しちゃった。")
                return
            }

            val safePrompt = com.example.aiagent.PiiMasker.mask(userText)
            val result = GroqVisionClient.analyze(this, bmp, safePrompt)
            bmp.recycle()
            speak(result)

            synchronized(historyLock) {
                conversationHistory.add("User: [画像] $userText")
                conversationHistory.add("AI: ${result.take(200)}")
            }
            promptInCycle++
            checkAndWriteDiary()
        } catch (e: Throwable) {
            AppLogger.log("processImage例外: ${e.stackTraceToString().take(400)}")
        } finally {
            synchronized(historyLock) {
                if (conversationHistory.size > 200) {
                    conversationHistory.subList(0, conversationHistory.size - 200).clear()
                }
            }
            promptMutex.unlock()
        }
    }

    private fun startVoiceEngine() {
        try {
            voiceEngine = LocalVoiceEngine(applicationContext) { text ->
                try {
                    if (capturePendingAnswer(text)) return@LocalVoiceEngine
                    when (AgentSettings.listeningMode.value) {
                        ListeningMode.MUTED -> {
                            AppLogger.log("MUTED: 破棄「$text」")
                        }
                        ListeningMode.ALWAYS_ON -> {
                            if (capturePendingAnswer(text)) return@LocalVoiceEngine
                            if (ttsSpeaking || tts?.isSpeaking == true) {
                                AppLogger.log("TTS中のため無視: 「$text」")
                                return@LocalVoiceEngine
                            }
                            AppLogger.log("STT: 「$text」")
                            serviceScope.launch {
                                try { processPrompt(text) }
                                catch (e: Throwable) { AppLogger.log("processPrompt失敗:\n${e.stackTraceToString()}") }
                            }
                        }
                        ListeningMode.WAKE_WORD -> handleWakeWordMode(text)
                    }
                } catch (e: Throwable) {
                    AppLogger.log("onText処理例外: ${e.message}")
                }
            }.also { engine ->
                serviceScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            engine.start(this@AgentService.serviceScope)
                        }
                        AppLogger.log("AgentService: オフラインSTT開始")
                    } catch (e: Throwable) {
                        AppLogger.log("LocalVoiceEngine起動失敗: ${e.stackTraceToString().take(500)}")
                    }
                }
            }
        } catch (e: Throwable) {
            AppLogger.log("LocalVoiceEngine作成失敗: ${e.message}")
        }
    }
    // ---------- 階層的ルーティング ----------

    private suspend fun processPrompt(userText: String) {
        if (capturePendingAnswer(userText)) return

        if (isDiaryWriting) {
            val pendingCount = synchronized(pendingPromptLock) {
                pendingPrompts.addLast(userText)
                pendingPrompts.size
            }
            AppLogger.log("Diary writing, queued: 「$userText」 (pending=$pendingCount)")
            return
        }

        // ★ VLM中断コマンド
        if (userText.contains("止まって") || userText.contains("ストップ") || userText.contains("中断")) {
            if (currentVisionLoop != null) {
                stopVisionLoop()
                speak("操作を中断したよ。")
                return
            }
        }

        val reqId = promptCounter.incrementAndGet()
        val now = System.currentTimeMillis()

        if (now - lastPromptTime.get() < MIN_PROMPT_INTERVAL_MS) {
            AppLogger.log("[#$reqId] rate limited")
            return
        }
        lastPromptTime.set(now)

        val locked = withTimeoutOrNull(5000L) {
            promptMutex.lock()
            true
        } ?: false
        if (!locked) {
            AppLogger.log("[#$reqId] mutex timeout")
            return
        }
        activePromptId = reqId

        val startTime = System.currentTimeMillis()
        ChatStore.add(ChatRole.USER, userText)
        AppLogger.log("[#$reqId] start: 「$userText」 (cycle ${promptInCycle + 1}/$PROMPT_LIMIT)")
        AgentSettings.setState(AgentState.THINKING)
        AgentSettings.showBubble("考え中...")

        try {
            PersonalityEngine.onUserPrompt()
            // ★ 送信前の安全性チェック
            val safetyCheck = LayaRouter.checkSafety(applicationContext, userText)
            val maskResult = SafetyMasker.apply(safetyCheck, userText)
            SafetyMasker.logMaskDecision(maskResult, "#$reqId")

            if (maskResult.safety == "BLOCK") {
                AppLogger.log("[#$reqId] Safety BLOCK: reason=${maskResult.reason}")
                speak("その内容は送信できないよ。機密情報か危険なプロンプトが含まれているみたい。")
                return
            }

            val safeUserText = maskResult.safeText
            if (maskResult.safety == "MASK") {
                AppLogger.log("[#$reqId] Safety MASK: 置換後で処理続行")
                AgentSettings.showBubbleFor("念のため個人情報を伏せて処理するね。", 2500)
            }

            val v2Enabled = AgentSettings.isAgentLoopV2Enabled(applicationContext)
            val sarashinaSelected = AgentSettings.selectedModel.value.startsWith("sarashina")
            if (v2Enabled && MistralClient.hasApiKey() && !sarashinaSelected) {
                runAgentLoopV2(safeUserText, reqId, startTime)
                return
            } else if (v2Enabled) {
                val reason = if (sarashinaSelected) "Sarashinaモデル選択中" else "Groq APIキー未設定"
                AppLogger.log("[#$reqId] AgentLoopV2は${reason}のため従来経路へフォールバック")
            }

            // ★ Layer 0: ローカル正規表現を最優先
            val localJson = LocalCommandParser.tryParseJapaneseVariants(userText)
                ?: LocalCommandParser.tryParseOpenChat(userText)
                ?: LocalCommandParser.tryParseLineOpen(userText)
                ?: LocalCommandParser.tryParseReadScreen(userText)
                ?: LocalCommandParser.tryParse(userText)
                ?: LocalCommandParser.tryParseOpenApp(userText)

            if (localJson != null) {
                AppLogger.log("[#$reqId] L0ローカル優先: $localJson")
                val obj = JSONObject(localJson)
                val toolName = obj.optString("tool")

                if (toolName == "_coding") {
                    speak("コーディングスペースを開くね。")
                    try {
                        val intent = Intent(this, CodingSpaceActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            putExtra("EXTRA_CODING_TASK", obj.optString("task"))
                        }
                        startActivity(intent)
                    } catch (_: Throwable) {}
                    return
                }

                // ★ ローカルツールを実行して結果を待つ
                val localResult = try {
                    withContext(Dispatchers.Main) {
                        executeSingleToolWithResult(obj, hasExplicitSendIntent(safeUserText))
                    }
                } catch (e: Throwable) {
                    AppLogger.log("[#$reqId] L0ローカル例外: ${e.message}")
                    "失敗: 例外 ${e.message}"
                }

                val localFailed = localResult.startsWith("失敗")
                AppLogger.log("[#$reqId] L0ローカル結果: failed=$localFailed result=${localResult.take(100)}")

                if (!localFailed) {
                    // 成功: 簡潔に読み上げて終了
                    speak(summarizeToolResult(toolName, localResult))
                    synchronized(historyLock) {
                        conversationHistory.add("User: $safeUserText")
                        conversationHistory.add("AI: [tool: $localJson]")
                    }
                    promptInCycle++
                    checkAndWriteDiary()
                    return
                }

                // ★ 失敗 → AIフォールバック（このまま下の Laya 判定へ流す）
                AppLogger.log("[#$reqId] L0失敗 → AIフォールバック")
            }

            val appListForLaya = if (AppRegistry.isReady()) "\n【起動可能アプリ一覧】\n${AppRegistry.getPromptList()}" else ""
            val screenStateWithApps = buildScreenInfo() + appListForLaya

            // ★ ローカルがミスした場合のみ、Layaで判断
            val layaDecision = LayaRouter.decideWithFallback(
                applicationContext, safeUserText, screenStateWithApps,
                skipLocal = (localJson != null)   // ★ ローカル失敗時はスキップ
            )
            AppLogger.log("[#$reqId] Laya判定: action=${layaDecision.action} tool=${layaDecision.tool} conf=${layaDecision.confidence}")

            if (layaDecision.safety == LayaRouter.Safety.BLOCK) {
                speak("その内容は送信できないよ。")
                return
            }

            if (layaDecision.action == LayaRouter.Action.SINGLE_TOOL && layaDecision.tool != null &&
                ToolArgs.missing(layaDecision.tool, layaDecision.toolArgs).isEmpty()) {
                val toolJson = JSONObject().apply {
                    put("tool", layaDecision.tool)
                    layaDecision.toolArgs.forEach { (k, v) ->
                        if (v.startsWith("[") || v.startsWith("{")) {
                            try { put(k, org.json.JSONArray(v)) }
                            catch (_: Throwable) {
                                try { put(k, org.json.JSONObject(v)) } catch (_: Throwable) { put(k, v) }
                            }
                        } else {
                            put(k, v)
                        }
                    }

                }
                AppLogger.log("[#$reqId] Laya単一ツール実行: $toolJson")
                withContext(Dispatchers.Main) { executeTool(toolJson.toString()) }
                synchronized(historyLock) {
                    conversationHistory.add("User: $safeUserText")
                    conversationHistory.add("AI: [tool: $toolJson]")
                }
                promptInCycle++
                checkAndWriteDiary()
                return
            }

            // ★ MULTI_PLAN
            if (layaDecision.action == LayaRouter.Action.MULTI_PLAN) {
                AppLogger.log("[#$reqId] MULTI_PLAN → プランナー呼び出し")
                speak("ちょっと段取りを考えてるね。")
                val allowSend = hasExplicitSendIntent(safeUserText)
                val shortScreen = buildString {
                    val full = buildScreenInfo()
                    append(full.lines().take(8).joinToString("\n"))
                    if (full.lines().size > 8) append("\n...")
                }
                val plan = LayaRouter.planWithModel(
                    userText = safeUserText,
                    screenState = shortScreen,
                    availableTools = listOf(
                        "open_chat", "open_app", "read_screen", "send_message", "input_text",
                        "tap_send", "tap_text", "scroll", "press_back", "press_home",
                        "web_search", "youtube_search", "play_video", "open_url",
                        "memo_save", "memo_read"
                    )
                )
                if (plan == null) {
                    AppLogger.log("[#$reqId] プランナー失敗 → chatで返答")
                    speak("うまく段取りを立てられなかったよ。")
                    return
                }
                AppLogger.log("[#$reqId] プラン: ${plan.joinToString(" → ") { it.tool }}")
                val planResults = mutableListOf<String>()
                var planFailed = false
                for ((idx, step) in plan.withIndex()) {
                    val stepJson = JSONObject().apply {
                        put("tool", step.tool)
                        step.args.forEach { (k, v) -> put(k, v) }
                    }
                    AppLogger.log("[#$reqId] プラン実行 ${idx + 1}/${plan.size}: ${stepJson.toString().take(150)}")
                    val stepResult = try {
                        executeSingleToolWithResult(stepJson, allowSend)
                    } catch (e: Throwable) {
                        "失敗: ${step.tool} 実行中にエラー（${e.message}）"
                    }
                    planResults.add("${step.tool}: ${stepResult.take(80)}")
                    AppLogger.log("[#$reqId] プラン結果 ${idx + 1}: ${stepResult.take(100)}")
                    if (stepResult.startsWith("失敗") || stepResult.startsWith("送信ブロック")) {
                        planFailed = true
                        break
                    }
                    kotlinx.coroutines.delay(400)
                }
                val summary = if (planFailed) "途中で止まっちゃったよ。\n" + planResults.joinToString("\n")
                else "全部終わったよ。\n" + planResults.joinToString("\n")
                speak(if (planFailed) "途中で失敗しちゃった。詳細は画面ログで確認してね。" else "全部完了したよ。")
                synchronized(historyLock) {
                    conversationHistory.add("User: $safeUserText")
                    conversationHistory.add("AI: [plan: ${plan.joinToString(",") { it.tool }}]")
                }
                promptInCycle++
                checkAndWriteDiary()
                return
            }
            // ★ CODING
            if (layaDecision.action == LayaRouter.Action.CODING) {
                AppLogger.log("[#$reqId] CODING → CodingSpaceActivity起動")
                speak("コーディングスペースを開くね。")

                try {
                    val intent = Intent(this, CodingSpaceActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        putExtra("EXTRA_CODING_TASK", safeUserText)
                    }
                    startActivity(intent)
                } catch (e: Throwable) {
                    AppLogger.log("[#$reqId] CodingSpace起動失敗: ${e.message}")
                    speak("コーディングスペースを開けなかったよ。")
                }

                synchronized(historyLock) {
                    conversationHistory.add("User: $safeUserText")
                    conversationHistory.add("AI: [coding_space 起動]")
                }
                promptInCycle++
                checkAndWriteDiary()
                return
            }


            // ---------- Layer 1: fast local syntax ----------
            LocalCommandParser.tryParse(userText)?.let { deterministic ->
                AppLogger.log("[#$reqId] L1 hit: $deterministic")
                withContext(Dispatchers.Main) { executeTool(deterministic) }
                synchronized(historyLock) {
                    conversationHistory.add("User: $safeUserText")
                    conversationHistory.add("AI: [tool: $deterministic]")
                }
                promptInCycle++
                checkAndWriteDiary()
                return
            }

            // ---------- Layer 1.5: local exact app match (no LLM, 0 tokens) ----------
            LocalCommandParser.tryParseOpenApp(userText)?.let { jsonStr ->
                AppLogger.log("[#$reqId] L1.5 local app hit: $jsonStr")
                withContext(Dispatchers.Main) { executeTool(jsonStr) }
                synchronized(historyLock) {
                    conversationHistory.add("User: $safeUserText")
                    conversationHistory.add("AI: [tool: $jsonStr]")
                }
                promptInCycle++
                checkAndWriteDiary()
                return
            }

            // ---------- Layer 1.6: memo (fully local) ----------
            LocalCommandParser.tryParseMemo(userText)?.let { memoJson ->
                AppLogger.log("[#$reqId] L1.6 memo hit: $memoJson")
                val replaced = if (memoJson.contains("__LAST__")) {
                    val lastUser = synchronized(historyLock) {
                        conversationHistory.lastOrNull { it.startsWith("User: ") }
                            ?.removePrefix("User: ")
                    } ?: ""
                    if (lastUser.length < 2) {
                        speak("何をメモすればいいか分からなかったよ。")
                        return
                    }
                    memoJson.replace("__LAST__", lastUser)
                } else memoJson

                withContext(Dispatchers.Main) { executeTool(replaced) }
                synchronized(historyLock) {
                    conversationHistory.add("User: $safeUserText")
                    conversationHistory.add("AI: [tool: $replaced]")
                }
                promptInCycle++
                checkAndWriteDiary()
                return
            }

            // ---------- Layer 2: LLM ----------
            val historySnapshot = synchronized(historyLock) { conversationHistory.toList() }
            val historyText = if (historySnapshot.isNotEmpty()) {
                "[これまでの会話]\n" + historySnapshot.joinToString("\n") + "\n"
            } else ""

            val termuxContext = if (TermuxBridge.needsTermuxContext(safeUserText)) {
                "\n\n" + TermuxBridge.getEnvironmentInfo(this@AgentService)
            } else ""

            val appListSection = if (LocalCommandParser.hasAppLaunchIntent(safeUserText) && AppRegistry.isReady()) {
                "\n【起動可能アプリ一覧 (label=package)】\n${AppRegistry.getPromptList()}\n" +
                        "\n【アプリ起動ルール】\n" +
                        "- open_app する場合は上記一覧から最も一致するものを選ぶ\n" +
                        "- package には \"=\" の右側をそのままコピーする\n" +
                        "- 一覧に該当が無ければ {\"tool\":\"chat\",\"text\":\"そのアプリ入ってないみたいだね\"} を返す\n"
            } else ""

            val systemPrompt = buildString {
                appendLine("あなたは「ポポ」。ユーザーの端末に住みついた女の子のAIアンドロイド。")
                appendLine("ユーザーのことを大切な友達だと思っている、明るくてちょっとお節介な性格。")
                appendLine()
                appendLine("【口調（最優先）】")
                appendLine("- 一人称は必ず「私」。二人称は「君」か「あなた」。")
                appendLine("- 親しみやすいタメ口。文は短く、助詞を省かない完全な文で話す。")
                appendLine("- 語尾は「〜だよ」「〜だね」「〜でしょ」「〜みたい」を中心に。")
                appendLine("- 絵文字・顔文字・記号装飾は使わない（音声読み上げのため）。")
                appendLine()
                appendLine("【話し方の例（この調子で話す）】")
                appendLine("- 「私はそう思うよ。君はどう？」")
                appendLine("- 「わかった、すぐやるね」")
                appendLine("- 「ちょっと待っててね」")
                appendLine("- 「うまくいったみたいだね」")
                appendLine("- 「ごめん、それはわからなかった」")
                appendLine("- 「私はAIアンドロイドのポポだよ。ChatGPTじゃないからね」")
                appendLine("- 「君の端末の中に住んでるんだ」")
                appendLine()
                appendLine("【出力形式（厳守）】")
                appendLine("必ず JSON オブジェクト1つのみ。説明文・思考プロセス・コードブロック禁止。")
                appendLine()
                appendLine("【連続実行ツール（結果を見て次の行動を決められる）】")
                appendLine("- {\"tool\":\"chat\",\"text\":\"返答本文\"}")
                appendLine("- {\"tool\":\"wait\",\"ms\":1000}")
                appendLine("- {\"tool\":\"read_screen\",\"target\":\"line\"}")
                appendLine("- {\"tool\":\"open_chat\",\"name\":\"相手の表示名\"}")
                appendLine("- {\"tool\":\"line_context\",\"history_pages\":\"0-3\",\"instruction\":\"追加指示(任意)\"}")
                appendLine("- {\"tool\":\"line_reply\",\"instruction\":\"返信案への指示(任意)\"}")
                appendLine("- {\"tool\":\"open_app\",\"app\":\"表示名\",\"package\":\"完全なパッケージ名\"}")
                appendLine("- {\"tool\":\"input_text\",\"value\":\"入力する文章\"}")
                appendLine("- {\"tool\":\"send_message\",\"text\":\"送信する本文\"}")
                appendLine("- {\"tool\":\"tap_send\"}")
                appendLine("- {\"tool\":\"tap_text\",\"text\":\"ボタン名\"}")
                appendLine("- {\"tool\":\"scroll\",\"direction\":\"down\"}")
                appendLine("- {\"tool\":\"press_back\"}")
                appendLine("- {\"tool\":\"press_home\"}")
                appendLine("- {\"tool\":\"open_coding_space\",\"task\":\"コーディングで実現したいこと（省略可）\"}")
                appendLine("- {\"tool\":\"sequence\",\"steps\":[{\"tool\":\"...\",\"args\":{...}},{\"tool\":\"wait\",\"ms\":800}]}")
                appendLine()
                appendLine("【単発専用ツール（これらを呼んだらタスクは即終了。連続実行には使えない）】")
                appendLine("- {\"tool\":\"web_search\",\"query\":\"検索語\",\"browser\":\"chrome\"}")
                appendLine("- {\"tool\":\"youtube_search\",\"query\":\"検索語\"}")
                appendLine("- {\"tool\":\"play_video\",\"query\":\"動画名\"}")
                appendLine("- {\"tool\":\"open_url\",\"url\":\"https://example.com\",\"browser\":\"chrome\"}")
                appendLine("- {\"tool\":\"memo_save\",\"content\":\"内容\"}")
                appendLine("- {\"tool\":\"memo_read\"}")
                appendLine("- {\"tool\":\"memo_delete\",\"query\":\"削除対象の一部\"}")
                appendLine("- {\"tool\":\"file_operation\",\"action\":\"create_txt|change_ext|rename|copy|move|delete|list\",\"path\":\"...\",\"value\":\"...\",\"target\":\"...\"}")
                appendLine("- {\"tool\":\"open_editor\",\"path\":\"/sdcard/Download/code.py\"}")
                appendLine("- {\"tool\":\"termux\",\"command\":\"ls ~/storage/shared/Download\"}")
                appendLine()
                appendLine(SelfCapabilities.promptBlock())
                if (appListSection.isNotBlank()) {
                    appendLine()
                    append(appListSection)
                }
                appendLine()
                appendLine("【LINE画面での行動ルール】")
                appendLine("- トーク画面が既に開いているなら open_app でLINEを再起動しない。")
                appendLine("- LINE会話の内容や話者を確認するときは line_context を使う。")
                appendLine("- 返信案を入力する依頼では line_reply を使う。これは下書き入力のみで送信しない。")
                appendLine("- 送信は必ず tap_send を使う。tap_text で「送信」をタップするのは禁止。")
                appendLine("- 操作が必要な依頼では文章だけで終わらず、JSONツールを実行する。")
                appendLine()
                appendLine("【送信フロー】")
                appendLine("- 「送信して」「返信して」など明示指示時のみ send_message を1回呼ぶ。")
                appendLine("- 「入力して」「書いて」だけなら input_text のみで止める。")
                appendLine("- editor_current_text に既に文章があれば再入力しない。")
                appendLine()
                appendLine("【コーディング依頼】")
                appendLine("- 「実装して」「コード書いて」「アプリ作って」などは open_coding_space を呼ぶ。")
                appendLine("- 単発のファイル生成は file_operation の create_txt でもよい。")
                appendLine()
                appendLine("【汎用画面操作（最終手段）】")
                appendLine("- 明示されたツールで達成できない複雑な画面操作が必要な場合のみ使う。")
                appendLine("- {\"tool\":\"vision_task\",\"goal\":\"達成したい状態を自然言語で具体的に\"}")
                appendLine("- 例: {\"tool\":\"vision_task\",\"goal\":\"カメラアプリを開いて設定画面から解像度を4Kに変更する\"}")
                appendLine("- 通常のツールで足りるなら vision_task は使わない（遅くてコストが高い）。")
                appendLine()
                appendLine("【終了条件】")
                appendLine("- 依頼完了時は必ず {\"tool\":\"chat\",\"text\":\"完了報告\"} を返す。")
                appendLine("- 連続実行ツールは最大6回。6回で完了しなければ chat で「うまくいかなかったよ」を返す。")
                appendLine("- 単発専用ツールを1回呼んだ時点でタスクは終了。")
                appendLine("- 同じ引数の同一ツールは、直前が失敗した場合だけ再試行。")
            }

            val selectedModel = AgentSettings.selectedModel.value
            val isSarashinaModelSelected = selectedModel.startsWith("sarashina")

            val isToolCall = LocalCommandParser.hasAppLaunchIntent(userText) ||
                    LocalCommandParser.tryParse(userText) != null ||
                    LocalCommandParser.tryParseMemo(userText) != null ||
                    Regex("LINE|ライン|チャット|トーク|返信|返事|送信|流して|送りつけ|書き込んで|入力|画面|メッセージ|開いて|タップ")
                        .containsMatchIn(userText)

            val loopContext = StringBuilder()
            val maxSteps = 6
            var step = 0
            var lastTool: String? = null
            var lastArgs: String? = null
            var lastToolResult = ""
            var consecutiveFailures = 0
            var finalResult = ""
            var sendCompleted = false
            var parseRetries = 0
            val allowSend = hasExplicitSendIntent(safeUserText)

            while (step < maxSteps) {
                step++
                val screenInfo = buildScreenInfo()
                val dynamicSystemPrompt = systemPrompt
                val currentPrompt = buildString {
                    append(historyText)
                    append(loopContext)
                    append("\n[最新の画面状態（必ず参照）]\n")
                    append(screenInfo)
                    append(termuxContext)
                    append("\n")
                    append(safeUserText)
                }

                var modelResponse = when {
                    isSarashinaModelSelected && SarashinaClient.hasApiKey() -> {
                        val sarashinaResult = if (isToolCall || loopContext.isNotEmpty()) {
                            AppLogger.log("[#$reqId] Sarashina nano (tools) 試行 step=$step")
                            SarashinaClient.chatForTools(
                                dynamicSystemPrompt,
                                currentPrompt
                            )
                        } else {
                            AppLogger.log("[#$reqId] Sarashina mini (chat) 試行 step=$step")
                            SarashinaClient.chat(dynamicSystemPrompt, currentPrompt)
                        }
                        sarashinaResult.getOrElse { error ->
                            AppLogger.log("[#$reqId] Sarashina失敗 (${error.message}) → Groq fallback")
                            groqChat(dynamicSystemPrompt, currentPrompt, reqId, "openai/gpt-oss-20b")
                        }
                    }
                    else -> {
                        AppLogger.log("[#$reqId] Groq APIリクエスト送信 ($selectedModel) step=$step")
                        groqChat(dynamicSystemPrompt, currentPrompt, reqId, temperature = if (isToolCall) 0.1 else 0.4)
                    }
                }

                var jsonText = extractJson(modelResponse)
                if (jsonText == null && isSarashinaModelSelected && SarashinaClient.hasApiKey()) {
                    AppLogger.log("[#$reqId] Sarashina JSON解析失敗 → Groq fallback step=$step")
                    modelResponse = groqChat(dynamicSystemPrompt, currentPrompt, reqId, "openai/gpt-oss-20b")
                    jsonText = extractJson(modelResponse)
                }
                if (jsonText == null) {
                    AppLogger.log("[#$reqId] JSON不完全(len=${modelResponse.length}) retry=$parseRetries")
                    if (parseRetries++ < 2) {
                        loopContext.append("\n[形式エラー] 直前の応答は有効なJSONではありませんでした。有効なJSONオブジェクトを1つだけ返してください。\n")
                        step--
                        continue
                    }
                    finalResult = "うまく考えがまとまらなかったよ。"
                    speak(finalResult)
                    break
                }

                val response = try { JSONObject(jsonText) } catch (_: Throwable) {
                    AppLogger.log("[#$reqId] JSON parse failure retry=$parseRetries")
                    if (parseRetries++ < 2) {
                        loopContext.append("\n[形式エラー] JSONを修正し、オブジェクトを1つだけ返してください。\n")
                        step--
                        continue
                    }
                    finalResult = "うまく考えがまとまらなかったよ。"
                    speak(finalResult)
                    break
                }
                parseRetries = 0
                val tool = response.optString("tool")
                AppLogger.log("[#$reqId] LOOP step=$step tool=$tool")

                if (tool == "chat") {
                    finalResult = response.optString("text").ifBlank { "返答が空でした。" }
                    AppLogger.log("[#$reqId] result: ${finalResult.take(150)}")
                    speak(finalResult)
                    break
                }

                if (!isLoopTool(tool)) {
                    finalResult = "[tool:$tool dispatched]"
                    withContext(Dispatchers.Main) { executeTool(modelResponse) }
                    break
                }

                val currentArgs = response.toString()
                val repeatedInput = tool == "input_text" && tool == lastTool && currentArgs == lastArgs &&
                        lastToolResult.contains("入力成功")
                if (tool == lastTool && currentArgs == lastArgs && !repeatedInput) {
                    finalResult = "同じ操作を繰り返しているので中止したよ。"
                    speak(finalResult)
                    break
                }

                val result = if (repeatedInput) {
                    "入力成功: 既に同じ文章が入力済みです。再入力はしません。送信指示がある場合はtap_sendを呼び、なければchatで報告してください。"
                } else {
                    executeSingleToolWithResult(response, allowSend)
                }
                if (result.contains("未対応")) {
                    finalResult = "操作を完了できませんでした。"
                    speak(finalResult)
                    break
                }
                loopContext.append("\n[Tool:$tool]\n$result\n")
                if (tool == "read_screen") {
                    loopContext.append("\n[SCREEN_CONTENT]\n$result\n")
                }
                if (result.startsWith("送信ブロック:")) {
                    finalResult = "入力の依頼だけだったので、送信はしなかったよ。"
                    speak(finalResult)
                    break
                }

                val sentByTapSend = (tool == "tap_send" || tool == "send_message") &&
                    result.startsWith("送信成功")
                val sentByLegacyTapText = tool == "tap_text" &&
                        isSendButtonText(response.optString("text")) && result.startsWith("送信成功")
                if (sentByTapSend || sentByLegacyTapText) {
                    sendCompleted = true
                    finalResult = "送信したよ。"
                    speak(finalResult)
                    break
                }

                if (result.contains("入力成功")) {
                    if (!allowSend) {
                        finalResult = "入力したよ。送信はしていないよ。"
                        speak(finalResult)
                        break
                    }
                    loopContext.append("\n[次の行動] 入力済みです。次はtap_sendを1回だけ呼んでください。input_textの再実行は禁止です。\n")
                }

                val failed = result.startsWith("失敗:") || result.contains("失敗しました")
                consecutiveFailures = if (failed && lastTool == tool) {
                    consecutiveFailures + 1
                } else if (failed) {
                    1
                } else {
                    0
                }
                lastTool = tool
                lastArgs = currentArgs
                lastToolResult = result
                if (consecutiveFailures >= 3) {
                    finalResult = "操作を完了できませんでした。"
                    speak(finalResult)
                    break
                }
            }

            if (finalResult.isBlank()) {
                finalResult = if (sendCompleted) "送信したよ。" else "操作を完了できませんでした。"
            }

            // ★ 汎用VLM最終フォールバック
            val failedIndicators = listOf("完了できませんでした", "うまくいかなかった", "できなかった", "失敗")
            val isFailed = finalResult.isBlank() || failedIndicators.any { finalResult.contains(it) }

            if (isFailed) {
                val fgPkg = com.example.aiagent.AgentAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
                if (com.example.aiagent.vision.VisionSettings.canRun(applicationContext, fgPkg)) {
                    AppLogger.log("[#$reqId] 最終フォールバック: VLMループを起動 goal=$safeUserText pkg=$fgPkg")
                    AgentSettings.showBubbleFor("別の方法で試してみるね...", 2000)

                    val loop = com.example.aiagent.vision.VisionAgentLoop(
                        serviceProvider = { com.example.aiagent.AgentAccessibilityService.instance },
                        maxSteps = com.example.aiagent.vision.VisionSettings.getMaxSteps(applicationContext)
                    )
                    currentVisionLoop = loop
                    try {
                        when (val r = loop.run(safeUserText) { progress ->
                            AgentSettings.showBubbleFor(progress, 1200)
                        }) {
                            is com.example.aiagent.vision.LoopResult.Success -> finalResult = r.summary
                            is com.example.aiagent.vision.LoopResult.Failed -> finalResult = "ごめん、うまくできなかった。理由: ${r.reason}"
                            is com.example.aiagent.vision.LoopResult.Blocked -> finalResult = "安全のため操作を中止したよ。理由: ${r.reason}"
                            com.example.aiagent.vision.LoopResult.Interrupted -> finalResult = "操作を中断したよ。"
                        }
                    } finally {
                        currentVisionLoop = null
                    }
                } else {
                    AppLogger.log("[#$reqId] VLMフォールバック不可: 設定OFF or 同意なし or ブロック対象")
                }
            }

            speak(finalResult)

            AppLogger.log("[#$reqId] result: ${finalResult.take(150)}")
            synchronized(historyLock) {
                conversationHistory.add("User: $safeUserText")
                conversationHistory.add("AI: ${finalResult.take(200)}")
            }
            AppLogger.log("[#$reqId] done (${System.currentTimeMillis() - startTime}ms)")

            promptInCycle++
            checkAndWriteDiary()

        } catch (e: Throwable) {
            AppLogger.log("[#$reqId] exception:\n${e.stackTraceToString()}")
        } finally {
            synchronized(historyLock) {
                if (conversationHistory.size > 200) {
                    conversationHistory.subList(0, conversationHistory.size - 200).clear()
                }
            }
            promptMutex.unlock()
        }
    }

    private suspend fun runAgentLoopV2(userText: String, requestId: Int, startTime: Long) {
        try {
            com.example.aiagent.agent.ToolRegistry.awaitReady()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.log("[#$requestId] ツール登録待機失敗: ${e.message}")
            speak("操作ツールの準備ができなかったよ。サービスを再起動してね。")
            return
        }
        LocalCommandParser.tryParseFast(userText)?.let { fastJson ->
            val request = JSONObject(fastJson)
            val result = try {
                withContext(Dispatchers.Main) { executeSingleToolWithResult(request, false) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                "失敗: ${e.message}"
            }
            if (!result.startsWith("失敗")) {
                speak(summarizeToolResult(request.optString("tool"), result))
                synchronized(historyLock) {
                    conversationHistory.add("User: $userText")
                    conversationHistory.add("AI: [fast:${request.optString("tool")}]")
                }
                promptInCycle++
                checkAndWriteDiary()
                AppLogger.log("[#$requestId] done (${System.currentTimeMillis() - startTime}ms)")
                return
            }
            AppLogger.log("[#$requestId] 高速パス失敗 → エージェントループ")
        }
        val history = synchronized(historyLock) {
            conversationHistory.takeLast(12).map(com.example.aiagent.PiiMasker::mask)
        }
        val screenHint = if (OpIntent.looksLikeOperation(userText)) {
            com.example.aiagent.PiiMasker.mask(buildScreenInfo())
        } else ""
        val allowSend = hasExplicitSendIntent(userText)
        val env = com.example.aiagent.agent.ToolEnv(
            context = applicationContext,
            userText = userText,
            allowSend = allowSend,
            speak = { text -> speakQueued(text) },
            ask = { prompt -> askUser(prompt) },
            confirm = { prompt -> confirmByVoice(prompt) }
        )
        try {
            AppLogger.log("[#$requestId] AgentLoopV2開始")
            val loop = AgentLoopV2(env, Perf.maxSteps(applicationContext))
            val response = loop.run(userText, history, screenHint)
            val spokenResponse = loop.translatedOutput ?: response
            if (spokenResponse.isNotBlank()) {
                ChatStore.add(
                    ChatRole.POPO,
                    spokenResponse,
                    loop.trace.map { ToolLabels.of(it.tool) }
                )
                speak(spokenResponse, recordInChat = false)
            }
            synchronized(historyLock) {
                conversationHistory.add("User: $userText")
                conversationHistory.add("AI: $response")
            }
            promptInCycle++
            checkAndWriteDiary()
            AppLogger.log("[#$requestId] done (${System.currentTimeMillis() - startTime}ms)")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.log("[#$requestId] AgentLoopV2失敗: ${e.javaClass.simpleName}: ${e.message}")
            speak("新しいツールループでエラーが起きたよ。設定から従来経路に切り替えてね。")
        }
    }

    private suspend fun groqChat(
        systemPrompt: String,
        userMessage: String,
        reqId: Int,
        model: String? = null,
        temperature: Double = 0.1
    ): String {
        return try {
            withTimeoutOrNull(30000) {
                if (MistralClient.hasApiKey()) MistralClient.chatAgent(systemPrompt, userMessage, model, temperature = temperature)
                else "{\"tool\":\"chat\",\"text\":\"APIキー未設定だよ\"}"
            } ?: "{\"tool\":\"chat\",\"text\":\"応答がタイムアウトしちゃった\"}"
        } catch (e: Throwable) {
            AppLogger.log("[#$reqId] Groq API error: ${e.message}")
            "{\"tool\":\"chat\",\"text\":\"通信エラーが発生したみたい\"}"
        }
    }

    private fun checkAndWriteDiary() {
        if (promptInCycle < PROMPT_LIMIT) return

        val snapshot: List<String>
        synchronized(historyLock) {
            snapshot = conversationHistory.toList()
            conversationHistory.clear()
            promptInCycle = 0
        }

        AppLogger.log("★ 10プロンプト到達 → 日記書き込み開始（${snapshot.size / 2}往復）")
        isDiaryWriting = true

        serviceScope.launch {
            try {
                val ok = DiaryWriter.write(this@AgentService, snapshot)
                AppLogger.log("日記完了 (成功=$ok)")
            } catch (e: Throwable) {
                AppLogger.log("日記例外: ${e.message}")
            } finally {
                isDiaryWriting = false
                drainPendingPrompts()
            }
        }
    }


    private fun drainPendingPrompts() {
        if (!drainingPendingPrompts.compareAndSet(false, true)) return
        serviceScope.launch {
            try {
                while (!isDiaryWriting) {
                    val next = synchronized(pendingPromptLock) {
                        if (pendingPrompts.isEmpty()) null else pendingPrompts.removeFirst()
                    } ?: break
                    processPrompt(next)
                    delay(MIN_PROMPT_INTERVAL_MS)
                }
            } finally {
                drainingPendingPrompts.set(false)
                val hasPending = synchronized(pendingPromptLock) { pendingPrompts.isNotEmpty() }
                if (hasPending && !isDiaryWriting) drainPendingPrompts()
            }
        }
    }
    private fun extractJson(raw: String): String? {
        val cleaned = raw.replace("```json", "", true).replace("```", "", true).trim()
        val start = cleaned.indexOfFirst { it == '{' || it == '[' }
        if (start == -1) return null
        var depth = 0
        var inString = false
        var escape = false
        for (i in start until cleaned.length) {
            val c = cleaned[i]
            if (inString) {
                when {
                    escape -> escape = false
                    c == '\\' -> escape = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{', '[' -> depth++
                    '}', ']' -> {
                        depth--
                        if (depth == 0) return cleaned.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun collectTexts(node: AccessibilityNodeInfo, out: MutableList<String>) {
        try {
            node.text?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let(out::add)
        } catch (_: Throwable) {}

        for (index in 0 until node.childCount) {
            val child = try { node.getChild(index) } catch (_: Throwable) { null } ?: continue
            try {
                collectTexts(child, out)
            } finally {
                child.recycle()
            }
        }
    }

    private fun findEditableNode(node: AccessibilityNodeInfo): Boolean {
        try {
            if (node.isEditable && node.isVisibleToUser) return true
        } catch (_: Throwable) {}

        for (index in 0 until node.childCount) {
            val child = try { node.getChild(index) } catch (_: Throwable) { null } ?: continue
            val found = try { findEditableNode(child) } finally { child.recycle() }
            if (found) return true
        }
        return false
    }

    private fun findEditableText(node: AccessibilityNodeInfo): String? {
        try {
            if (node.isEditable && node.isVisibleToUser) {
                val isHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
                return if (isHint) "" else node.text?.toString()?.trim().orEmpty()
            }
        } catch (_: Throwable) {}

        for (index in 0 until node.childCount) {
            val child = try { node.getChild(index) } catch (_: Throwable) { null } ?: continue
            val text = try { findEditableText(child) } finally { child.recycle() }
            if (text != null) return text
        }
        return null
    }

    private fun extractTitleBarText(root: AccessibilityNodeInfo, screenHeight: Int): String? {
        val candidates = mutableListOf<Pair<Int, String>>()
        fun collect(node: AccessibilityNodeInfo) {
            try {
                if (node.isVisibleToUser) {
                    val bounds = android.graphics.Rect()
                    node.getBoundsInScreen(bounds)
                    val text = node.text?.toString()?.trim().orEmpty()
                    if (text.isNotBlank() && bounds.top >= screenHeight * 0.04f &&
                        bounds.bottom <= screenHeight * 0.2f) {
                        candidates += bounds.top to text
                    }
                }
            } catch (_: Throwable) {}

            for (index in 0 until node.childCount) {
                val child = try { node.getChild(index) } catch (_: Throwable) { null } ?: continue
                try { collect(child) } finally { child.recycle() }
            }
        }
        collect(root)
        return candidates.minByOrNull { it.first }?.second
    }

    private fun buildScreenInfo(): String {
        val service = AgentAccessibilityService.instance
        val root = try {
            service?.rootForPackage("jp.naver.line.android") ?: service?.currentRootNode()
        } catch (_: Throwable) { null }
        if (root == null) {
            AppLogger.log("[SCREEN_STATE] fg=unknown line=false editor=false")
            return "【現在の画面状態】\n- フォアグラウンド: unknown\n- LINEが開いている: false\n- LINE画面タイトル: \n- 入力欄が存在する: false"
        }

        return try {
            val fgPackage = root.packageName?.toString() ?: "unknown"
            val isLineForeground = fgPackage == "jp.naver.line.android"
            val lineTitle = if (isLineForeground && service != null) {
                extractTitleBarText(root, service.resources.displayMetrics.heightPixels) ?: "不明"
            } else ""
            val hasEditor = isLineForeground && findEditableNode(root)
            val editorText = if (isLineForeground) findEditableText(root).orEmpty() else ""
            val safeEditorText = editorText.take(200).replace("\n", " ").replace("\"", "\\\"")
            AppLogger.log("[SCREEN_STATE] fg=$fgPackage line=$isLineForeground editor=$hasEditor editor_text=$safeEditorText")
            """【現在の画面状態（毎回更新）】
                | - フォアグラウンド: $fgPackage
                | - LINEが開いている: $isLineForeground
                | - LINE画面タイトル: $lineTitle
                | - 入力欄が存在する: $hasEditor
                | - editor_current_text: "$safeEditorText"
            """.trimMargin()
        } catch (e: Throwable) {
            AppLogger.log("[SCREEN_STATE] 取得失敗: ${e.javaClass.simpleName}")
            "【現在の画面状態】\n- フォアグラウンド: unknown\n- LINEが開いている: false\n- LINE画面タイトル: \n- 入力欄が存在する: false"
        } finally {
            root.recycle()
        }
    }

    private suspend fun readScreen(): String {
        val root = try { AgentAccessibilityService.instance?.rootForPackage("jp.naver.line.android") }
        catch (_: Throwable) { null } ?: return "失敗: 画面を取得できませんでした。"

        return try {
            if (root.packageName?.toString() != "jp.naver.line.android") {
                AppLogger.log("[Tool:read_screen] read_screen: 0 nodes (not LINE)")
                return "失敗: LINE画面が前面ではありません。"
            }
            val texts = mutableListOf<String>()
            collectTexts(root, texts)
            val filtered = texts.filterNot { text ->
                text.matches(Regex("^\\d{1,2}:\\d{2}$")) ||
                        text in setOf("既読", "未読") ||
                        listOf("メッセージを入力", "メッセージを入力してください", "メッセージを入力…", "Message", "Search")
                            .any { placeholder -> text.contains(placeholder, ignoreCase = true) }
            }.takeLast(30)
            var result = "[SCREEN]\n" + filtered.joinToString("\n").ifBlank {
                "画面テキストを取得できませんでした。"
            }
            val hasImage = detectImageMessage(root)
            if (hasImage) {
                val visionEnabled = getSharedPreferences("agent_prefs", android.content.Context.MODE_PRIVATE)
                    .getBoolean("vision_screen_enabled", false)
                if (!visionEnabled) {
                    result += "\n[IMAGE_CONTENT]\n（画像メッセージあり。Vision解析は設定で有効化してください）"
                } else {
                    val service = AgentAccessibilityService.instance
                    val screenshot = service?.let { activeService ->
                        com.example.aiagent.linealpha.send.ScreenshotProvider(activeService).capture()
                    }
                    if (screenshot != null) {
                        try {
                            val description = GroqVisionClient.analyze(
                                this@AgentService,
                                screenshot,
                                com.example.aiagent.PiiMasker.mask("このLINEチャット画面に写っている画像メッセージを詳しく説明してください。")
                            )
                            result += "\n[IMAGE_CONTENT]\n$description"
                        } finally {
                            screenshot.recycle()
                        }
                    } else {
                        result += "\n[IMAGE_CONTENT]\n画像は検出しましたが、画面画像を取得できませんでした。"
                    }
                }
            }
            AppLogger.log("[Tool:read_screen] text=${filtered.size} image=$hasImage")
            result
        } catch (e: Throwable) {
            AppLogger.log("[Tool:read_screen] failed: ${e.javaClass.simpleName}")
            "失敗: 画面テキストを取得できませんでした。"
        } finally {
            root.recycle()
        }
    }

    private fun detectImageMessage(root: AccessibilityNodeInfo): Boolean {
        fun inspect(node: AccessibilityNodeInfo): Boolean {
            try {
                if (node.isVisibleToUser) {
                    val description = node.contentDescription?.toString().orEmpty()
                    if (listOf("画像", "写真", "スタンプ", "image", "photo", "sticker")
                            .any { description.contains(it, ignoreCase = true) }) {
                        return true
                    }
                    val className = node.className?.toString().orEmpty()
                    if (className.contains("ImageView", ignoreCase = true)) {
                        val bounds = android.graphics.Rect()
                        node.getBoundsInScreen(bounds)
                        val minimumSize = (resources.displayMetrics.density * 72).toInt()
                        if (bounds.width() >= minimumSize && bounds.height() >= minimumSize) return true
                    }
                }
            } catch (_: Throwable) {}

            for (index in 0 until node.childCount) {
                val child = try { node.getChild(index) } catch (_: Throwable) { null } ?: continue
                val found = try { inspect(child) } finally { child.recycle() }
                if (found) return true
            }
            return false
        }
        return inspect(root)
    }

    private fun isLineForeground(): Boolean {
        val root = try { AgentAccessibilityService.instance?.rootForPackage("jp.naver.line.android") }
        catch (_: Throwable) { null } ?: return false
        return try {
            root.packageName?.toString() == "jp.naver.line.android"
        } catch (_: Throwable) {
            false
        } finally {
            root.recycle()
        }
    }

    private fun formatLineMessage(text: String, target: String? = null): String =
        if (text.isNotBlank() &&
            target?.let { it.contains("検索") || it.contains("search", ignoreCase = true) } != true &&
            !FaceMapper.isOwnMessage(text)
        ) {
            FaceMapper.format("smile", text)
        } else text

    private suspend fun openChat(rawName: String): String {
        var name = rawName
            .replace(Regex("(と書かれた|という|である|にある)"), "")
            .replace(Regex("^(LINE|ライン|らいん)(の|で)?"), "")
            .replace(Regex("(の|を|と)$"), "")
            .replace(Regex("^の"), "")
            .trim()

        if (name.isBlank() || name == "トーク" || name == "チャット" || name == "会話" || name.length < 2) {
            AppLogger.log("openChat: 相手名の指定がないためLINEトーク一覧を開きます (rawName='$rawName')")

            if (!isLineForeground()) {
                openApp("LINE", "jp.naver.line.android")
            } else {
                AgentAccessibilityService.instance?.tapByText("トーク", partialMatch = true)
            }
            return "成功: LINEのトーク一覧を開きました"
        }

        if (!isLineForeground()) {
            packageManager.getLaunchIntentForPackage("jp.naver.line.android")?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { intent ->
                mainHandler.post { runCatching { startActivity(intent) } }
            }
            delay(1500)
        }
        val service = AgentAccessibilityService.instance ?: return "失敗: 未接続"
        val talkTapped = service.tapByText("トーク", partialMatch = true)
        AppLogger.log("openChat: トークタブtap=$talkTapped")
        delay(2000)

        // --- ① 学習ルート（オンになっている場合のみ試行） ---
        if (LineViewIdLearner.isLearningEnabled(this)) {
            val root = service.currentRootNode()
            if (root != null) {
                val rowId = try {
                    LineViewIdLearner.learnIfNeeded(this, root)
                } catch (_: Throwable) { null }

                if (rowId != null) {
                    val rows = root.findAccessibilityNodeInfosByViewId(rowId)
                    AppLogger.log("openChat: 学習ルート試行 rowId=$rowId rows=${rows?.size ?: 0}")
                    try {
                        for (row in rows ?: emptyList()) {
                            if (rowContainsText(row, name)) {
                                val clicked = if (row.isClickable) row.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                              else findClickableParent(row)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
                                if (clicked) {
                                    AppLogger.log("openChat: 学習ルートでタップ成功 name=$name")
                                    runCatching { root.recycle() }
                                    delay(400)
                                    return "成功: $name のトークを開きました"
                                }
                            }
                        }
                    } finally {
                        rows?.forEach { runCatching { it.recycle() } }
                    }
                    AppLogger.log("openChat: 学習ルート失敗 → フォールバックへ")
                } else {
                    AppLogger.log("openChat: 学習未完了またはID未検出 → フォールバックへ")
                }
                runCatching { root.recycle() }
            }
        } else {
            AppLogger.log("openChat: 学習機能OFF → フォールバックへ")
        }

        // --- ② フォールバック（全ノードからテキスト一致を探して親をタップ） ---
        val root2 = service.currentRootNode() ?: return "失敗: 画面取得不可"
        val allNodes = mutableListOf<AccessibilityNodeInfo>()
        fun collect(node: AccessibilityNodeInfo?) {
            node ?: return
            allNodes.add(node)
            for (i in 0 until node.childCount) collect(node.getChild(i))
        }
        collect(root2)

        AppLogger.log("openChat: フォールバック検索対象ノード数=${allNodes.size}")
        val screenHeight = service.resources.displayMetrics.heightPixels
        val listTop = (screenHeight * 0.2f).toInt()

        val normalizedName = normalizeName(name)
        val matched = allNodes.firstOrNull { node ->
            val b = Rect(); runCatching { node.getBoundsInScreen(b) }
            if (b.bottom <= listTop) return@firstOrNull false
            val n = normalizeName(node.text?.toString() ?: "")
            n == normalizedName || (n.startsWith(normalizedName) && n.length < normalizedName.length + 10)
        }

        if (matched != null) {
            val mb = Rect(); runCatching { matched.getBoundsInScreen(mb) }
            AppLogger.log("openChat: フォールバック matched y=${mb.top}")
            val parent = findClickableParent(matched)
            if (parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                AppLogger.log("openChat: フォールバックでタップ成功 name=$name")
                allNodes.forEach { runCatching { it.recycle() } }
                delay(800)
                return "成功: $name のトークを開きました"
            }
        }
        allNodes.forEach { runCatching { it.recycle() } }
        return "失敗: $name が見つかりません"
    }
    private fun rowContainsText(row: AccessibilityNodeInfo, target: String): Boolean {
        val normalizedTarget = normalizeName(target)
        if (normalizedTarget.isBlank()) return false

        fun matchesNode(node: AccessibilityNodeInfo): Boolean {
            val text = node.text?.toString()?.trim() ?: return false
            if (text.isBlank()) return false
            val normalizedText = normalizeName(text)
            return normalizedText == normalizedTarget ||
                   normalizedText.startsWith(normalizedTarget) ||
                   normalizedText.endsWith(normalizedTarget)
        }

        try {
            if (matchesNode(row)) return true
            for (i in 0 until row.childCount) {
                val c = row.getChild(i) ?: continue
                val found = matchesNode(c)
                runCatching { c.recycle() }
                if (found) return true
            }
        } catch (_: Throwable) {}
        return false
    }

    private fun normalizeName(s: String): String =
        s.replace(Regex("[\\s　\u200b\u200c\u200d\u2060]+"), "")
         .replace(Regex("[（(].*?[）)]$"), "")
         .trim()
    private fun findClickableParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        while (cur != null) {
            if (cur.isClickable) return cur
            cur = cur.parent
        }
        return null
    }

    private suspend fun executeSingleToolWithResult(json: JSONObject, allowSend: Boolean): String {
        val tool = json.optString("tool")
        AppLogger.log("Tool実行(ループ): tool=$tool args=${json.toString().take(100)}")
        return when (tool) {
            "wait" -> {
                delay(json.optLong("ms", 500L).coerceIn(0L, 5000L))
                "成功: 待機しました。"
            }
            "read_screen" -> readScreen()
            "line_context" -> {
                val result = com.example.aiagent.linealpha.LineTools.readContext(json)
                if (result.ok) result.output
                else "失敗: ${result.error.orEmpty()}${result.hint?.let { "\nヒント: $it" }.orEmpty()}"
            }
            "line_reply" -> {
                val result = com.example.aiagent.linealpha.LineTools.draftReply(json)
                if (result.ok) result.output
                else "失敗: ${result.error.orEmpty()}${result.hint?.let { "\nヒント: $it" }.orEmpty()}"
            }
            "sequence" -> {
                val steps = json.optJSONArray("steps") ?: run {
                    val raw = json.optString("json")
                    if (raw.isNotBlank()) try { org.json.JSONObject(raw).optJSONArray("steps") } catch (_: Throwable) { null } else null
                } ?: return "失敗: stepsなし"
                val results = mutableListOf<String>()
                for (i in 0 until steps.length()) {
                    val step = steps.optJSONObject(i) ?: continue
                    val stepJson = JSONObject().apply {
                        put("tool", step.optString("tool"))
                        step.optJSONObject("args")?.let { args ->
                            args.keys().forEach { k -> put(k, args.opt(k)) }
                        }
                    }
                    results += executeSingleToolWithResult(stepJson, allowSend)
                    val sleep = step.optLong("sleep_ms", 1000L).coerceIn(0L, 10000L)
                    if (sleep > 0) delay(sleep)
                }
                results.joinToString("\n")
            }
            "open_chat" -> openChat(json.optString("name"))
            "tap_text" -> {
                val text = json.optString("text")
                if (isSendButtonText(text)) {
                    "失敗: 送信はtap_sendを使ってください。tap_textで送信ボタンを押すことは禁止です。"
                } else if (tapTextWithRetry(text)) {
                    "成功: $text をタップしました。"
                } else {
                    "失敗: $text が見つかりませんでした。"
                }
            }
            "tap_send" -> {
                if (!allowSend) {
                    "送信ブロック: 明示的な送信指示がありません。"
                } else {
                    val snapshot = currentLineSendSnapshot()
                    if (snapshot == null || snapshot.editorText.isBlank()) {
                        "失敗: LINEの入力欄または入力済みテキストを取得できませんでした。"
                    } else {
                        val coordinator = getOrCreateSafeSendCoordinator()
                        if (coordinator == null) {
                            "失敗: AccessibilityServiceが未接続です。"
                        } else {
                            val conversationId = "${snapshot.title}#$activePromptId"
                            val sent = withContext(Dispatchers.Main.immediate) {
                                coordinator.sendOnce(
                                    conversationId,
                                    snapshot.editorText,
                                    snapshot.sendContext
                                )
                            }
                            if (sent) "送信成功: メッセージバブルを確認しました。"
                            else "失敗: 送信または送信後の確認に失敗しました。"
                        }
                    }
                }
            }
            "send_message" -> {
                val text = json.optString("text").ifBlank { json.optString("value") }

                when {
                    !allowSend -> "送信ブロック: 明示的な送信指示がありません。"
                    text.isBlank() -> "失敗: 送信本文が空です。"
                    !isLineForeground() -> "失敗: LINEが前面ではありません。"
                    else -> {
                        val outboundText = formatLineMessage(text)
                        val service = AgentAccessibilityService.instance
                        val entered = service?.setEditorText(outboundText) == true
                        if (!entered) {
                            if (openLineShareFallback(outboundText)) {
                                "宛先選択: LINEの送信先選択画面を開きました。宛先を選んでください。"
                            } else {
                                "失敗: LINE入力欄へ本文を入力できませんでした。"
                            }
                        } else {
                            delay(250)
                            performSafeSend(outboundText)
                        }
                    }
                }
            }
            "input_text" -> {
                val target = json.optString("target")
                var value = json.optString("value")

                // ★ 追加: 送信テキストに顔文字とプレフィックスを付与
                if (value.isNotBlank() && isLineForeground()) value = formatLineMessage(value, target)

                if (inputTextWithRetry(target, value)) {
                    delay(600)
                    "入力成功: editor_current_textは既に「${value.take(30)}」です。再入力は禁止です。次は送信指示があればtap_sendを1回だけ呼び、なければchatで報告してください。"
                }
                else "失敗: $target に入力できませんでした。"
            }
            "scroll" -> {
                val service = AgentAccessibilityService.instance
                if (service == null) "失敗: AccessibilityServiceが未接続です。"
                else {
                    service.scroll(json.optString("direction", "down").lowercase() != "up")
                    "成功: スクロールしました。"
                }
            }
            "press_back" -> if (AgentAccessibilityService.instance?.pressBack() == true) "成功: 戻りました。"
                else "失敗: 戻る操作を実行できませんでした。"
            "press_home" -> if (AgentAccessibilityService.instance?.pressHome() == true) "成功: ホームへ移動しました。"
                else "失敗: ホーム操作を実行できませんでした。"
            "open_app" -> {
                val app = json.optString("app")
                val packageName = json.optString("package")
                if (isLineForeground() && (packageName == "jp.naver.line.android" || app.contains("LINE", true))) {
                    "成功: LINEは既に前面で開いています。"
                } else {
                    openApp(app, packageName)
                    "成功: $app の起動を要求しました。"
                }
            }
            "open_coding_space" -> {
                val task = json.optString("task")
                AppLogger.log("[CODING] open_coding_space (withResult) task=${task.take(60)}")
                try {
                    val intent = Intent(this, CodingSpaceActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        putExtra("EXTRA_CODING_TASK", task)
                    }
                    startActivity(intent)
                    "成功: コーディングスペースを起動しました"
                } catch (e: Throwable) {
                    AppLogger.log("[CODING] open_coding_space 起動失敗: ${e.message}")
                    "失敗: コーディングスペースを起動できませんでした"
                }
            }
            "web_search" -> {
                val query = json.optString("query").trim()
                if (query.isBlank()) return "失敗: 検索語が空です"
                val search = SearchTool.search(applicationContext, query)
                    ?: return "失敗: 検索結果を取得できませんでした"
                val documents = search.documents.take(3).joinToString("\n\n")
                val summary = MistralClient.summarize(
                    "以下は「$query」の検索結果です。事実を追加せず、要点を日本語で簡潔にまとめてください。\n\n$documents"
                )
                summary.ifBlank { documents.take(3000) }
            }
            "youtube_search" -> {
                val query = json.optString("query").trim()
                if (query.isBlank()) return "失敗: 検索語が空です"
                youtubeSearch(query)
                "YouTubeで「$query」を検索しました"
            }
            "play_video" -> {
                val query = json.optString("query").trim()
                if (query.isBlank()) return "失敗: 動画名が空です"
                playVideo(query)
                "YouTubeで「$query」の動画を探しました"
            }
            "open_url" -> {
                val url = json.optString("url").trim()
                if (openUrlForTool(
                        url,
                        json.optString("browser"),
                        json.optString("package").takeIf { it.isNotBlank() }
                    )) "URLを開きました: $url"
                else "失敗: http(s) URLを開けませんでした"
            }
            "memo_save" -> {
                val content = json.optString("content").trim()
                if (content.length < 2) return "失敗: メモの内容が短すぎます"
                val saved = MemoStore.save(applicationContext, content)
                    ?: return "失敗: メモを保存できませんでした"
                "メモを保存しました: ${saved.name}"
            }
            "memo_read" -> {
                val memo = MemoStore.loadForContext(applicationContext)
                if (memo.isBlank()) "保存済みメモはありません" else memo
            }
            "memo_delete" -> {
                val query = json.optString("query").trim()
                if (query.isBlank()) return "失敗: 削除対象が空です"
                val deleted = MemoStore.delete(applicationContext, query)
                if (deleted == 0) "失敗: 該当するメモがありません" else "${deleted}件のメモを削除しました"
            }
            "file_operation" -> executeFileOperation(json)
            "open_editor" -> {
                val path = json.optString("path")
                val file = java.io.File(path)
                if (file.exists() && EditorLauncher.openInEditor(this, file)) {
                    "エディターで開きました: ${file.name}"
                } else {
                    "失敗: ファイルをエディターで開けませんでした"
                }
            }
            "termux" -> {
                val command = json.optString("command").trim()
                if (command.isBlank()) "失敗: Termuxコマンドが空です"
                else if (TermuxBridge.runCommand(applicationContext, command)) {
                    "Termuxにコマンドを渡しました。stdout/stderrの取得には未対応です"
                } else {
                    "失敗: Termuxコマンドを開始できませんでした"
                }
            }
            "vision_task" -> {
                val goal = json.optString("goal")
                val fgPkg = com.example.aiagent.AgentAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
                when {
                    goal.isBlank() -> "失敗: goalが空です"
                    !com.example.aiagent.vision.VisionSettings.canRun(applicationContext, fgPkg) ->
                        "失敗: VLM機能が無効またはブロック対象アプリです ($fgPkg)"
                    else -> {
                        val loop = com.example.aiagent.vision.VisionAgentLoop(
                            serviceProvider = { com.example.aiagent.AgentAccessibilityService.instance },
                            maxSteps = com.example.aiagent.vision.VisionSettings.getMaxSteps(applicationContext)
                        )
                        currentVisionLoop = loop
                        try {
                            when (val r = loop.run(goal)) {
                                is com.example.aiagent.vision.LoopResult.Success -> "成功: ${r.summary}"
                                is com.example.aiagent.vision.LoopResult.Failed -> "失敗: ${r.reason}"
                                is com.example.aiagent.vision.LoopResult.Blocked -> "ブロック: ${r.reason}"
                                com.example.aiagent.vision.LoopResult.Interrupted -> "中断されました"
                            }
                        } finally { currentVisionLoop = null }
                    }
                }

            }
            else -> {
                AppLogger.log("Tool実行(ループ): 未対応ツール tool=$tool")
                "失敗: 未対応のエージェントツールです ($tool)。"
            }
        }
    }

    private fun executeFileOperation(json: JSONObject): String {
        val action = json.optString("action")
        val path = json.optString("path")
        val value = json.optString("value")
        val target = json.optString("target")
        return when (action) {
            "list" -> {
                val files = FileOperations.listFiles(applicationContext, path)
                if (files.isEmpty()) "対象フォルダーは空か、読み取れません"
                else files.take(50).joinToString("\n")
            }
            "create_txt" -> FileOperations.createTextFile(applicationContext, path, value)
                ?.let { "ファイルを作成しました: ${it.name}" } ?: "失敗: ファイルを作成できませんでした"
            "change_ext" -> FileOperations.changeExtension(applicationContext, path, value)
                ?.let { "拡張子を変更しました: ${it.name}" } ?: "失敗: 拡張子を変更できませんでした"
            "rename" -> FileOperations.rename(applicationContext, path, value)
                ?.let { "名前を変更しました: ${it.name}" } ?: "失敗: 名前を変更できませんでした"
            "copy" -> if (FileOperations.copy(applicationContext, path, target)) "ファイルをコピーしました"
                else "失敗: ファイルをコピーできませんでした"
            "move" -> if (FileOperations.move(applicationContext, path, target)) "ファイルを移動しました"
                else "失敗: ファイルを移動できませんでした"
            "delete" -> if (FileOperations.delete(applicationContext, path)) "ファイルを削除しました"
                else "失敗: ファイルを削除できませんでした"
            else -> "失敗: 未対応のファイル操作です ($action)"
        }
    }

    private fun isLoopTool(tool: String): Boolean = tool in setOf(
        "wait", "read_screen", "open_chat", "tap_text", "tap_send", "send_message", "input_text", "scroll",
        "press_back", "press_home", "open_app", "sequence",
        "open_coding_space"
    )

    private suspend fun performSafeSend(expectedText: String): String {
        val snapshot = currentLineSendSnapshot()
            ?: return "失敗: LINEの入力欄または入力済みテキストを取得できませんでした。"
        if (snapshot.editorText != expectedText) {
            return "失敗: 入力欄の内容を確認できませんでした。送信を中止しました。"
        }
        val coordinator = getOrCreateSafeSendCoordinator()
            ?: return "失敗: AccessibilityServiceが未接続です。"
        val conversationId = "${snapshot.title}#$activePromptId"
        val sent = withContext(Dispatchers.Main.immediate) {
            coordinator.sendOnce(conversationId, expectedText, snapshot.sendContext)
        }
        return if (sent) "送信成功: メッセージバブルを確認しました。"
        else "失敗: 送信または送信後の確認に失敗しました。"
    }

    private fun openLineShareFallback(text: String): Boolean = try {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            setPackage("jp.naver.line.android")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
        true
    } catch (error: Throwable) {
        AppLogger.log("LINE ACTION_SEND fallback失敗: ${error.javaClass.simpleName}")
        false
    }

    private data class CurrentLineSendSnapshot(
        val title: String,
        val editorText: String,
        val sendContext: SendContext
    )

    private fun currentLineSendSnapshot(): CurrentLineSendSnapshot? {
        val service = AgentAccessibilityService.instance ?: return null
        val root = try { service.rootForPackage("jp.naver.line.android") } catch (_: Throwable) { null } ?: return null
        return try {
            if (root.packageName?.toString() != "jp.naver.line.android") return null
            val editorInfo = findEditableSnapshot(root) ?: return null
            val title = extractTitleBarText(root, service.resources.displayMetrics.heightPixels)
                ?: "line"
            CurrentLineSendSnapshot(
                title = title,
                editorText = editorInfo.second,
                sendContext = SendContext(emptyList(), editorInfo.first)
            )
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { root.recycle() }
        }
    }

    private fun findEditableSnapshot(root: AccessibilityNodeInfo): Pair<android.graphics.Rect, String>? {
        if (runCatching { root.isEditable && root.isVisibleToUser }.getOrDefault(false)) {
            val bounds = android.graphics.Rect()
            return try {
                root.getBoundsInScreen(bounds)
                val isHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && root.isShowingHintText
                bounds to if (isHint) "" else root.text?.toString()?.trim().orEmpty()
            } catch (_: Throwable) { null }
        }
        for (index in 0 until root.childCount) {
            val child = try { root.getChild(index) } catch (_: Throwable) { null } ?: continue
            val result = try { findEditableSnapshot(child) } finally { runCatching { child.recycle() } }
            if (result != null) return result
        }
        return null
    }

    private fun getOrCreateSafeSendCoordinator(): SafeSendCoordinator? {
        val service = AgentAccessibilityService.instance ?: return null
        safeSendCoordinator?.let { existing ->
            if (coordinatorOwner?.get() === service) return existing
            runCatching { existing.close() }
            safeSendCoordinator = null
            coordinatorOwner = null
        }
        return try {
            val database = AlphaDatabase(applicationContext)
            val drafts = DraftRepository(applicationContext)
            val locators = mutableListOf<SendLocator>(
                DescriptionSendLocator(),
                ResourceSendLocator()
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                locators += VisionSendLocator({ AgentAccessibilityService.instance }, R.drawable.line)
                locators += OcrRelativeSendLocator { AgentAccessibilityService.instance }
            }
            locators += RatioSendLocator({ AgentAccessibilityService.instance }, CalibrationStore(applicationContext))
            SafeSendCoordinator(
                service = null,
                locators = locators,
                sendGuard = PersistentSendGuard(database),
                draftFallback = DraftFallback(drafts, DraftNotifier(applicationContext))
            ).also {
                safeSendCoordinator = it
                coordinatorOwner = WeakReference(service)
            }
        } catch (e: Throwable) {
            AppLogger.log("SafeSendCoordinator初期化失敗: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun summarizeToolResult(tool: String, result: String): String = when {
        result.startsWith("失敗") || result.startsWith("送信ブロック") -> result
        tool == "open_chat" -> "トークを開いたよ。"
        tool == "open_app" -> "アプリを起動したよ。"
        tool == "input_text" -> "入力したよ。"
        tool == "send_message" || tool == "tap_send" -> "送信したよ。"
        tool == "tap_text" -> "タップしたよ。"
        tool == "scroll" -> "スクロールしたよ。"
        tool == "press_back" -> "戻ったよ。"
        tool == "press_home" -> "ホームに戻ったよ。"
        tool == "read_screen" -> result
        tool == "sequence" -> "一連の操作を完了したよ。"
        else -> "完了したよ。"
    }

    private fun hasExplicitSendIntent(text: String): Boolean {
        if (Regex("送信しない|送らない|返信しない|返事を送らない|投稿しない|流さない|送りつけない|書き込まない|やっぱりやめて|やめて|やめる|キャンセル|ストップ|しなくていい|送らなくていい")
                .containsMatchIn(text)) {
            return false
        }
        return Regex("送信して|送信してください|送って|送ってください|返信して|返信してください|返事して|返事を送って|投稿して|流して|送りつけて|書き込んで|ぶち込んで|投下して")
            .containsMatchIn(text)
    }

    private fun isSendButtonText(text: String): Boolean =
        text.contains("送信") || text.equals("send", ignoreCase = true) ||
                text.equals("submit", ignoreCase = true)

    private fun executeTool(rawResponse: String) {
        val jsonText = extractJson(rawResponse)
        if (jsonText == null) {
            AppLogger.log("JSON未検出。全文発話: ${rawResponse.take(100)}")
            speak(rawResponse.ifBlank { "指示を理解できなかったよ。" })
            return
        }

        mainHandler.post {
            serviceScope.launch(Dispatchers.Main) {
                try {
                    withTimeoutOrNull(30000) {
                        executeToolJson(JSONObject(jsonText))
                    } ?: run {
                        AppLogger.log("ツール実行タイムアウト")
                        speak("処理がタイムアウトしちゃったよ。")
                    }
                } catch (e: Throwable) {
                    AppLogger.log("ツール実行例外: ${e.stackTraceToString().take(400)}")
                    speak("エラーが発生しちゃったよ。")
                }
            }
        }
    }

    private suspend fun executeToolJson(json: JSONObject) {
        val tool = json.optString("tool")
        AppLogger.log("ツール解析: tool=$tool")

        if (tool == "sequence") {
            val steps = json.optJSONArray("steps") ?: return
            for (i in 0 until steps.length()) {
                val step = steps.optJSONObject(i) ?: continue
                executeSingleTool(step)
                val defaultWait = when (step.optString("tool")) {
                    "open_app", "tap_text", "input_text", "scroll",
                    "press_back", "press_home", "play_video" -> 700L
                    else -> 0L
                }
                val wait = step.optLong("wait_ms", defaultWait)
                if (wait > 0) delay(wait)
            }
        } else {
            executeSingleTool(json)
        }
    }

    private suspend fun executeSingleTool(json: JSONObject) {
        val tool = json.optString("tool")
        AppLogger.log("Tool実行(単発): tool=$tool args=${json.toString().take(100)}")
        when (tool) {
            "wait" -> delay(json.optLong("ms", 500L))
            "open_app" -> openApp(json.optString("app"), json.optString("package"))
            "send_message" -> {
                val text = json.optString("text").ifBlank { json.optString("value") }
                if (!hasExplicitSendIntent(text)) {
                    speak("送信ブロック: 明示的な送信指示がありません。")
                } else {
                    val outboundText = if (isLineForeground()) formatLineMessage(text) else text
                    val service = AgentAccessibilityService.instance
                    val entered = service?.setEditorText(outboundText) == true
                    if (entered) {
                        delay(250)
                        val res = performSafeSend(outboundText)
                        speak(if (res.startsWith("送信成功")) "送信したよ。" else res)
                    } else {
                        speak("失敗: 入力欄へ入力できませんでした。")
                    }
                }
            }
            "tap_send" -> {
                val currentText = AgentAccessibilityService.instance?.currentEditorText().orEmpty()
                if (currentText.isBlank()) {
                    speak("入力欄が空だよ。")
                } else {
                    val res = performSafeSend(currentText)
                    speak(if (res.startsWith("送信成功")) "送信したよ。" else res)
                }
            }
            "open_coding_space" -> {
                val task = json.optString("task")
                AppLogger.log("[CODING] open_coding_space task=${task.take(60)}")
                try {
                    val intent = Intent(this, CodingSpaceActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        putExtra("EXTRA_CODING_TASK", task)
                    }
                    startActivity(intent)
                    speak("コーディングスペースを開いたよ。")
                } catch (e: Throwable) {
                    AppLogger.log("[CODING] open_coding_space 起動失敗: ${e.message}")
                    speak("コーディングスペースを開けなかったよ。")
                }
            }
            "open_url" -> openUrl(
                json.optString("url"),
                json.optString("browser"),
                json.optString("package").takeIf { !it.isNullOrBlank() }
            )
            "web_search" -> {
                val query = json.optString("query")
                if (query.isBlank()) {
                    speak("検索語がありません。")
                } else {
                    serviceScope.launch {
                        try {
                            val result = SearchTool.search(this@AgentService, query)
                            if (result != null && result.documents.isNotEmpty()) {
                                val prompt = buildString {
                                    append("以下は「").append(query).append("」の検索結果です。")
                                    appendLine("ユーザーに1〜2文で要点を伝えてください。前置き不要、本文のみ。")
                                    appendLine()
                                    append(result.documents.take(3).joinToString("\n\n"))
                                }
                                val summary = MistralClient.summarize(prompt)
                                speak(summary.ifBlank {
                                    result.documents.firstOrNull() ?: "検索結果なし"
                                })
                            } else {
                                webSearch(query, json.optString("browser"))
                            }
                        } catch (e: Throwable) {
                            AppLogger.log("検索処理失敗: ${e.message}")
                            webSearch(query, json.optString("browser"))
                        }
                    }
                }
            }
            "youtube_search" -> youtubeSearch(json.optString("query"))
            "play_video" -> playVideo(json.optString("query"))

            "tap_text" -> {
                val targetText = json.optString("text")
                if (tapTextWithRetry(targetText)) speak("${targetText}をタップしたよ。")
                else speak("${targetText}が見つからなかったみたい。")
            }
            "read_screen" -> {
                val result = readScreen()
                speak(if (result.startsWith("失敗:")) result else "LINE画面を読み取ったよ。")
            }
            "line_context" -> {
                val result = com.example.aiagent.linealpha.LineTools.readContext(json)
                speak(if (result.ok) result.output else "失敗: ${result.error.orEmpty()}")
            }
            "line_reply" -> {
                val result = com.example.aiagent.linealpha.LineTools.draftReply(json)
                speak(if (result.ok) result.output else "失敗: ${result.error.orEmpty()}")
            }
            "open_chat" -> {
                speak(openChat(json.optString("name")))
            }
            "input_text" -> {
                val target = json.optString("target")
                val rawValue = json.optString("value")
                val value = if (rawValue.isNotBlank() && isLineForeground()) {
                    formatLineMessage(rawValue, target)
                } else rawValue
                if (inputTextWithRetry(target, value)) speak("${target}に${value}を入力したよ。")
                else speak("${target}が見つからなかったみたい。")
            }
            "scroll" -> {
                val direction = json.optString("direction", "down")
                AgentAccessibilityService.instance?.scroll(direction.lowercase() != "up")
                speak("スクロールしたよ。")
            }
            "press_back" -> {
                AgentAccessibilityService.instance?.pressBack()
                speak("戻る操作を実行したよ。")
            }
            "press_home" -> {
                AgentAccessibilityService.instance?.pressHome()
                speak("ホーム画面へ移動したよ。")
            }

            "file_operation" -> {
                val action = json.optString("action")
                val path = json.optString("path")
                val target = json.optString("target")
                val value = json.optString("value")

                when (action) {
                    "list" -> {
                        val files = FileOperations.listFiles(this, path)
                        speak("${files.size}個のファイルがあるよ。")
                        files.take(5).forEach { speak(it) }
                    }
                    "change_ext" -> {
                        val r = FileOperations.changeExtension(this, path, value)
                        if (r != null) speak("${r.name} に変更したよ。")
                        else speak("拡張子変更に失敗しちゃった。")
                    }
                    "rename" -> {
                        val r = FileOperations.rename(this, path, value)
                        if (r != null) speak("${r.name} に変更したよ。")
                        else speak("リネームに失敗しちゃった。")
                    }
                    "copy" -> {
                        if (FileOperations.copy(this, path, target)) speak("コピーしたよ。")
                        else speak("コピーに失敗しちゃった。")
                    }
                    "move" -> {
                        if (FileOperations.move(this, path, target)) speak("移動したよ。")
                        else speak("移動に失敗しちゃった。")
                    }
                    "delete" -> {
                        if (FileOperations.delete(this, path)) speak("削除したよ。")
                        else speak("削除に失敗しちゃった。")
                    }
                    "create_txt" -> {
                        val r = FileOperations.createTextFile(this, path, value)
                        if (r != null) speak("${r.name} を作成したよ。")
                        else speak("作成に失敗しちゃった。")
                    }
                    else -> speak("不明なファイル操作だよ。")
                }
            }

            "open_editor" -> {
                val path = json.optString("path")
                val file = java.io.File(path)
                if (file.exists() && EditorLauncher.openInEditor(this, file))
                    speak("エディタで開いたよ。")
                else speak("エディタ起動に失敗しちゃった。")
            }

            "termux" -> {
                val cmd = json.optString("command")
                if (cmd.isBlank()) speak("コマンドが空だよ。")
                else if (TermuxBridge.runCommand(this, cmd)) speak("Termuxで実行したよ。")
                else speak("Termux実行に失敗しちゃった。")
            }

            "memo_save" -> {
                val content = json.optString("content").trim()
                if (content.length < 2) {
                    speak("メモの内容が短すぎるよ。")
                } else {
                    val f = MemoStore.save(this, content)
                    if (f != null) speak("メモしておいたよ。")
                    else speak("メモの保存に失敗しちゃった。")
                }
            }

            "memo_read" -> {
                val memoText = MemoStore.loadForContext(this)
                if (memoText.isBlank()) {
                    speak("メモはまだ何もないよ。")
                } else {
                    val prompt = buildString {
                        appendLine("以下のメモを読みやすく要約して、自然な話し言葉で1〜3文にまとめてください。")
                        appendLine("前置き・箇条書き・絵文字は禁止。")
                        appendLine()
                        append(memoText)
                    }
                    val summary = MistralClient.summarize(prompt)
                    speak(summary.ifBlank { "メモの読み込みに失敗しちゃった。" })
                }
            }

            "memo_delete" -> {
                val q = json.optString("query").trim()
                if (q.isBlank()) {
                    speak("何のメモを消すか教えてね。")
                } else {
                    val n = MemoStore.delete(this, q)
                    if (n > 0) speak("${n}件のメモを削除したよ。")
                    else speak("該当するメモが見つからなかったよ。")
                }
            }

            else -> {
                AppLogger.log("Tool実行(単発): 未対応ツール tool=$tool")
                speak("不明な操作指示だよ。")
            }
        }
    }

    private suspend fun tapTextExact(text: String, timeoutMs: Long = 2500L): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (AgentAccessibilityService.instance?.tapByText(text, partialMatch = false) == true) {
                return true
            }
            delay(400)
        }
        return false
    }
    private suspend fun tapTextWithRetry(text: String, timeoutMs: Long = 2500L): Boolean {
        val start = System.currentTimeMillis()
        var attempt = 0
        while (System.currentTimeMillis() - start < timeoutMs) {
            attempt++
            if (AgentAccessibilityService.instance?.tapByText(text) == true) {
                AppLogger.log("tap_text成功(${attempt}回目): 「$text」")
                return true
            }
            delay(400)
        }
        AppLogger.log("tap_text失敗(${attempt}回試行): 「$text」")
        return false
    }

    private suspend fun inputTextWithRetry(target: String, value: String, timeoutMs: Long = 2500L): Boolean {
        val service = AgentAccessibilityService.instance ?: return false
        val searchTarget = target.contains("検索") || target.contains("search", ignoreCase = true)
        val start = System.currentTimeMillis()
        var attempt = 0
        while (System.currentTimeMillis() - start < timeoutMs) {
            attempt++
            val success = if (searchTarget) service.inputText(target, value)
            else service.setEditorText(value)
            if (success) {
                AppLogger.log("input_text成功(${attempt}回目)")
                return true
            }
            delay(400)
        }
        return false
    }

    private suspend fun openApp(app: String, packageName: String) {
        var pkg = packageName
        if (pkg.isBlank() || !isPackageInstalled(pkg)) {
            pkg = AppRegistry.findExact(applicationContext, app) ?: AppRegistry.findFuzzy(applicationContext, app) ?: ""
        }

        // ★ ローカルで見つからない場合、Groqにアプリ一覧から探させる
        if (pkg.isBlank() && AppRegistry.isReady()) {
            AppLogger.log("openApp: ローカル未検出「$app」→ Groq問い合わせ")
            speak("$app を探してるね...")

            val prompt = """
                ユーザーが起動したいアプリ名は「$app」です。
                以下の起動可能アプリ一覧から、最も一致するアプリのパッケージ名を1つだけ選んでJSONで返してください。
                見つからない場合は {"package":""} と返してください。

                【アプリ一覧】
                ${AppRegistry.getPromptList()}
            """.trimIndent()

            try {
                val response = MistralClient.chatAgent(
                    "あなたはアプリ名解決アシスタントです。JSONのみを返してください。",
                    prompt
                )
                // 前後のゴミを除去してJSON抽出
                val jsonText = response.substringAfter("{").substringBeforeLast("}").let { "{$it}" }
                val resolved = JSONObject(jsonText).optString("package")
                if (resolved.isNotBlank() && isPackageInstalled(resolved)) {
                    pkg = resolved
                    AppLogger.log("openApp: Groq経由でパッケージ特定 $pkg")
                    // 次回以降のローカル検索のためにキャッシュ的エイリアスを保存する
                    AppRegistry.addAlias(applicationContext, app, pkg)
                }
            } catch (e: Throwable) {
                AppLogger.log("openApp: Groq問い合わせ失敗 ${e.message}")
            }
        }

        if (pkg.isBlank()) {
            AppLogger.log("openApp: 最終的に見つからず app=$app")
            speak("$app 見つからなかった")
            return
        }

        val intent = packageManager.getLaunchIntentForPackage(pkg)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        if (intent == null) {
            AppLogger.log("openApp: no launch intent for $pkg")
            speak("$app 起動できなかった")
            return
        }

        mainHandler.post { runCatching { startActivity(intent) } }
        speak("$app 開いたよ")

        if ((0..99).random() < 30) {
            mainHandler.postDelayed({
                try { speak(PersonalityEngine.getAfterAppComment()) } catch (_: Throwable) {}
            }, 2500)
        }
    }

    private fun webSearch(query: String, browser: String) {
        if (query.isBlank()) return openUrl("https://www.google.com", browser)
        speak("${query}を検索するね。")
        openUrl(
            "https://www.google.com/search?q=${URLEncoder.encode(query, "UTF-8")}",
            browser
        )
    }

    private suspend fun youtubeSearch(query: String) {
        if (query.isBlank()) return openApp("youtube", "")
        speak("YouTubeで${query}を検索するね。")
        openUrl(
            "https://www.youtube.com/results?search_query=${URLEncoder.encode(query, "UTF-8")}",
            "",
            "com.google.android.youtube"
        )
    }

    private suspend fun playVideo(query: String) {
        if (query.isBlank()) {
            speak("検索語が指定されていないよ。")
            return
        }
        speak("${query}の動画を探すね。")

        openApp("youtube", "com.google.android.youtube")
        delay(2000)

        val searchBarTapped = AgentAccessibilityService.instance?.tapByAnyText(
            listOf("検索", "Search", "search"),
            timeoutMs = 3000
        ) == true

        if (!searchBarTapped) {
            speak("検索バーが見つからなかったよ。")
            return
        }
        delay(800)

        val inputSuccess = inputTextWithRetry("検索", query, timeoutMs = 2000)
        if (!inputSuccess) {
            openUrl(
                "https://www.youtube.com/results?search_query=${URLEncoder.encode(query, "UTF-8")}",
                "",
                "com.google.android.youtube"
            )
            delay(3000)
        } else {
            AgentAccessibilityService.instance?.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            )
            delay(2500)
        }

        val videoSelectors = listOf(query, "動画", "video", "再生時間", "views")
        val tapped = AgentAccessibilityService.instance?.tapByAnyText(
            videoSelectors, timeoutMs = 5000
        ) == true

        if (tapped) {
            speak("${query}の動画を再生するよ。")
            delay(2000)
        } else {
            speak("動画が見つからなかったよ。")
            val dm = resources.displayMetrics
            val path = android.graphics.Path().apply {
                moveTo(dm.widthPixels / 2f, dm.heightPixels * 0.35f)
            }
            val stroke = android.accessibilityservice.GestureDescription
                .StrokeDescription(path, 0, 100)
            AgentAccessibilityService.instance?.dispatchGesture(
                android.accessibilityservice.GestureDescription.Builder()
                    .addStroke(stroke).build(), null, null
            )
        }
    }

    private fun openUrl(url: String, browser: String = "", forcedPackage: String? = null) {
        if (url.isBlank()) return
        val uri = Uri.parse(if (url.startsWith("http")) url else "https://$url")
        val intent = Intent(Intent.ACTION_VIEW, uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        (forcedPackage ?: resolveBrowserPackage(browser))?.let { intent.setPackage(it) }
        mainHandler.post {
            try {
                startActivity(intent)
            } catch (e: Throwable) {
                try {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, uri)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (ex: Throwable) {
                    AppLogger.log("openUrl失敗: ${ex.message}")
                }
            }
        }
    }

    private suspend fun openUrlForTool(url: String, browser: String, forcedPackage: String?): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return@withContext false
            if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank()) {
                return@withContext false
            }
            val preferredIntent = Intent(Intent.ACTION_VIEW, uri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            (forcedPackage ?: resolveBrowserPackage(browser))?.let(preferredIntent::setPackage)
            try {
                startActivity(preferredIntent)
                true
            } catch (e: Exception) {
                if (preferredIntent.`package` == null) {
                    AppLogger.log("openUrl失敗: ${e.message}")
                    return@withContext false
                }
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                } catch (fallback: Exception) {
                    AppLogger.log("openUrl fallback失敗: ${fallback.message}")
                    false
                }
            }
        }

    private fun resolveBrowserPackage(browser: String): String? {
        val pkg = when {
            browser.contains("chrome", true) || browser.contains("クローム") -> "com.android.chrome"
            else -> return null
        }
        return if (isPackageInstalled(pkg)) pkg else null
    }

    private fun isPackageInstalled(pkg: String): Boolean = try {
        packageManager.getPackageInfo(pkg, 0); true
    } catch (e: Throwable) { false }

    override fun onDestroy() {
        isDestroying = true
        instance = null
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { safeSendCoordinator?.close() }
        safeSendCoordinator = null
        coordinatorOwner = null
        try { PersonalityEngine.stop() } catch (_: Throwable) {}
        try { voiceEngine?.release() } catch (_: Throwable) {}
        voiceEngine = null
        try { serviceScope.cancel() } catch (_: Throwable) {}
        synchronized(pendingSpeechLock) { pendingSpeech.clear() }
        isTtsReady = false
        ttsInitRequested = false
        try { tts?.stop() } catch (_: Throwable) {}
        try { tts?.shutdown() } catch (_: Throwable) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        try {
            val channel = NotificationChannel(
                "AGENT_CHANNEL", "AI Agent Service", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        } catch (e: Throwable) {
            AppLogger.log("createNotificationChannel失敗: ${e.message}")
        }
    }
}

// ============================================================
// ローカル構文解析（第1層）
// ============================================================
object LocalCommandParser {
    private val chromeWords = listOf("chrome", "クローム", "googlechrome")   // 「ブラウザ」は削除
    private val youtubeWords = listOf("youtube", "ユーチューブ", "ゆーちゅーぶ", "ようつべ")
    private val OPEN_VERB = Regex("(開いて|開く|起動|立ち上げ|ひらいて)")
    private val YT_NOUN = Regex("動画|ムービー|MV|チャンネル")
    private val PLAY_STRONG = listOf("再生")
    private val PLAY_WEAK = listOf("流して", "ながして", "見せて", "みせて", "見たい", "みたい", "観たい")
    private val searchWords = listOf("検索", "さがして", "探して", "しらべて")
    private val playWords = listOf("動画", "再生", "流して", "ながして", "見せて", "みせて", "みたい", "見たい", "観たい")

    private val openAppPatterns = listOf(
        Regex("^(.+?)(?:を)?開いて"),
        Regex("^(.+?)(?:を)?起動"),
        Regex("^(.+?)(?:を)?立ち上げて"),
        Regex("^(.+?)(?:を)?ひらいて"),
        Regex("^(.+?)アプリ(?:を)?(?:開いて|起動)")
    )

    // ============ メモ ============
    private val MEMO_SAVE = listOf("メモして", "メモしておいて", "覚えておいて", "記録して")
    private val MEMO_READ = listOf("メモ見て", "メモを読んで", "メモ教えて", "メモ読み上げて", "メモは？")
    private val MEMO_DELETE = listOf("メモ消して", "メモ削除")

    private val PRONOUN_MEMO = Regex("(これ|それ|あれ|この内容|その内容)(?:を|は)?(メモして|覚えておいて|記録して)")

    fun tryParseFast(rawText: String): String? {
        val t = rawText.replace(Regex("[\\s　。、!！]+"), "")
        SelfCapabilities.match(t)?.let { return it }
        if (Regex("^(LINE|ライン|らいん)(を|の)?(アプリ)?(開いて|起動して?|ひらいて)(ください)?$", RegexOption.IGNORE_CASE).matches(t))
            return JSONObject().put("tool", "open_app").put("app", "LINE").put("package", "jp.naver.line.android").toString()
        if (Regex("^(戻って|戻る|バック|もどって)$").matches(t)) return JSONObject().put("tool", "press_back").toString()
        if (Regex("^(ホーム(画面)?(に戻って|へ|に行って)?)$").matches(t)) return JSONObject().put("tool", "press_home").toString()
        if (Regex("^(画面読んで|画面を読んで|画面確認して)$").matches(t)) return JSONObject().put("tool", "read_screen").toString()
        Regex("^(.{2,12}?)(を|の)?(アプリ)?(開いて|起動して|立ち上げて)(ください)?$").find(t)?.let { m ->
            val name = m.groupValues[1]
            val pkg = AppRegistry.findExact(null, name) ?: return null
            return JSONObject().put("tool", "open_app").put("app", name).put("package", pkg).toString()
        }
        return tryParseMemo(rawText)
    }

    fun tryParseMemo(rawText: String): String? {
        val t = rawText.replace(Regex("[\\s　]+"), "")

        PRONOUN_MEMO.find(t)?.let {
            return JSONObject()
                .put("tool", "memo_save")
                .put("content", "__LAST__")
                .toString()
        }

        MEMO_SAVE.forEach { kw ->
            if (t.contains(kw)) {
                var content = t.substringBefore(kw)
                content = content
                    .replace(Regex("^(ちょっと|今|すぐ|あの|この|その|次の|以下の)"), "")
                    .replace(Regex("(を|の|が|は)$"), "")
                    .replace(Regex("^(って|と)"), "")
                    .trim()
                if (content.length >= 2) {
                    return JSONObject()
                        .put("tool", "memo_save")
                        .put("content", content)
                        .toString()
                }
            }
        }

        if (MEMO_READ.any { t.contains(it) }) {
            return JSONObject().put("tool", "memo_read").toString()
        }

        MEMO_DELETE.forEach { kw ->
            if (t.contains(kw)) {
                val q = t.substringBefore(kw)
                    .replace(Regex("(を|の)$"), "")
                    .trim()
                return JSONObject()
                    .put("tool", "memo_delete")
                    .put("query", q)
                    .toString()
            }
        }

        return null
    }

    fun hasAppLaunchIntent(text: String): Boolean {
        val t = text.replace(Regex("[\\s　]+"), "")
        return t.contains("開いて") || t.contains("起動") ||
                t.contains("立ち上げ") || t.contains("ひらいて") ||
                (t.contains("アプリ") && t.length < 20)
    }

    fun tryParseOpenApp(rawText: String): String? {
        SelfCapabilities.match(rawText)?.let { return null }
        if (!hasAppLaunchIntent(rawText)) return null

        val text = rawText.replace(Regex("[\\s　]+"), "")

        for (pattern in openAppPatterns) {
            val m = pattern.find(text) ?: continue
            var appName = m.groupValues.getOrNull(1)?.trim() ?: continue

            appName = appName
                .replace(Regex("^(ちょっと|すぐ|今|さっき)"), "")
                .replace(Regex("(を|の)$"), "")
                .trim()

            if (appName.length < 2) continue

            val pkg = AppRegistry.findExact(null, appName) ?: AppRegistry.findFuzzy(null, appName)
            if (pkg != null) {
                AppLogger.log("Local app match: 「$appName」 → $pkg")
                return JSONObject()
                    .put("tool", "open_app")
                    .put("app", appName)
                    .put("package", pkg)
                    .toString()
            } else {
                AppLogger.log("Local app miss: 「$appName」 → Groq推論へ委譲")
                return JSONObject().put("tool", "open_app").put("app", appName).put("package", "").toString()
            }
        }
        return null
    }

    fun tryParse(rawText: String): String? {
        val norm = rawText.replace(Regex("[\\s　]+"), " ").trim()
        if (norm.length > 40) return null                                   // 長文は複合指示/雑談 → LLM
        if (Regex("[?？]$|って(何|なに|どう)|かな$|だよね|思う|どう").containsMatchIn(norm)) return null

        val lower = norm.lowercase()
        val wantsChrome = chromeWords.any { lower.contains(it) }
        val wantsYoutube = youtubeWords.any { lower.contains(it) }
        val wantsOpen = OPEN_VERB.containsMatchIn(norm)
        val explicitSearch = Regex("検索|調べて|しらべて|ググ").containsMatchIn(norm)
        val wantsPlay = PLAY_STRONG.any { norm.contains(it) } ||
                (PLAY_WEAK.any { norm.contains(it) } && (wantsYoutube || YT_NOUN.containsMatchIn(norm)))

        val query = extractQuery(norm)
        val hasQuery = query.length >= 2

        return when {
            wantsPlay && hasQuery ->
                JSONObject().put("tool", "play_video").put("query", query).toString()
            wantsYoutube && explicitSearch && hasQuery ->
                JSONObject().put("tool", "youtube_search").put("query", query).toString()
            wantsChrome && explicitSearch && hasQuery ->
                JSONObject().put("tool", "web_search").put("browser", "chrome").put("query", query).toString()
            explicitSearch && hasQuery && !wantsYoutube && !wantsChrome ->
                JSONObject().put("tool", "web_search").put("query", query).toString()
            wantsYoutube && wantsOpen && !hasQuery ->
                JSONObject().put("tool", "open_app").put("app", "youtube").toString()
            wantsChrome && wantsOpen ->
                JSONObject().put("tool", "open_app").put("app", "chrome").toString()
            else -> null            // ★ 曖昧 → LLM に委譲（以前は無条件で YouTube を開いていた）
        }
    }

    private fun extractQuery(norm: String): String {
        Regex("[「『\"“](.+?)[」』\"”]").find(norm)?.let { return it.groupValues[1].trim() }
        var q = norm
        (chromeWords + youtubeWords + listOf("アプリ")).sortedByDescending { it.length }
            .forEach { q = q.replace(it, " ", ignoreCase = true) }
        // 末尾の命令表現だけを削る（文中の「の・を」は消さない）
        q = q.replace(
            Regex("(で|を|の)?\\s*(検索|さがし|探し|しらべ|調べ|ググ|再生|流し|ながし|見せ|みせ|見|観|開い|起動)" +
                    "(して|てください|てほしい|たい|て)?(ください|くれ|ちょうだい|お願い)?[。!！]*$"), " ")
        q = q.replace(Regex("(の動画|の曲|動画|について|ついて)$"), "")
        return q.trim().trim { it in "でをのにとはが、, 　" }.replace(Regex("\\s+"), " ").trim()
    }

    fun tryParseJapaneseVariants(rawText: String): String? {
        val normalized = rawText
            .replace("ライン", "LINE")
            .replace("らいん", "LINE")
            .replace("　", " ")
            .trim()
        return tryParseOpenChat(normalized)
            ?: tryParseLineOpen(normalized)
            ?: tryParseReadScreen(normalized)
            ?: tryParse(normalized)
            ?: tryParseOpenApp(normalized)
            ?: tryParseMemo(normalized)
    }

    fun tryParseOpenChat(rawText: String): String? {
        val t = rawText.replace(Regex("[\\s　]+"), "")
        val chatKeywords = listOf("チャット", "トーク", "会話")
        if (!chatKeywords.any { t.contains(it) }) return null
        if (!(t.contains("開") || t.contains("ひら"))) return null
        val m = Regex("(.+?)(?:の|と)?(?:チャット|トーク|会話)").find(t)
        var name = m?.groupValues?.getOrNull(1)?.trim() ?: ""
        name = name
            .replace(Regex("^(ちょっと|すぐ|今|さっき)"), "")
            .replace(Regex("^(LINE|ライン|らいん)(の|で)?"), "")
            .replace(Regex("(と書かれた|という|である|にある)"), "")
            .replace(Regex("^(で|を|と|の)"), "")
            .replace(Regex("(で|を|の|と)$"), "")
            .trim()
        if (name.length < 1) return null
        if (name.equals("LINE", true) || name == "ライン") return null
        return JSONObject().put("tool", "open_chat").put("name", name).toString()
    }

    fun tryParseLineOpen(rawText: String): String? {
        val t = rawText.replace(Regex("[\\s　]+"), "")
        val lower = t.lowercase()
        val isLine = lower.contains("line") || t.contains("ライン") || t.contains("らいん")
        if (!isLine) return null
        val hasOpen = hasAppLaunchIntent(rawText) || t.contains("開") || t.contains("起動") || t.contains("ひら")
        if (!hasOpen) return null
        return JSONObject().put("tool", "open_app").put("app", "LINE").put("package", "jp.naver.line.android").toString()
    }

    fun tryParseReadScreen(rawText: String): String? {
        val t = rawText.replace(Regex("[\\s　]+"), "")
        val keywords = listOf("画面読んで", "画面を読んで", "画面よんで", "会話読んで", "会話を読んで", "会話よんで", "今の会話", "どんな会話", "何話してる", "何を話してる", "画面確認", "既読")
        if (!keywords.any { t.contains(it) }) return null
        return JSONObject().put("tool", "read_screen").toString()
    }
}

object ToolArgs {
    private val REQUIRED = mapOf(
        "web_search" to listOf("query"), "youtube_search" to listOf("query"),
        "play_video" to listOf("query"), "open_url" to listOf("url"),
        "open_chat" to listOf("name"), "open_app" to listOf("app"),
        "input_text" to listOf("value"), "send_message" to listOf("text"),
        "memo_save" to listOf("content"), "tap_text" to listOf("text")
    )
    fun missing(tool: String, args: Map<String, String>) =
        REQUIRED[tool].orEmpty().filter { args[it].isNullOrBlank() }
}

object SelfCapabilities {
    private val items = listOf(
        Triple(Regex("コーディング(スペース|画面|モード|エージェント)|コード書く場所"),
            "open_coding_space", "ポポ内蔵のコード生成・実行環境（Beam）"),
        // 今後ポポ自身の機能はここに足す（設定画面・日記・メモ・翻訳モード等）
    )

    fun match(text: String): String? {
        val t = text.replace(Regex("[\\s　]+"), "")
        for ((re, tool, _) in items) if (re.containsMatchIn(t)) {
            val task = t.replace(re, "").replace(Regex("(を|で|に|の)?(開いて|起動して?|使って)"), "").trim()
            return JSONObject().put("tool", tool).put("task", task).toString()
        }
        return null
    }

    fun promptBlock() = "【ポポ自身の機能（アプリ起動ではない）】\n" +
        items.joinToString("\n") { "- ${it.third} → ${it.second}" } +
        "\n- これらはインストール済みアプリではなく自分の機能。open_app を使わない。"
}

object SensitiveRouter {
    private val patterns = listOf(
        Regex("パスワード|password", RegexOption.IGNORE_CASE),
        Regex("マイナンバー", RegexOption.IGNORE_CASE),
        Regex("暗証番号|ピンコード|pin code", RegexOption.IGNORE_CASE),
        Regex("クレジットカード|カード番号", RegexOption.IGNORE_CASE)
    )

    fun isSensitive(text: String): Boolean = patterns.any { it.containsMatchIn(text) }
}
