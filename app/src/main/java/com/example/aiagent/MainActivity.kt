package com.example.aiagent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import android.view.accessibility.AccessibilityManager
import android.accessibilityservice.AccessibilityServiceInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var isReady by mutableStateOf(false)
    private var isLoading by mutableStateOf(false)
    private var statusMessage by mutableStateOf("音声認識モデルをチェックしています...")
    private var returningFromAccessibilitySettings = false

    private var showApiKeySetup by mutableStateOf(false)

    private val reqPerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        val audioGranted = perms[Manifest.permission.RECORD_AUDIO] ?: false
        val cameraGranted = perms[Manifest.permission.CAMERA] ?: false
        val notificationGranted = if (Build.VERSION.SDK_INT >= 33) {
            perms[Manifest.permission.POST_NOTIFICATIONS] ?: false
        } else true

        if (audioGranted && cameraGranted && notificationGranted) {
            runSetupFlow()
        } else {
            Toast.makeText(this, "必要な権限が付与されていません", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (returningFromAccessibilitySettings) {
            returningFromAccessibilitySettings = false
            if (isAccessibilityServiceEnabled()) {
                runSetupFlow()
            } else {
                isReady = false
                isLoading = false
                statusMessage = "アクセシビリティがまだ有効ではありません。設定後にもう一度開始してください。"
            }
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val accessibilityManager = getSystemService(AccessibilityManager::class.java)
        return accessibilityManager
            ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            ?.any { it.resolveInfo.serviceInfo.packageName == packageName } ?: false
    }

    private val overlayPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            startMascotOverlay()
            runSetupFlow()
        } else {
            Toast.makeText(this, "オーバーレイ表示権限が必要です", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val t0 = System.currentTimeMillis()
        AppLogger.init(applicationContext)
        Perf.load(applicationContext)
        AppLogger.log("===== MainActivity.onCreate =====")
        val t1 = System.currentTimeMillis()
        MistralClient.init(this)
        SarashinaClient.init(this)
        BeamClient.init(this)
        AppLogger.log("[PERF] MainActivity client initialization ${System.currentTimeMillis() - t1}ms")

        setContent {
            val selectedModel by AgentSettings.selectedModel.collectAsState()
            PopoTheme {
                PopoApp(
                    statusMessage = statusMessage,
                    isReady = isReady,
                    isLoading = isLoading,
                    isApiKeySetup = showApiKeySetup,
                    currentModel = selectedModel,
                    onSetup = { runSetupFlow() },
                    onStart = { checkAndStart() },
                    onSend = { sendPromptToService(it) },
                    onModelSelect = { AgentSettings.setModel(it) },
                    onKillAgent = { stopAgentService() },
                    onKeySaved = {
                        showApiKeySetup = false
                        runSetupFlow()
                    }
                )
            }
        }
        AppLogger.log("[PERF] MainActivity onCreate setup ${System.currentTimeMillis() - t0}ms")
        runSetupFlow()
    }

    // ---------------- セットアップフロー ----------------

    private fun runSetupFlow() {
        lifecycleScope.launch {
            isLoading = true

            val needed = mutableListOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.CAMERA
            )
            if (Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.POST_NOTIFICATIONS)

            val missing = needed.filter {
                ContextCompat.checkSelfPermission(this@MainActivity, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isNotEmpty()) {
                statusMessage = "マイク・カメラ・通知の権限を許可してください"
                reqPerms.launch(missing.toTypedArray())
                isLoading = false
                return@launch
            }

            if (!isAccessibilityServiceEnabled()) {
                statusMessage = "アクセシビリティを有効にしてください"
                isLoading = false
                returningFromAccessibilitySettings = true
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                return@launch
            }

            statusMessage = "アクセシビリティServiceの接続を確認中..."
            var connectionAttempts = 0
            while (AgentAccessibilityService.instance == null && connectionAttempts < 20) {
                delay(150)
                connectionAttempts++
            }
            if (AgentAccessibilityService.instance == null) {
                AppLogger.log("AccessibilityServiceはOS設定で有効ですが未接続です")
                statusMessage = "アクセシビリティは有効ですがService未接続です。設定を切り替えるか端末を再起動して再確認してください。"
                isLoading = false
                isReady = false
                return@launch
            }

            statusMessage = "音声認識モデルを確認中..."
            val sttOk = withContext(Dispatchers.IO) {
                ModelSetupManager.ensureSttModels(this@MainActivity) { msg ->
                    lifecycleScope.launch(Dispatchers.Main) {
                        statusMessage = msg
                    }
                }
            }
            if (!sttOk) {
                statusMessage = "STTモデル展開失敗"
                isLoading = false
                return@launch
            }

            if (!MistralClient.hasApiKey()) {
                statusMessage = "Groq APIキーが設定されていません"
                showApiKeySetup = true
                isLoading = false
                isReady = false
                return@launch
            }

            if (!Settings.canDrawOverlays(this@MainActivity)) {
                statusMessage = "「他のアプリの上に重ねて表示」を許可してください"
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                overlayPermLauncher.launch(intent)
                isLoading = false
                return@launch
            }

            // ★ MascotOverlayService 起動前に権限再確認
            lifecycleScope.launch {
                delay(1000)
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    AppLogger.log("overlay権限なし → MascotOverlayService 起動スキップ")
                    return@launch
                }
                if (ContextCompat.checkSelfPermission(
                        this@MainActivity, Manifest.permission.RECORD_AUDIO
                    ) != PackageManager.PERMISSION_GRANTED) {
                    AppLogger.log("RECORD_AUDIOなし → MascotOverlayService 起動スキップ")
                    return@launch
                }
                startMascotOverlay()
            }

            isLoading = false
            isReady = true
            statusMessage = "準備完了 (${AgentSettings.selectedModel.value})"
            val completionSpeechPref = "setup_completion_speech_sent"
            val completionSpeechPrefs = getSharedPreferences("agent_prefs", MODE_PRIVATE)
            if (!completionSpeechPrefs.getBoolean(completionSpeechPref, false)) {
                try {
                    val speechIntent = Intent(this@MainActivity, AgentService::class.java).apply {
                        putExtra("EXTRA_SPEAK_ONLY", "セットアップが終わったよ。いつでも話しかけてね。")
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(speechIntent)
                    } else {
                        startService(speechIntent)
                    }
                    completionSpeechPrefs.edit().putBoolean(completionSpeechPref, true).apply()
                } catch (e: Exception) {
                    AppLogger.log("セットアップ完了音声の送信失敗: ${e.stackTraceToString()}")
                }
            }
        }
    }

    // ---------------- サービス制御 ----------------

    private fun startMascotOverlay() {
        if (MascotOverlayService.isRunning) return
        try {
            val intent = Intent(this, MascotOverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            AppLogger.log("MascotOverlayService 起動指示送信")
        } catch (e: Throwable) {
            AppLogger.log("startMascotOverlay失敗: ${e.stackTraceToString().take(400)}")
        }
    }

    private fun stopMascotOverlay() {
        try {
            stopService(Intent(this, MascotOverlayService::class.java))
        } catch (e: Throwable) {
            AppLogger.log("stopMascotOverlay失敗: ${e.message}")
        }
    }

    private fun checkAndStart() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val allGranted = perms.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

        if (allGranted) {
            startAgentService()
            startMascotOverlay()
        } else {
            reqPerms.launch(perms.toTypedArray())
        }
    }

    private fun startAgentService() {
        try {
            val intent = Intent(this, AgentService::class.java)
            startForegroundService(intent)
            AppLogger.log("サービス起動を指示しました")
            Toast.makeText(this, "サービスを開始しました", Toast.LENGTH_SHORT).show()
        } catch (e: Throwable) {
            AppLogger.log("startAgentService失敗: ${e.stackTraceToString().take(400)}")
        }
    }

    private fun stopAgentService() {
        try {
            stopService(Intent(this, AgentService::class.java))
            stopMascotOverlay()
            AgentSettings.hideBubble()
            AgentSettings.setState(AgentState.IDLE)
            AppLogger.log("エージェントサービスを終了しました")
            Toast.makeText(this, "エージェントを終了しました", Toast.LENGTH_SHORT).show()
        } catch (e: Throwable) {
            AppLogger.log("stopAgentService失敗: ${e.message}")
        }
    }

    private fun sendPromptToService(prompt: String) {
        try {
            val intent = Intent(this, AgentService::class.java).apply {
                putExtra("EXTRA_PROMPT", prompt)
            }
            startForegroundService(intent)
            AppLogger.log("テスト指示送信: 「$prompt」")
        } catch (e: Throwable) {
            AppLogger.log("sendPrompt失敗: ${e.stackTraceToString().take(400)}")
        }
    }
}

