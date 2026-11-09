package com.example.aiagent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.os.IBinder
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlin.coroutines.resume

class MascotOverlayService : Service() {

    companion object {
        @Volatile var isRunning = false
        @Volatile private var instance: MascotOverlayService? = null
        const val CHANNEL_ID = "MASCOT_OVERLAY_CH"
        const val NOTIFICATION_ID = 42

        private const val MASCOT_SIZE_DP = 116f
        private const val CONFIRM_APPROVED = "__agent_confirm_approved__"

        suspend fun requestConfirmation(prompt: String): Boolean =
            withTimeoutOrNull(45_000L) {
                instance?.showPrompt(prompt, allowInput = false) == CONFIRM_APPROVED
            } ?: false

        suspend fun requestInput(prompt: String): String? =
            withTimeoutOrNull(45_000L) {
                instance?.showPrompt(prompt, allowInput = true)
            }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var container: FrameLayout
    private lateinit var mascotView: MascotView
    private lateinit var bubbleView: TextView
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var params: WindowManager.LayoutParams
    private var bubbleAttached = false
    private var mascotW = 0
    private var mascotH = 0

    private lateinit var chatBarContainer: LinearLayout
    private lateinit var chatInputView: EditText
    private lateinit var chatBarParams: WindowManager.LayoutParams
    private var isChatBarOpen = false

    private var cameraController: OverlayCameraController? = null
    private var activePromptView: View? = null
    private var activePromptCallback: ((String?) -> Unit)? = null

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var stateMachine: MascotStateMachine? = null
    private var stateMachineStartupJob: Job? = null

    private var initialX = 0
    private var initialY = 0
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var isDragging = false
    private var moved = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppLogger.init(applicationContext)
        AppLogger.log("===== MascotOverlayService.onCreate =====")
        isRunning = true


        try {
            createChannel()
            startForeground(NOTIFICATION_ID, buildNotification())
            AppLogger.log("MascotOverlay FGS成功")
        } catch (e: Throwable) {
            AppLogger.log("MascotOverlay FGS失敗: ${e.stackTraceToString().take(500)}")
            isRunning = false
            try { stopSelf() } catch (_: Throwable) {}
            return
        }


        try {
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val density = resources.displayMetrics.density

            container = FrameLayout(this)

            mascotView = MascotView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    (MASCOT_SIZE_DP * density).toInt()
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                }
                setOnTouchListener { _, event -> handleTouch(event) }
                onImagesLoaded = {
                    post { resizeWindowToMascot() }
                }
            }
            val mascotHeight = (MASCOT_SIZE_DP * density).toInt()
            mascotView.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                mascotHeight
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }

            bubbleView = TextView(this).apply {
                setTextColor(Color.parseColor("#4A4A48"))
                textSize = 12f
                includeFontPadding = false
                setPadding(
                    (14 * density).toInt(), (8 * density).toInt(),
                    (14 * density).toInt(), (8 * density).toInt()
                )
                background = GradientDrawable().apply {
                    cornerRadius = 100f
                    setColor(Color.WHITE)
                    setStroke((1 * density).toInt(), Color.parseColor("#EBE7DE"))
                }
                elevation = 6f * density
                visibility = View.GONE
                maxLines = 3
                maxWidth = (resources.displayMetrics.widthPixels * 0.82f).toInt()
            }

            container.addView(mascotView)

            val muteBadge = TextView(this).apply {
                text = "×"
                setTextColor(Color.WHITE)
                textSize = 12f
                setPadding(
                    (8 * density).toInt(), (2 * density).toInt(),
                    (8 * density).toInt(), (2 * density).toInt()
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#C9564C"))
                }
                alpha = 0f
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.END
                    topMargin = (4 * density).toInt()
                    marginEnd = (4 * density).toInt()
                }
            }
            container.addView(muteBadge)

            scope.launch {
                try {
                    AgentSettings.listeningMode.collectLatest { mode ->
                        val show = mode == ListeningMode.MUTED
                        muteBadge.animate()
                            .alpha(if (show) 1f else 0f)
                            .setDuration(200)
                            .start()
                    }
                } catch (e: Throwable) {
                    AppLogger.log("muteBadge collect例外: ${e.message}")
                }
            }

            params = WindowManager.LayoutParams(
                mascotHeight,
                mascotHeight,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                val dm = resources.displayMetrics
                x = 0
                y = (dm.heightPixels - mascotHeight - 96 * density).toInt().coerceAtLeast(0)
            }

            mascotW = mascotHeight
            mascotH = mascotHeight
            try {
                windowManager.addView(container, params)
                mascotView.post { resizeWindowToMascot() }
            } catch (e: Throwable) {
                AppLogger.log("MascotOverlayService: addView failed (${e.stackTraceToString().take(400)})")
            }

            bubbleParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START }

            createChatBarOverlay(density)
            observeSettings()

            AppLogger.log("MascotOverlayService: overlay started")
        } catch (e: Throwable) {
            AppLogger.log("MascotOverlay onCreate失敗: ${e.stackTraceToString().take(600)}")
            isRunning = false
            try { stopSelf() } catch (_: Throwable) {}
        }
    }

    private fun createChatBarOverlay(density: Float) {
        chatBarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (12 * density).toInt(),
                (8 * density).toInt(),
                (12 * density).toInt(),
                (8 * density).toInt()
            )
            background = GradientDrawable().apply {
                cornerRadius = 100f
                setColor(Color.parseColor("#FAFAFA"))
                setStroke((1 * density).toInt(), Color.parseColor("#DDD7C9"))
            }
            elevation = 8f * density
        }

        val settingsBtn = Button(this).apply {
            text = "⚙️"
            textSize = 14f
            background = null
            setOnClickListener {
                try {
                    val intent = Intent(this@MascotOverlayService, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    startActivity(intent)
                    toggleChatBar(false)
                } catch (e: Throwable) {
                    AppLogger.log("設定画面起動失敗: ${e.message}")
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                (40 * density).toInt(),
                (40 * density).toInt()
            )
        }

        val cameraBtn = Button(this).apply {
            text = "📷"
            textSize = 16f
            background = null
            setOnClickListener {
                try {
                    val pendingText = chatInputView.text.toString().trim()
                    chatInputView.setText("")
                    toggleChatBar(false)
                    openCameraOverlay(pendingText)
                } catch (e: Throwable) {
                    AppLogger.log("カメラボタン例外: ${e.message}")
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                (40 * density).toInt(),
                (40 * density).toInt()
            )
        }

        val stopVisionBtn = Button(this).apply {
            text = "⛔"
            textSize = 14f
            background = null
            setOnClickListener {
                try {
                    com.example.aiagent.AgentService.instance?.stopVisionLoop()
                    AppLogger.log("MascotOverlay: VLM停止要求")
                    Toast.makeText(this@MascotOverlayService, "VLM操作を停止しました", Toast.LENGTH_SHORT).show()
                } catch (e: Throwable) {
                    AppLogger.log("停止ボタン例外: ${e.message}")
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                (40 * density).toInt(),
                (40 * density).toInt()
            )
        }
        chatBarContainer.addView(stopVisionBtn)

        chatInputView = EditText(this).apply {
            hint = "話しかけるか、入力..."
            textSize = 13f
            setTextColor(Color.parseColor("#1A1A1A"))
            setHintTextColor(Color.parseColor("#A0A0A0"))
            background = null
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND

            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                setMargins(
                    (6 * density).toInt(),
                    0,
                    (6 * density).toInt(),
                    0
                )
            }

            setOnEditorActionListener { v, actionId, event ->
                val isSend = actionId == EditorInfo.IME_ACTION_SEND
                        || actionId == EditorInfo.IME_ACTION_DONE
                        || (event != null &&
                        event.keyCode == KeyEvent.KEYCODE_ENTER &&
                        event.action == KeyEvent.ACTION_DOWN)
                if (isSend) {
                    val text = v.text.toString().trim()
                    if (text.isNotEmpty()) {
                        sendPromptToService(text)
                        v.text = ""
                        toggleChatBar(false)
                    }
                    true
                } else false
            }
        }

        val sendBtn = Button(this).apply {
            text = "⬆️"
            textSize = 14f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#5B6CF0"))
            }
            setOnClickListener {
                try {
                    val text = chatInputView.text.toString().trim()
                    if (text.isNotEmpty()) {
                        sendPromptToService(text)
                        chatInputView.setText("")
                        toggleChatBar(false)
                    }
                } catch (e: Throwable) {
                    AppLogger.log("送信ボタン例外: ${e.message}")
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                (40 * density).toInt(),
                (40 * density).toInt()
            )
        }

        chatBarContainer.addView(settingsBtn)
        chatBarContainer.addView(cameraBtn)
        chatBarContainer.addView(chatInputView)
        chatBarContainer.addView(sendBtn)

        val dm = resources.displayMetrics
        val barWidth = (dm.widthPixels * 0.88f).toInt()
            .coerceAtMost((560 * density).toInt())

        chatBarParams = WindowManager.LayoutParams(
            barWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (32 * density).toInt()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
    }

    private fun openCameraOverlay(pendingText: String) {
        if (cameraController != null) return
        try {
            cameraController = OverlayCameraController(
                context = this,
                windowManager = windowManager,
                onCaptured = { bitmap, file ->
                    try {
                        val intent = Intent(this, AgentService::class.java).apply {
                            putExtra("EXTRA_IMAGE_PATH", file.absolutePath)
                            putExtra("EXTRA_IMAGE_PROMPT", pendingText)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            startForegroundService(intent)
                        } else {
                            startService(intent)
                        }
                    } catch (e: Throwable) {
                        AppLogger.log("画像送信失敗: ${e.message}")
                    }
                    cameraController = null
                },
                onCancel = {
                    cameraController = null
                }
            )
            cameraController?.open()
        } catch (e: Throwable) {
            AppLogger.log("openCameraOverlay失敗: ${e.stackTraceToString().take(400)}")
            cameraController = null
        }
    }

    private fun toggleChatBar(open: Boolean? = null) {
        isChatBarOpen = open ?: !isChatBarOpen
        if (isChatBarOpen) {
            if (chatBarContainer.parent == null) {
                try {
                    windowManager.addView(chatBarContainer, chatBarParams)
                } catch (e: Throwable) {
                    AppLogger.log("MascotOverlayService: addView chatBar failed (${e.message})")
                }
            }
            chatBarContainer.visibility = View.VISIBLE

            chatInputView.postDelayed({
                try {
                    chatInputView.requestFocus()
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                    imm?.showSoftInput(chatInputView, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                } catch (e: Throwable) {
                    AppLogger.log("showSoftInput失敗: ${e.message}")
                }
            }, 100)

            AgentSettings.showBubbleFor("何をお手伝いしましょう？", 1800)
        } else {
            if (chatBarContainer.parent != null) {
                try {
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                    imm?.hideSoftInputFromWindow(chatInputView.windowToken, 0)
                    windowManager.removeView(chatBarContainer)
                } catch (e: Throwable) {
                    AppLogger.log("MascotOverlayService: removeView chatBar failed (${e.message})")
                }
            }
            chatBarContainer.visibility = View.GONE
            AgentSettings.showBubbleFor("またね", 1200)
        }
    }

    private fun sendPromptToService(prompt: String) {
        try {
            val intent = Intent(this, AgentService::class.java).apply {
                putExtra("EXTRA_PROMPT", prompt)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            AppLogger.log("MascotOverlayService: prompt sent: 「$prompt」")
        } catch (e: Throwable) {
            AppLogger.log("sendPrompt失敗: ${e.message}")
        }
    }

    private fun observeSettings() {
        bubbleView.text = AgentSettings.bubbleMessage.value
        scope.launch {
            try {
                AgentSettings.currentMascot.collectLatest { type ->
                    mascotView.mascotType = type
                }
            } catch (e: Throwable) {
                AppLogger.log("currentMascot collect例外: ${e.message}")
            }
        }
        scope.launch {
            try {
                AgentSettings.agentState.collectLatest { state ->
                    mascotView.agentState = state
                    mascotView.setTalking(state == AgentState.TALKING)
                    if (state == AgentState.THINKING || state == AgentState.TALKING) {
                        stopStateMachine()
                    } else {
                        scheduleStateMachineStart()
                    }
                }
            } catch (e: Throwable) {
                AppLogger.log("agentState collect例外: ${e.message}")
            }
        }
        scope.launch {
            try {
                AgentSettings.bubbleMessage.collectLatest { msg ->
                    bubbleView.text = msg
                    bubbleView.requestLayout()
                    if (bubbleAttached) bubbleView.post { positionBubble() }
                }
            } catch (e: Throwable) {
                AppLogger.log("bubbleMessage collect例外: ${e.message}")
            }
        }
        scope.launch {
            try {
                AgentSettings.isBubbleVisible.collectLatest { visible ->
                    updateBubble(visible)
                }
            } catch (e: Throwable) {
                AppLogger.log("isBubbleVisible collect例外: ${e.message}")
            }
        }
    }

    private fun handleTouch(event: MotionEvent): Boolean {
        try {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (!mascotView.isOpaqueAt(event.x, event.y)) return false
                    initialX = params.x
                    initialY = params.y
                    touchDownX = event.rawX
                    touchDownY = event.rawY
                    isDragging = true
                    moved = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isDragging) return false
                    val dx = event.rawX - touchDownX
                    val dy = event.rawY - touchDownY
                    if (kotlin.math.abs(dx) > 6 || kotlin.math.abs(dy) > 6) moved = true
                    params.x = initialX + dx.toInt()
                    params.y = initialY + dy.toInt()
                    try {
                        windowManager.updateViewLayout(container, params)
                        positionBubble()
                    } catch (e: Throwable) {

                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    if (!moved) {
                        mascotView.onUserInteraction()
                        toggleChatBar()
                    }
                    return true
                }
            }
        } catch (e: Throwable) {
            AppLogger.log("handleTouch例外: ${e.message}")
        }
        return false
    }

    private fun resizeWindowToMascot() {
        if (!::params.isInitialized || !::windowManager.isInitialized || !::container.isInitialized) return
        val density = resources.displayMetrics.density
        val height = (MASCOT_SIZE_DP * density).toInt()
        val width = (height * mascotView.imageAspectRatio).toInt().coerceAtLeast((48 * density).toInt())
        if (width == params.width && height == params.height) return
        params.width = width
        params.height = height
        mascotW = width
        mascotH = height
        if (container.parent != null) {
            try {
                windowManager.updateViewLayout(container, params)
                positionBubble()
            } catch (e: Throwable) {
                AppLogger.log("マスコットWindowサイズ更新失敗: ${e.message}")
            }
        }
    }

    private fun updateBubble(visible: Boolean) {
        if (!::bubbleView.isInitialized || !::windowManager.isInitialized || !::bubbleParams.isInitialized) return
        if (visible && !bubbleAttached) {
            bubbleView.text = AgentSettings.bubbleMessage.value
            bubbleView.visibility = View.VISIBLE
            try {
                windowManager.addView(bubbleView, bubbleParams)
                bubbleAttached = true
                bubbleView.post { positionBubble() }
            } catch (e: Throwable) {
                AppLogger.log("吹き出しWindow表示失敗: ${e.message}")
            }
        } else if (!visible && bubbleAttached) {
            try {
                windowManager.removeView(bubbleView)
            } catch (e: Throwable) {
                AppLogger.log("吹き出しWindow削除失敗: ${e.message}")
            } finally {
                bubbleAttached = false
                bubbleView.visibility = View.GONE
            }
        }
    }

    private fun positionBubble() {
        if (!bubbleAttached && bubbleView.parent != null) bubbleAttached = true
        if (!::bubbleParams.isInitialized || !::params.isInitialized) return
        bubbleView.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val dm = resources.displayMetrics
        val width = bubbleView.measuredWidth
        val height = bubbleView.measuredHeight
        val density = dm.density
        bubbleParams.x = (params.x + mascotW / 2 - width / 2)
            .coerceIn(0, (dm.widthPixels - width).coerceAtLeast(0))
        val above = params.y - height - (8 * density).toInt()
        bubbleParams.y = if (above >= 0) above else
            (params.y + mascotH + (8 * density).toInt()).coerceAtMost((dm.heightPixels - height).coerceAtLeast(0))
        if (bubbleAttached) {
            try {
                windowManager.updateViewLayout(bubbleView, bubbleParams)
            } catch (e: Throwable) {
                AppLogger.log("吹き出し位置更新失敗: ${e.message}")
            }
        }
    }


    private fun scheduleStateMachineStart() {
        if (stateMachine != null || stateMachineStartupJob?.isActive == true) return
        stateMachineStartupJob = scope.launch {
            while (isActive && isRunning) {
                val current = AgentSettings.agentState.value
                val ready = AgentSettings.voiceEngineStartupComplete &&
                    AgentSettings.firstSpeechCompleted &&
                    current != AgentState.THINKING && current != AgentState.TALKING
                if (ready) {
                    delay(2000L)
                    val settled = AgentSettings.agentState.value
                    if (isActive && isRunning &&
                        AgentSettings.voiceEngineStartupComplete &&
                        AgentSettings.firstSpeechCompleted &&
                        settled != AgentState.THINKING && settled != AgentState.TALKING &&
                        stateMachine == null
                    ) {
                        AppLogger.log("Mascot: 音声/TTS初期化後に待機アニメーション開始")
                        stateMachine = MascotStateMachine(scope, this@MascotOverlayService).also { it.start() }
                        return@launch
                    }
                }
                delay(500L)
            }
        }
    }

    private fun stopStateMachine() {
        stateMachineStartupJob?.cancel()
        stateMachineStartupJob = null
        stateMachine?.stop()
        stateMachine = null
    }

    fun showSquatSequence() = mascotView.showSquatSequence()

    fun triggerWalkAction() {
        mascotView.playWebpAnimation("walk_fixed.webp", loop = true)
        val startX = params.x
        val maxX = resources.displayMetrics.widthPixels - container.width
        val targetX = if (kotlin.random.Random.nextBoolean()) maxX.coerceAtLeast(0) else 0
        val clampedTarget = targetX.coerceIn(0, maxX.coerceAtLeast(0))

        val animator = android.animation.ValueAnimator.ofInt(startX, clampedTarget)
        animator.duration = 3800L
        animator.interpolator = android.view.animation.LinearInterpolator()
        animator.addUpdateListener { animation ->
            params.x = animation.animatedValue as Int
            try {
                windowManager.updateViewLayout(container, params)
                positionBubble()
            } catch (_: Throwable) {}
        }
        animator.start()
    }
    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AIエージェント")
            .setContentText("マスコットが画面上に表示されています")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "Mascot Overlay", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private suspend fun showPrompt(prompt: String, allowInput: Boolean): String? =
        withContext(Dispatchers.Main.immediate) {
            if (!::windowManager.isInitialized || !Settings.canDrawOverlays(this@MascotOverlayService)) {
                AppLogger.log("確認UIを表示できません: overlay permission/service unavailable")
                return@withContext null
            }
            suspendCancellableCoroutine { continuation ->
                finishPrompt(null)
                val density = resources.displayMetrics.density
                val answerField = if (allowInput) EditText(this@MascotOverlayService).apply {
                    hint = "回答を入力"
                    setSingleLine()
                    textSize = 16f
                } else null
                val panel = LinearLayout(this@MascotOverlayService).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((22 * density).toInt(), (18 * density).toInt(), (22 * density).toInt(), (16 * density).toInt())
                    background = GradientDrawable().apply {
                        cornerRadius = 18 * density
                        setColor(Color.WHITE)
                        setStroke((1 * density).toInt(), Color.parseColor("#DDD7C9"))
                    }
                    elevation = 12 * density
                    val message = TextView(this@MascotOverlayService).apply {
                        text = prompt
                        textSize = 16f
                        setTextColor(Color.parseColor("#1A1A1A"))
                    }
                    addView(ScrollView(this@MascotOverlayService).apply {
                        addView(message)
                    }, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (280 * density).toInt()
                    ))
                    answerField?.let {
                        addView(it, LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = (12 * density).toInt() })
                    }
                    addView(LinearLayout(this@MascotOverlayService).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                        setPadding(0, (12 * density).toInt(), 0, 0)
                        addView(Button(this@MascotOverlayService).apply {
                            text = "キャンセル"
                            setOnClickListener { finishPrompt(null) }
                        })
                        addView(Button(this@MascotOverlayService).apply {
                            text = if (allowInput) "回答" else "許可"
                            setOnClickListener {
                                finishPrompt(answerField?.text?.toString() ?: CONFIRM_APPROVED)
                            }
                        })
                    })
                }
                val root = FrameLayout(this@MascotOverlayService).apply {
                    setBackgroundColor(0x88000000.toInt())
                    addView(panel, FrameLayout.LayoutParams(
                        (resources.displayMetrics.widthPixels * 0.88f).toInt(),
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER
                    ))
                    setOnClickListener { finishPrompt(null) }
                    panel.setOnClickListener { }
                }
                val overlayParams = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    else
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_DIM_BEHIND,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.CENTER
                    dimAmount = 0.35f
                    softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                }
                activePromptView = root
                activePromptCallback = { answer ->
                    if (continuation.isActive) continuation.resume(answer)
                }
                continuation.invokeOnCancellation {
                    scope.launch(Dispatchers.Main.immediate) { finishPrompt(null) }
                }
                try {
                    windowManager.addView(root, overlayParams)
                    answerField?.requestFocus()
                } catch (e: Exception) {
                    AppLogger.log("確認UI表示失敗: ${e.javaClass.simpleName}: ${e.message}")
                    finishPrompt(null)
                }
            }
        }

    private fun finishPrompt(answer: String?) {
        val view = activePromptView
        activePromptView = null
        val callback = activePromptCallback
        activePromptCallback = null
        if (view != null && ::windowManager.isInitialized) {
            runCatching { windowManager.removeView(view) }
        }
        callback?.invoke(answer)
    }

    override fun onDestroy() {
        try {
            isRunning = false
            if (instance === this) instance = null
            finishPrompt(null)
            cameraController?.close()
            cameraController = null
            stateMachine?.stop()
            stateMachine = null
            scope.cancel()


            if (::container.isInitialized) {
                try {
                    if (container.parent != null) {
                        windowManager.removeView(container)
                    }
                    if (bubbleAttached && ::bubbleView.isInitialized) {
                        try {
                            windowManager.removeView(bubbleView)
                        } catch (_: Throwable) {}
                        bubbleAttached = false
                    }
                } catch (_: Throwable) {}
            }
            if (::chatBarContainer.isInitialized) {
                try {
                    if (chatBarContainer.parent != null) {
                        windowManager.removeView(chatBarContainer)
                    }
                } catch (_: Throwable) {}
            }
        } catch (e: Throwable) {
            AppLogger.log("MascotOverlay onDestroy例外: ${e.message}")
        }
        AppLogger.log("MascotOverlayService: destroyed")
        super.onDestroy()
    }
}