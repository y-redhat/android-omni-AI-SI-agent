package com.example.aiagent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CodingSpaceActivity : ComponentActivity() {

    private val newTaskFlow = MutableStateFlow("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(applicationContext)
        BeamClient.init(this)

        val initialTask = intent.getStringExtra("EXTRA_CODING_TASK") ?: ""
        newTaskFlow.value = initialTask
        AppLogger.log("CodingSpaceActivity: 起動 task=${initialTask.take(60)}")

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xFF1E1E1E)
                ) {
                    CodingSpaceScreen(
                        taskFlow = newTaskFlow,
                        onClose = { finish() }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val task = intent?.getStringExtra("EXTRA_CODING_TASK") ?: ""
        if (task.isNotBlank()) {
            AppLogger.log("CodingSpaceActivity: 新タスク ${task.take(60)}")
            newTaskFlow.value = task
        }
    }
}

data class FileItem(val path: String, val isDirectory: Boolean, val size: Long)

@Composable
fun CodingSpaceScreen(taskFlow: StateFlow<String>, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val incomingTask by taskFlow.collectAsState()

    var logs by remember { mutableStateOf(listOf<String>()) }
    var files by remember { mutableStateOf(listOf<FileItem>()) }
    var inputText by remember { mutableStateOf("") }
    var isRunning by remember { mutableStateOf(false) }
    var currentJob by remember { mutableStateOf<Job?>(null) }
    var selectedFile by remember { mutableStateOf<FileItem?>(null) }
    var fileContent by remember { mutableStateOf("") }
    var showFileViewer by remember { mutableStateOf(false) }
    var showCloseConfirm by remember { mutableStateOf(false) }
    var pendingTermuxConfirmation by remember { mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null) }

    fun addLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.JAPANESE).format(Date())
        logs = logs + "[$ts] $msg"
    }

    fun refreshFiles() {
        val workDir = CodingAgent.workspaceDir(context)
        val result = mutableListOf<FileItem>()
        fun walk(dir: File, prefix: String) {
            dir.listFiles()?.sortedBy { it.name }?.forEach { f ->
                val rel = if (prefix.isEmpty()) f.name else "$prefix/${f.name}"
                result.add(FileItem(rel, f.isDirectory, f.length()))
                if (f.isDirectory) walk(f, rel)
            }
        }
        walk(workDir, "")
        files = result
    }

    fun startTask(task: String) {
        if (isRunning) return
        currentJob?.cancel()
        currentJob = scope.launch {
            isRunning = true
            addLog("=== タスク開始: 「${task.take(80)}」 ===")
            try {
                val result = CodingAgent.run(
                    context = context,
                    userText = task,
                    onLog = { log ->
                        addLog(log)
                        if (log.contains("write_file") || log.contains("完了")) refreshFiles()
                    },
                    confirmTermuxCommand = { request ->
                        val decision = CompletableDeferred<Boolean>()
                        withContext(Dispatchers.Main.immediate) {
                            pendingTermuxConfirmation = request to decision
                        }
                        try {
                            withTimeoutOrNull(120_000L) { decision.await() } ?: false
                        } finally {
                            withContext(Dispatchers.Main.immediate) {
                                if (pendingTermuxConfirmation?.second === decision) {
                                    pendingTermuxConfirmation = null
                                }
                            }
                        }
                    }
                )
                addLog("=== 完了 ===")
                addLog(result)
                refreshFiles()
            } catch (e: Throwable) {
                addLog("エラー: ${e.message}")
            } finally {
                isRunning = false
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshFiles()
        addLog("コーディングスペース起動 (workspace=${CodingAgent.workspaceDir(context).name})")
        if (!BeamClient.hasApiKey()) {
            addLog("⚠ Beam APIキーが未設定です。設定画面から設定してください。")
        }
    }

    LaunchedEffect(incomingTask) {
        if (incomingTask.isNotBlank()) {
            startTask(incomingTask)
        }
    }

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            try { listState.animateScrollToItem(logs.size - 1) } catch (_: Throwable) {}
        }
    }
    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("コーディングスペース", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color(0xFFD4D4D4))
                Text(
                    "Beam 1.0 / ${CodingAgent.workspaceDir(context).name}",
                    fontSize = 10.sp,
                    color = Color.Gray
                )
            }
            Row {
                Button(
                    onClick = { refreshFiles() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3C3C3C)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) { Text("更新", fontSize = 11.sp) }
                Spacer(Modifier.width(6.dp))
                Button(
                    onClick = { if (isRunning) showCloseConfirm = true else onClose() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3C3C3C)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) { Text("閉じる", fontSize = 11.sp) }
            }
        }

        Spacer(Modifier.height(8.dp))

        var filesExpanded by remember { mutableStateOf(true) }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            color = Color(0xFF252526)
        ) {
            Column(modifier = Modifier.padding(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { filesExpanded = !filesExpanded },
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("📁 ファイル (${files.size})", fontSize = 12.sp, color = Color(0xFF9CDCFE))
                    Text(if (filesExpanded) "▼" else "▶", fontSize = 10.sp, color = Color.Gray)
                }
                if (filesExpanded) {
                    if (files.isEmpty()) {
                        Text("（ファイルなし）", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(top = 4.dp))
                    } else {
                        files.take(20).forEach { f ->
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .clickable {
                                        if (!f.isDirectory) {
                                            selectedFile = f
                                            val file = File(CodingAgent.workspaceDir(context), f.path)
                                            fileContent = if (f.size > 100_000) {
                                                "（ファイルが大きすぎます: ${f.size}バイト）"
                                            } else {
                                                try { file.readText() } catch (_: Throwable) { "（読み込み失敗）" }
                                            }
                                            showFileViewer = true
                                        }
                                    }
                                    .padding(vertical = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    (if (f.isDirectory) "📂 " else "📄 ") + f.path,
                                    fontSize = 11.sp,
                                    color = Color(0xFFCCCCCC),
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.weight(1f)
                                )
                                if (!f.isDirectory) {
                                    Text("${f.size}B", fontSize = 10.sp, color = Color.Gray)
                                }
                            }
                        }
                        if (files.size > 20) {
                            Text("... 他 ${files.size - 20} 件", fontSize = 10.sp, color = Color.Gray, modifier = Modifier.padding(top = 2.dp))
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))

        Surface(
            modifier = Modifier.fillMaxWidth().weight(1f),
            shape = RoundedCornerShape(8.dp),
            color = Color(0xFF1E1E1E)
        ) {
            if (logs.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("ログはここに表示されます", fontSize = 12.sp, color = Color.Gray)
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(8.dp)
                ) {
                    items(logs) { log ->
                        Text(
                            log,
                            fontSize = 11.sp,
                            color = when {
                                log.contains("エラー") || log.contains("失敗") -> Color(0xFFFF6B6B)
                                log.contains("完了") || log.contains("成功") -> Color(0xFF51CF66)
                                log.contains("Iteration") -> Color(0xFFFFD93D)
                                log.contains("Beam応答") -> Color(0xFF9CDCFE)
                                log.contains("⚠") -> Color(0xFFFFD93D)
                                else -> Color(0xFFD4D4D4)
                            },
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 15.sp
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = inputText,
                onValueChange = { inputText = it },
                placeholder = { Text("新しいタスクを入力...", fontSize = 12.sp, color = Color.Gray) },
                modifier = Modifier.weight(1f),
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = Color(0xFFD4D4D4)),
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Color(0xFF252526),
                    unfocusedContainerColor = Color(0xFF252526),
                    focusedBorderColor = Color(0xFF5B6CF0),
                    unfocusedBorderColor = Color(0xFF3C3C3C)
                )
            )
            Spacer(Modifier.width(6.dp))
            Button(
                onClick = {
                    val task = inputText.trim()
                    if (task.isNotBlank()) {
                        inputText = ""
                        startTask(task)
                    }
                },
                enabled = !isRunning && inputText.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF5B6CF0)),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
            ) { Text(if (isRunning) "実行中" else "実行", fontSize = 12.sp) }
        }

        if (isRunning) {
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = Color(0xFF5B6CF0),
                trackColor = Color(0xFF3C3C3C)
            )
        }
    }
    if (showFileViewer && selectedFile != null) {
        Dialog(onDismissRequest = { showFileViewer = false }) {
            Surface(
                modifier = Modifier.fillMaxWidth().fillMaxHeight(0.8f),
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFF1E1E1E)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            selectedFile!!.path,
                            fontSize = 13.sp,
                            color = Color(0xFF9CDCFE),
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { showFileViewer = false }) {
                            Text("✕", fontSize = 14.sp, color = Color(0xFFD4D4D4))
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        shape = RoundedCornerShape(6.dp),
                        color = Color(0xFF252526)
                    ) {
                        Text(
                            text = fileContent,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFFD4D4D4),
                            modifier = Modifier
                                .padding(8.dp)
                                .verticalScroll(rememberScrollState())
                        )
                    }
                }
            }
        }
    }

    pendingTermuxConfirmation?.let { (request, decision) ->
        AlertDialog(
            onDismissRequest = {
                decision.complete(false)
                pendingTermuxConfirmation = null
            },
            title = { Text("Termuxコマンドの実行確認") },
            text = {
                Text(
                    request,
                    modifier = Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    decision.complete(true)
                    pendingTermuxConfirmation = null
                }) { Text("実行") }
            },
            dismissButton = {
                TextButton(onClick = {
                    decision.complete(false)
                    pendingTermuxConfirmation = null
                }) { Text("キャンセル") }
            }
        )
    }

    if (showCloseConfirm) {
        AlertDialog(
            onDismissRequest = { showCloseConfirm = false },
            title = { Text("タスク実行中", color = Color(0xFFD4D4D4)) },
            text = { Text("実行中のタスクをキャンセルして閉じますか？", color = Color(0xFFD4D4D4)) },
            confirmButton = {
                TextButton(onClick = {
                    currentJob?.cancel()
                    showCloseConfirm = false
                    onClose()
                }) { Text("キャンセルして閉じる", color = Color(0xFFFF6B6B)) }
            },
            dismissButton = {
                TextButton(onClick = { showCloseConfirm = false }) { Text("続ける", color = Color(0xFF51CF66)) }
            },
            containerColor = Color(0xFF252526)
        )
    }
}