// ============================================================
// APIキー 初回セットアップ画面
// ============================================================
@Composable
fun ApiKeySetupScreen(onKeySaved: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var keyInput by remember { mutableStateOf("") }
    var isValidating by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf("") }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFFF7F5F0)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text("Groq APIキーの初期設定", fontSize = 20.sp, style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(12.dp))

            Text(
                "AIエージェントの利用にはGroq APIキー(gsk_...)が必要です。公式サイトから無料取得して入力してください。",
                fontSize = 12.sp,
                color = Color.Gray
            )

            Spacer(modifier = Modifier.height(16.dp))

            Button(
                onClick = {
                    try {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://console.groq.com/keys"))
                        context.startActivity(intent)
                    } catch (e: Throwable) {
                        Toast.makeText(context, "ブラウザを開けませんでした", Toast.LENGTH_SHORT).show()
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF5B6CF0))
            ) {
                Text("Groq Consoleでキーを取得 (無料)")
            }


            OutlinedTextField(
                value = keyInput,
                onValueChange = {
                    keyInput = it
                    errorMsg = ""
                },
                label = { Text("Groq API Key (gsk_...)") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            if (errorMsg.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(errorMsg, color = Color(0xFFFF6B6B), fontSize = 12.sp)
            }

            Spacer(modifier = Modifier.height(24.dp))

            if (isValidating) {
                CircularProgressIndicator()
            } else {
                Button(
                    onClick = {
                        if (!keyInput.trim().startsWith("gsk_")) {
                            errorMsg = "キーは gsk_ で始まる必要があります"
                            return@Button
                        }
                        isValidating = true
                        scope.launch {
                            val res = MistralClient.validateKey(keyInput)
                            isValidating = false
                            if (res.isSuccess) {
                                SecureStore.setGroqKey(context, keyInput)
                                Toast.makeText(context, "APIキーを保存しました", Toast.LENGTH_SHORT).show()
                                onKeySaved()
                            } else {
                                errorMsg = res.exceptionOrNull()?.message ?: "検証失敗"
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Text("検証して保存")
                }
            }
        }
    }
}

// ============================================================
// 設定画面 (Fullscreen Settings Overlay)
// ============================================================
@Composable
fun SettingsScreen(
    currentModel: String,
    onModelSelect: (String) -> Unit,
    onClose: () -> Unit,
    onKillAgent: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var keyInput by remember { mutableStateOf(SecureStore.getGroqKey(context)) }
    var isValidating by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }

    val listeningMode by AgentSettings.listeningMode.collectAsState()

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFFF7F5F0)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("設定", fontSize = 20.sp, style = MaterialTheme.typography.titleMedium)
                IconButton(onClick = onClose) {
                    Text("❌", fontSize = 16.sp)
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // API キー設定セクション
            Text("Groq API キー", fontSize = 12.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(4.dp))
            OutlinedTextField(
                value = keyInput,
                onValueChange = { keyInput = it },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (statusText.isNotBlank()) {
                    Text(statusText, fontSize = 11.sp, color = Color(0xFF5B6CF0))
                } else {
                    Spacer(modifier = Modifier.width(1.dp))
                }
                Button(
                    onClick = {
                        isValidating = true
                        scope.launch {
                            val res = MistralClient.validateKey(keyInput)
                            isValidating = false
                            if (res.isSuccess) {
                                SecureStore.setGroqKey(context, keyInput)
                                statusText = "保存完了"
                            } else {
                                statusText = res.exceptionOrNull()?.message ?: "エラー"
                            }
                        }
                    },
                    enabled = !isValidating
                ) {
                    Text(if (isValidating) "検証中..." else "キー更新", fontSize = 12.sp)
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Sarashina API キーセクション
            Text("Sarashina API キー（任意 / 第1優先）", fontSize = 12.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(4.dp))
            var sarashinaKeyInput by remember {
                mutableStateOf(SecureStore.getSarashinaKey(context))
            }
            OutlinedTextField(
                value = sarashinaKeyInput,
                onValueChange = { sarashinaKeyInput = it },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                placeholder = { Text("未設定の場合は Groq のみで動作", fontSize = 11.sp) },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Button(onClick = {
                    SecureStore.setSarashinaKey(context, sarashinaKeyInput)
                    Toast.makeText(context, "Sarashina キーを保存しました", Toast.LENGTH_SHORT).show()
                }) {
                    Text("キー保存", fontSize = 12.sp)
                }
                Spacer(modifier = Modifier.width(8.dp))
                OutlinedButton(onClick = {
                    SecureStore.setSarashinaKey(context, "")
                    sarashinaKeyInput = ""
                    Toast.makeText(context, "Sarashina キーをクリアしました", Toast.LENGTH_SHORT).show()
                }) {
                    Text("クリア", fontSize = 12.sp)
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "※ Sarashina3-mini / nano を優先使用します。未設定や通信エラー・タイムアウト時は全自動で Groq API へフォールバックします。",
                fontSize = 10.sp,
                color = Color(0xFF5B6CF0),
                lineHeight = 14.sp
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Beam APIキーセクション
            Text("Beam 1.0 API キー（コーディング用）", fontSize = 12.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(4.dp))
            var beamKeyInput by remember { mutableStateOf(BeamClient.getApiKey()) }
            OutlinedTextField(
                value = beamKeyInput,
                onValueChange = { beamKeyInput = it },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                placeholder = { Text("未設定の場合コーディング機能は無効", fontSize = 11.sp) },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Button(onClick = {
                    BeamClient.setApiKey(beamKeyInput)
                    Toast.makeText(context, "Beamキーを保存", Toast.LENGTH_SHORT).show()
                }) {
                    Text("保存", fontSize = 12.sp)
                }
                Spacer(modifier = Modifier.width(8.dp))
                OutlinedButton(onClick = {
                    BeamClient.setApiKey("")
                    beamKeyInput = ""
                    Toast.makeText(context, "Beamキーをクリア", Toast.LENGTH_SHORT).show()
                }) {
                    Text("クリア", fontSize = 12.sp)
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "エンドポイント: ${BeamClient.getEndpoint()}",
                fontSize = 10.sp,
                color = Color(0xFF5B6CF0)
            )

            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    try {
                        val intent = Intent(context, CodingSpaceActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                    } catch (e: Throwable) {
                        Toast.makeText(context, "コーディングスペース起動失敗", Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("コーディングスペースを手動で開く", fontSize = 12.sp)
            }


            Spacer(modifier = Modifier.height(16.dp))

            // 聞き取りモードセクション
            Text("聞き取りモード", fontSize = 12.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(8.dp))

            ModeCard(
                title = "ウェイクワード",
                desc = "「ねえポポ」で15秒だけ受け付ける",
                selected = listeningMode == ListeningMode.WAKE_WORD,
                onClick = {
                    AgentSettings.setListeningMode(ListeningMode.WAKE_WORD)
                    AgentSettings.saveListeningMode(context, ListeningMode.WAKE_WORD)
                }
            )
            ModeCard(
                title = "常時",
                desc = "ずっと聞き取り、話しかけたらすぐ反応",
                selected = listeningMode == ListeningMode.ALWAYS_ON,
                onClick = {
                    AgentSettings.setListeningMode(ListeningMode.ALWAYS_ON)
                    AgentSettings.saveListeningMode(context, ListeningMode.ALWAYS_ON)
                }
            )
            ModeCard(
                title = "ミュート",
                desc = "一切反応しない",
                selected = listeningMode == ListeningMode.MUTED,
                onClick = {
                    AgentSettings.setListeningMode(ListeningMode.MUTED)
                    AgentSettings.saveListeningMode(context, ListeningMode.MUTED)
                }
            )

            Spacer(modifier = Modifier.height(16.dp))

            // 通知読み上げ
            Text("通知読み上げ", fontSize = 12.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(8.dp))

            OutlinedButton(
                onClick = {
                    try {
                        val intent = Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    } catch (e: Throwable) {
                        Toast.makeText(context, "設定画面を開けませんでした", Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("通知アクセス設定を開く", fontSize = 12.sp)
            }

            // アプリごとの許可リスト
            Spacer(modifier = Modifier.height(8.dp))
            Text("アプリごとの許可（上位10件）", fontSize = 11.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(4.dp))

            val topApps = remember { AppRegistry.getTopApps(10) }
            if (topApps.isEmpty()) {
                Text("アプリ一覧を読み込み中...", fontSize = 11.sp, color = Color.Gray)
            } else {
                topApps.forEach { app ->
                    NotifAppCard(
                        label = app.label,
                        packageName = app.packageName,
                        context = context
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            Text("エージェント実行方式", fontSize = 12.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(8.dp))
            var agentLoopV2Enabled by remember {
                mutableStateOf(AgentSettings.isAgentLoopV2Enabled(context))
            }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = if (agentLoopV2Enabled) Color(0xFFEEF0FF) else Color.White,
                border = androidx.compose.foundation.BorderStroke(
                    1.dp,
                    if (agentLoopV2Enabled) Color(0xFF5B6CF0) else Color(0xFFEBE7DE)
                )
            ) {
                Row(
                    modifier = Modifier.padding(12.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (agentLoopV2Enabled) "新しいツールループ（有効）" else "従来の実行経路",
                            fontSize = 14.sp,
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            "Groq選択時は既存ツール・LINE・スキルを新ループで実行します。Sarashina選択時やGroqキー未設定時は従来経路です。OFFでいつでも戻せます。",
                            fontSize = 11.sp,
                            color = Color.Gray
                        )
                    }
                    Switch(
                        checked = agentLoopV2Enabled,
                        onCheckedChange = { enabled ->
                            AgentSettings.setAgentLoopV2Enabled(context, enabled)
                            agentLoopV2Enabled = enabled
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            var forceLightMode by remember { mutableStateOf(Perf.forceLight) }
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("軽量モード", fontSize = 14.sp, style = MaterialTheme.typography.titleSmall)
                    Text("省電力・高温・メモリ不足時は操作ステップを自動で少なくします。", fontSize = 11.sp, color = Color.Gray)
                }
                Switch(
                    checked = forceLightMode,
                    onCheckedChange = {
                        forceLightMode = it
                        Perf.setForceLight(context, it)
                    }
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            Text("AI モデル", fontSize = 12.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(8.dp))

            ModelCard(
                modelId = "sarashina/sarashina3-mini",
                desc = "和製・国産 LLM (Sarashina AI)",
                badge = "国産 / JP",
                isSelected = currentModel == "sarashina/sarashina3-mini",
                onClick = { onModelSelect("sarashina/sarashina3-mini") }
            )

            ModelCard(
                modelId = "openai/gpt-oss-20b",
                desc = "Groq 高速モデル、日常用途に最適",
                badge = "Groq FAST",
                isSelected = currentModel == "openai/gpt-oss-20b",
                onClick = { onModelSelect("openai/gpt-oss-20b") }
            )

            ModelCard(
                modelId = "openai/gpt-oss-120b",
                desc = "Groq 高精度モデル、複雑タスク向け",
                badge = "SMART",
                isSelected = currentModel == "openai/gpt-oss-120b",
                onClick = { onModelSelect("openai/gpt-oss-120b") }
            )

            ModelCard(
                modelId = "qwen/qwen3.8-27b",
                desc = "日本語・多言語・画像入力対応",
                badge = "Groq Vision",
                isSelected = currentModel == "qwen/qwen3.8-27b",
                onClick = { onModelSelect("qwen/qwen3.8-27b") }
            )

            Spacer(modifier = Modifier.height(20.dp))
            Text("送信位置校正（Vision非対応端末用）", fontSize = 12.sp, color = Color.Gray)
            Text("送信ボタン中央の画面上の位置を比率で保存します。", fontSize = 10.sp, color = Color.Gray)
            val metrics = context.resources.displayMetrics
            val orientation = context.resources.configuration.orientation
            val fontScaleBucket = (context.resources.configuration.fontScale * 10).toInt()
            val calibrationStore = remember { com.example.aiagent.linealpha.send.CalibrationStore(context) }
            var calibrationX by remember { mutableStateOf(0.94f) }
            var calibrationY by remember { mutableStateOf(0.92f) }
            var calibrationStatus by remember { mutableStateOf("") }
            LaunchedEffect(metrics.widthPixels, metrics.heightPixels, orientation, fontScaleBucket) {
                calibrationStore.load(
                    orientation, metrics.widthPixels, metrics.heightPixels, fontScaleBucket
                )?.let { saved ->
                    calibrationX = saved.xRatio
                    calibrationY = saved.yRatio
                }
            }
            Text("X ${(calibrationX * 100).toInt()}%", fontSize = 11.sp)
            Slider(value = calibrationX, onValueChange = { calibrationX = it }, valueRange = 0.1f..1f)
            Text("Y ${(calibrationY * 100).toInt()}%", fontSize = 11.sp)
            Slider(value = calibrationY, onValueChange = { calibrationY = it }, valueRange = 0.1f..1f)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = {
                    scope.launch {
                        runCatching {
                            calibrationStore.save(
                                orientation,
                                metrics.widthPixels,
                                metrics.heightPixels,
                                fontScaleBucket,
                                calibrationX * metrics.widthPixels,
                                calibrationY * metrics.heightPixels
                            )
                        }.onSuccess { calibrationStatus = "校正値を保存しました" }
                            .onFailure { calibrationStatus = "校正値を保存できませんでした" }
                    }
                }) {
                    Text("送信位置を保存", fontSize = 12.sp)
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(calibrationStatus, fontSize = 10.sp, color = Color.Gray)
            }

            Spacer(modifier = Modifier.height(16.dp))
            Text("LINE画面学習データ", fontSize = 12.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(4.dp))

            // ★ 学習機能のオンオフ
            var learningEnabled by remember { mutableStateOf(com.example.aiagent.LineViewIdLearner.isLearningEnabled(context)) }
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("トーク一覧IDの自動学習", fontSize = 13.sp)
                    Text("ONにするとトーク行を自動特定。失敗時はテキスト検索へフォールバックします。", fontSize = 10.sp, color = Color.Gray)
                }
                Switch(
                    checked = learningEnabled,
                    onCheckedChange = {
                        learningEnabled = it
                        com.example.aiagent.LineViewIdLearner.setLearningEnabled(context, it)
                        Toast.makeText(context, if (it) "学習を有効化しました" else "学習を無効化しました", Toast.LENGTH_SHORT).show()
                    }
                )
            }

            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "LINEのトーク一覧から学習したリソースIDを消去します。LINEアップデート後にトークが開けなくなった場合に使用してください。",
                fontSize = 10.sp,
                color = Color.Gray,
                lineHeight = 14.sp
            )
            Spacer(modifier = Modifier.height(8.dp))
            var resetStatus by remember { mutableStateOf("") }
            val currentLearnedId = remember { com.example.aiagent.LineViewIdLearner.getLearnedRowId(context) }
            if (currentLearnedId != null) {
                Text("現在の学習ID: $currentLearnedId", fontSize = 10.sp, color = Color(0xFF5B6CF0), lineHeight = 14.sp)
                Spacer(modifier = Modifier.height(4.dp))
            } else {
                Text("学習データなし（次回のトーク操作で自動学習します）", fontSize = 10.sp, color = Color.Gray)
                Spacer(modifier = Modifier.height(4.dp))
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        val ok = com.example.aiagent.LineViewIdLearner.reset(context)
                        resetStatus = if (ok) "リセット完了" else "リセット失敗"
                        Toast.makeText(context, if (ok) "LINE学習データをリセットしました。" else "リセットに失敗しました", Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC9564C)),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("学習データをリセット", fontSize = 12.sp)
                }
                if (resetStatus.isNotBlank()) {
                    Text(resetStatus, fontSize = 11.sp, color = Color(0xFF5B6CF0))
                }
            }
            Spacer(modifier = Modifier.height(16.dp))


            Text("LINE 自動返信（α実験機能）", fontSize = 12.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(8.dp))

            val alphaGate = remember { com.example.aiagent.linealpha.AlphaFeatureGate(context) }
            var alphaEnabled by remember { mutableStateOf(alphaGate.isLineAlphaEnabled()) }
            var emergencyStopped by remember { mutableStateOf(alphaGate.isEmergencyStopped()) }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = if (alphaEnabled) Color(0xFFFFEEEE) else Color.White,
                border = androidx.compose.foundation.BorderStroke(
                    1.dp,
                    if (alphaEnabled) Color(0xFFC9564C) else Color(0xFFEBE7DE)
                )
            ) {
                Row(
                    modifier = Modifier.padding(12.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (alphaEnabled) "有効（誤爆・連投にご注意）" else "無効（安全）",
                            fontSize = 14.sp,
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            if (emergencyStopped) "緊急停止中です。手動解除まで自動返信は無効です。"
                            else "LINE通知受信時に会話文脈を解析して自動返信を試みます。",
                            fontSize = 11.sp,
                            color = Color.Gray
                        )
                    }
                    Switch(
                        checked = alphaEnabled,
                        onCheckedChange = {
                            val accepted = alphaGate.setLineAlphaEnabled(it)
                            alphaEnabled = alphaGate.isLineAlphaEnabled()
                            emergencyStopped = alphaGate.isEmergencyStopped()
                            if (it && !accepted) {
                                Toast.makeText(
                                    context,
                                    "手動で緊急停止を解除するまで再有効化できません",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    )
                }
            }

            OutlinedButton(
                onClick = {
                    if (emergencyStopped) {
                        alphaGate.clearEmergencyStop()
                        emergencyStopped = alphaGate.isEmergencyStopped()
                        Toast.makeText(context, "緊急停止を解除しました", Toast.LENGTH_SHORT).show()
                    } else {
                        alphaGate.emergencyStop()
                        emergencyStopped = true
                        alphaEnabled = false
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (emergencyStopped) "緊急停止を手動解除" else "LINE自動返信を緊急停止")
            }

            Spacer(modifier = Modifier.height(16.dp))
            Text("トークごとの返信制御", fontSize = 12.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(8.dp))

            // ★ val から var に変更（画面更新のため）
            var perConvMode by remember { mutableStateOf(com.example.aiagent.linealpha.PerConversationGate.getMode(context)) }
            var perConvList by remember { mutableStateOf(com.example.aiagent.linealpha.PerConversationGate.getList(context)) }
            var newConvName by remember { mutableStateOf("") }

            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = perConvMode == "all",
                    onClick = {
                        com.example.aiagent.linealpha.PerConversationGate.setMode(context, "all")
                        perConvMode = "all"
                    },
                    label = { Text("全トーク", fontSize = 11.sp) }
                )
                Spacer(modifier = Modifier.width(6.dp))
                FilterChip(
                    selected = perConvMode == "whitelist",
                    onClick = {
                        com.example.aiagent.linealpha.PerConversationGate.setMode(context, "whitelist")
                        perConvMode = "whitelist"
                    },
                    label = { Text("許可リストのみ", fontSize = 11.sp) }
                )
                Spacer(modifier = Modifier.width(6.dp))
                FilterChip(
                    selected = perConvMode == "blacklist",
                    onClick = {
                        com.example.aiagent.linealpha.PerConversationGate.setMode(context, "blacklist")
                        perConvMode = "blacklist"
                    },
                    label = { Text("拒否リスト以外", fontSize = 11.sp) }
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // ★ 追加：トーク名の入力欄と追加ボタン
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = newConvName,
                    onValueChange = { newConvName = it },
                    placeholder = { Text("トーク名（例: 山田さん）", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = {
                        val name = newConvName.trim()
                        if (name.isNotBlank()) {
                            com.example.aiagent.linealpha.PerConversationGate.addTo(context, name)
                            perConvList = com.example.aiagent.linealpha.PerConversationGate.getList(context)
                            newConvName = ""
                            Toast.makeText(context, "${name} を追加しました", Toast.LENGTH_SHORT).show()
                        }
                    },
                    enabled = newConvName.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF5B6CF0))
                ) {
                    Text("追加", fontSize = 12.sp)
                }
            }

            // ★ 追加：登録済みリストの表示と削除ボタン
            if (perConvList.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text("登録中のトーク:", fontSize = 11.sp, color = Color.Gray)
                perConvList.forEach { name ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .background(Color.White, RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(name, fontSize = 13.sp, color = Color(0xFF1A1A1A))
                        TextButton(
                            onClick = {
                                com.example.aiagent.linealpha.PerConversationGate.removeFrom(context, name)
                                perConvList = com.example.aiagent.linealpha.PerConversationGate.getList(context)
                            }
                        ) {
                            Text("削除", fontSize = 11.sp, color = Color(0xFFC9564C))
                        }
                    }
                }
            } else {
                Spacer(modifier = Modifier.height(4.dp))
                Text("現在登録されているトークはありません。", fontSize = 11.sp, color = Color.Gray)
            }

            Spacer(modifier = Modifier.height(16.dp))
            Text("画像Vision解析（read_screen）", fontSize = 12.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(8.dp))

            var visionScreenState by remember { mutableStateOf(context.getSharedPreferences("agent_prefs", android.content.Context.MODE_PRIVATE).getBoolean("vision_screen_enabled", false)) }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = if (visionScreenState) Color(0xFFEEF0FF) else Color.White,
                border = androidx.compose.foundation.BorderStroke(
                    1.dp,
                    if (visionScreenState) Color(0xFF5B6CF0) else Color(0xFFEBE7DE)
                )
            ) {
                Row(
                    modifier = Modifier.padding(12.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (visionScreenState) "有効（画面をAIが解析します）" else "無効（安全）",
                            fontSize = 14.sp,
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            "read_screen 実行時にスクリーンショットを外部AIに送信して内容を読み取ります。",
                            fontSize = 11.sp,
                            color = Color.Gray
                        )
                    }
                    Switch(
                        checked = visionScreenState,
                        onCheckedChange = { checked ->
                            visionScreenState = checked
                            context.getSharedPreferences("agent_prefs", android.content.Context.MODE_PRIVATE)
                                .edit().putBoolean("vision_screen_enabled", checked).apply()
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Spacer(modifier = Modifier.height(16.dp))
            Text("汎用画面操作AI（試験機能）", fontSize = 12.sp, color = Color.Gray)
            Spacer(modifier = Modifier.height(8.dp))

            var visionEnabled by remember { mutableStateOf(com.example.aiagent.vision.VisionSettings.isEnabled(context)) }
            var visionConsented by remember { mutableStateOf(com.example.aiagent.vision.VisionSettings.hasConsented(context)) }
            var showConsentDialog by remember { mutableStateOf(false) }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = if (visionEnabled) Color(0xFFFFF3E0) else Color.White,
                border = androidx.compose.foundation.BorderStroke(
                    1.dp,
                    if (visionEnabled) Color(0xFFC98A2B) else Color(0xFFEBE7DE)
                )
            ) {
                Row(
                    modifier = Modifier.padding(12.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (visionEnabled) "有効（画面が外部AIに送信されます）" else "無効（安全）",
                            fontSize = 14.sp,
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            "通常ツールで失敗した時、画面を見ながらAIが自律操作します。",
                            fontSize = 11.sp,
                            color = Color.Gray
                        )
                    }
                    Switch(
                        checked = visionEnabled,
                        onCheckedChange = { checked ->
                            if (checked && !visionConsented) {
                                showConsentDialog = true
                            } else {
                                com.example.aiagent.vision.VisionSettings.setEnabled(context, checked)
                                visionEnabled = checked
                            }
                        }
                    )
                }
            }

            if (showConsentDialog) {
                AlertDialog(
                    onDismissRequest = { showConsentDialog = false },
                    title = { Text("注意事項") },
                    text = {
                        Text(
                            "この機能を有効にすると、操作対象アプリの画面全体" +
                            "（スクリーンショット）が外部のAIサービス（Groq）に送信されます。\n\n" +
                            "・個人情報、パスワード、メッセージ内容が含まれる可能性があります\n" +
                            "・既定で銀行・決済・設定アプリはブロックしています\n" +
                            "・ブロックリストは下から追加できます\n\n" +
                            "同意してよろしいですか？",
                            fontSize = 12.sp
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            com.example.aiagent.vision.VisionSettings.setConsented(context, true)
                            com.example.aiagent.vision.VisionSettings.setEnabled(context, true)
                            visionConsented = true
                            visionEnabled = true
                            showConsentDialog = false
                        }) { Text("同意して有効化", color = Color(0xFFC98A2B)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { showConsentDialog = false }) { Text("キャンセル") }
                    }
                )
            }

            if (visionEnabled) {
                Spacer(modifier = Modifier.height(8.dp))
                Text("ブロック対象アプリ", fontSize = 11.sp, color = Color.Gray)
                val blocked = remember { mutableStateOf(com.example.aiagent.vision.VisionSettings.getBlockedApps(context)) }
                blocked.value.forEach { pkg ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(pkg, fontSize = 10.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            com.example.aiagent.vision.VisionSettings.removeBlockedApp(context, pkg)
                            blocked.value = com.example.aiagent.vision.VisionSettings.getBlockedApps(context)
                        }) { Text("解除", fontSize = 10.sp) }
                    }
                }
                var newPkg by remember { mutableStateOf("") }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newPkg, onValueChange = { newPkg = it },
                        placeholder = { Text("com.example.app", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(6.dp))
                    Button(
                        onClick = {
                            if (newPkg.isNotBlank()) {
                                com.example.aiagent.vision.VisionSettings.addBlockedApp(context, newPkg.trim())
                                blocked.value = com.example.aiagent.vision.VisionSettings.getBlockedApps(context)
                                newPkg = ""
                            }
                        },
                        enabled = newPkg.isNotBlank()
                    ) { Text("追加", fontSize = 11.sp) }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            Spacer(modifier = Modifier.height(24.dp))

            Button(
                onClick = onKillAgent,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC9564C)),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Text("エージェントを終了", color = Color.White)
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
fun ModeCard(
    title: String,
    desc: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clickable { onClick() },
        shape = RoundedCornerShape(12.dp),
        color = if (selected) Color(0xFFEEF0FF) else Color.White,
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            if (selected) Color(0xFF5B6CF0) else Color(0xFFEBE7DE)
        )
    ) {
        Row(
            modifier = Modifier
                .padding(12.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(selected = selected, onClick = onClick)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, fontSize = 14.sp, style = MaterialTheme.typography.titleSmall)
                Text(desc, fontSize = 11.sp, color = Color.Gray)
            }
        }
    }
}

@Composable
fun ModelCard(
    modelId: String,
    desc: String,
    badge: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clickable { onClick() },
        shape = RoundedCornerShape(12.dp),
        color = if (isSelected) Color(0xFFEEF0FF) else Color.White,
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            if (isSelected) Color(0xFF5B6CF0) else Color(0xFFEBE7DE)
        )
    ) {
        Row(
            modifier = Modifier
                .padding(16.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(selected = isSelected, onClick = onClick)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(modelId, fontSize = 14.sp, style = MaterialTheme.typography.titleSmall)
                Text(desc, fontSize = 11.sp, color = Color.Gray)
            }
            Surface(
                shape = RoundedCornerShape(100.dp),
                color = Color(0xFFF7F5F0)
            ) {
                Text(
                    text = badge,
                    fontSize = 10.sp,
                    color = Color(0xFF5B6CF0),
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }
}

// ============================================================
// 通知アプリ許可カード
// ============================================================
@Composable
fun NotifAppCard(
    label: String,
    packageName: String,
    context: android.content.Context
) {
    key(packageName) {
    var read by remember { mutableStateOf(NotifSettings.isReadAllowed(context, packageName)) }
    var sum by remember { mutableStateOf(NotifSettings.isSummarizeAllowed(context, packageName)) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        shape = RoundedCornerShape(8.dp),
        color = Color.White,
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFEBE7DE))
    ) {
        Column(Modifier.padding(10.dp)) {
            Text(
                label,
                fontSize = 13.sp,
                style = MaterialTheme.typography.titleSmall
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("読み上げ", fontSize = 11.sp, modifier = Modifier.weight(1f))
                Switch(
                    checked = read,
                    onCheckedChange = {
                        read = it
                        NotifSettings.setReadAllowed(context, packageName, it)
                    }
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("AIで要約", fontSize = 11.sp, modifier = Modifier.weight(1f))
                Switch(
                    checked = sum,
                    onCheckedChange = {
                        sum = it
                        NotifSettings.setSummarizeAllowed(context, packageName, it)
                    },
                    enabled = read
                )
            }
    }
        }
    }
}