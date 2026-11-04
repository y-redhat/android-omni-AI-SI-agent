package com.example.aiagent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val PopoInk = Color(0xFF292B33)
private val PopoMuted = Color(0xFF777B86)
private val PopoCanvas = Color(0xFFF6F7FB)
private val PopoBlue = Color(0xFF6374E8)
private val PopoLine = Color(0xFFE7E9F0)

@Composable
fun PopoTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = androidx.compose.material3.lightColorScheme(
            primary = PopoBlue,
            onPrimary = Color.White,
            background = PopoCanvas,
            surface = Color.White,
            onSurface = PopoInk,
            onBackground = PopoInk,
            outline = PopoLine
        ),
        content = content
    )
}

@Composable
fun PopoApp(
    statusMessage: String,
    isReady: Boolean,
    isLoading: Boolean,
    isApiKeySetup: Boolean,
    currentModel: String,
    onSetup: () -> Unit,
    onStart: () -> Unit,
    onSend: (String) -> Unit,
    onModelSelect: (String) -> Unit,
    onKillAgent: () -> Unit,
    onKeySaved: () -> Unit
) {
    if (isApiKeySetup) {
        ApiKeySetupScreen(onKeySaved)
        return
    }

    var destination by remember { mutableStateOf(Destination.CHAT) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    BackHandler(enabled = destination != Destination.CHAT || drawerState.isOpen) {
        if (drawerState.isOpen) scope.launch { drawerState.close() }
        else destination = Destination.CHAT
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            Column(
                modifier = Modifier.fillMaxSize().background(Color.White).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("POPO", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("会話と操作のアシスタント", color = PopoMuted, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(18.dp))
                enumValues<Destination>().forEach { item ->
                    NavigationDrawerItem(
                        label = { Text(item.title) },
                        selected = destination == item,
                        onClick = {
                            destination = item
                            scope.launch { drawerState.close() }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Spacer(Modifier.weight(1f))
                Text("Android 標準音声読み上げを使用", color = PopoMuted, style = MaterialTheme.typography.bodySmall)
            }
        }
    ) {
        var consoleOpen by remember { mutableStateOf(false) }
        Scaffold(
            contentWindowInsets = WindowInsets.navigationBars,
            containerColor = PopoCanvas,
            topBar = {
                Row(
                    modifier = Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { scope.launch { drawerState.open() } }) {
                        Text("☰", color = PopoInk, fontSize = 21.sp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(destination.title, fontWeight = FontWeight.SemiBold, color = PopoInk)
                        Text(statusMessage, color = PopoMuted, fontSize = 11.sp, maxLines = 1)
                    }
                    TextButton(onClick = { consoleOpen = true }) { Text("ログ") }
                }
            }
        ) { padding ->
            when (destination) {
                Destination.CHAT -> ChatPage(
                    modifier = Modifier.padding(padding),
                    statusMessage = statusMessage,
                    isReady = isReady,
                    isLoading = isLoading,
                    onSetup = onSetup,
                    onStart = onStart,
                    onSend = onSend
                )
                Destination.SKILLS -> SkillsPage(Modifier.padding(padding))
                Destination.MEMOS -> FilesPage(
                    modifier = Modifier.padding(padding),
                    title = "メモ",
                    loadFiles = { MemoStore.listAll(it) }
                )
                Destination.DIARY -> FilesPage(
                    modifier = Modifier.padding(padding),
                    title = "日記",
                    loadFiles = { DiaryWriter.listDiaries(it) }
                )
                Destination.TRANSLATE -> TranslatePage(
                    modifier = Modifier.padding(padding),
                    onTranslate = onSend
                )
                Destination.SETTINGS -> SettingsScreen(
                    currentModel = currentModel,
                    onModelSelect = onModelSelect,
                    onClose = { destination = Destination.CHAT },
                    onKillAgent = {
                        onKillAgent()
                        destination = Destination.CHAT
                    }
                )
            }
        }
        if (consoleOpen) ConsoleSheet(onDismiss = { consoleOpen = false })
    }
}

private enum class Destination(val title: String) {
    CHAT("チャット"),
    SKILLS("スキル"),
    MEMOS("メモ"),
    DIARY("日記"),
    TRANSLATE("翻訳"),
    SETTINGS("設定")
}

@Composable
private fun ChatPage(
    modifier: Modifier,
    statusMessage: String,
    isReady: Boolean,
    isLoading: Boolean,
    onSetup: () -> Unit,
    onStart: () -> Unit,
    onSend: (String) -> Unit
) {
    val messages by ChatStore.messages.collectAsState()
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }

    Column(modifier.fillMaxSize().imePadding()) {
        if (!isReady || isLoading) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(if (isReady) "準備できたよ" else "セットアップが必要です", fontWeight = FontWeight.SemiBold)
                        Text(statusMessage, color = PopoMuted, style = MaterialTheme.typography.bodySmall)
                    }
                    if (isLoading) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    else Button(onClick = if (isReady) onStart else onSetup, enabled = !isLoading) {
                        Text(if (isReady) "起動" else "設定")
                    }
                }
            }
        }

        if (messages.isEmpty()) {
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("こんにちは、ポポだよ", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Text("話しかけるか、下の欄にメッセージを入力してね。", color = PopoMuted)
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                state = listState,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(messages, key = { it.id }) { message ->
                    MessageBubble(message)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("ポポに話しかける…") },
                shape = RoundedCornerShape(24.dp),
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    val text = input.trim()
                    if (text.isNotEmpty() && isReady && !isLoading) {
                        onSend(text)
                        input = ""
                        keyboard?.hide()
                    }
                }),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = PopoCanvas,
                    unfocusedContainerColor = PopoCanvas,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent
                )
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    val text = input.trim()
                    if (text.isNotEmpty()) {
                        onSend(text)
                        input = ""
                        keyboard?.hide()
                    }
                },
                enabled = input.isNotBlank() && isReady && !isLoading,
                modifier = Modifier.size(50.dp),
                shape = CircleShape,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)
            ) { Text("↑", fontSize = 22.sp) }
        }
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    val fromUser = message.role == ChatRole.USER
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (fromUser) Arrangement.End else Arrangement.Start
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(0.88f),
            horizontalAlignment = if (fromUser) Alignment.End else Alignment.Start
        ) {
            Surface(
                color = if (fromUser) Color(0xFFE9ECFF) else Color.White,
                shape = RoundedCornerShape(
                    topStart = 18.dp, topEnd = 18.dp,
                    bottomStart = if (fromUser) 18.dp else 5.dp,
                    bottomEnd = if (fromUser) 5.dp else 18.dp
                )
            ) {
                Text(message.text, modifier = Modifier.padding(horizontal = 15.dp, vertical = 12.dp), color = PopoInk)
            }
            if (!fromUser && message.steps.isNotEmpty()) {
                Spacer(Modifier.height(5.dp))
                Text(
                    message.steps.joinToString("  ·  "),
                    modifier = Modifier.padding(horizontal = 8.dp),
                    color = PopoMuted,
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
    }
}

@Composable
private fun SkillsPage(modifier: Modifier) {
    val context = LocalContext.current
    var skills by remember { mutableStateOf<List<SkillStore.Skill>>(emptyList()) }
    LaunchedEffect(Unit) { skills = withContext(Dispatchers.IO) { SkillStore.all(context) } }
    if (skills.isEmpty()) {
        EmptyPage(modifier, "まだスキルはありません", "操作が成功したら、会話から手順を登録できます。")
    } else {
        LazyColumn(modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
            items(skills, key = { it.name }) { skill ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    colors = CardDefaults.cardColors(containerColor = Color.White)
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text(skill.name, fontWeight = FontWeight.SemiBold)
                        Text(skill.description, color = PopoMuted, modifier = Modifier.padding(top = 5.dp))
                        Text(
                            "使用 ${skill.uses} 回・失敗 ${skill.fails} 回  |  ${skill.steps.size} 手順",
                            color = PopoMuted,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FilesPage(modifier: Modifier, title: String, loadFiles: (android.content.Context) -> List<File>) {
    val context = LocalContext.current
    var files by remember(title) { mutableStateOf<List<File>>(emptyList()) }
    var selected by remember(title) { mutableStateOf<File?>(null) }
    var content by remember(title) { mutableStateOf("") }
    LaunchedEffect(title) {
        files = withContext(Dispatchers.IO) { loadFiles(context).take(100).sortedByDescending { it.lastModified() } }
    }
    selected?.let { file ->
        Column(modifier.fillMaxSize().padding(16.dp)) {
            TextButton(onClick = { selected = null; content = "" }) { Text("← 一覧へ戻る") }
            Text(file.nameWithoutExtension, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(content, modifier = Modifier.padding(top = 12.dp), color = PopoInk)
        }
    } ?: if (files.isEmpty()) {
        EmptyPage(modifier, "${title}はありません", "保存された内容がここに表示されます。")
    } else {
        LazyColumn(modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
            items(files, key = { it.absolutePath }) { file ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).clickable {
                        selected = file
                    },
                    colors = CardDefaults.cardColors(containerColor = Color.White)
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text(file.nameWithoutExtension, fontWeight = FontWeight.Medium)
                        Text(
                            "${file.lastModified().let { java.text.SimpleDateFormat("yyyy/MM/dd HH:mm", java.util.Locale.JAPAN).format(it) }}  ·  ${file.length()} bytes",
                            color = PopoMuted,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
        }
    }
    LaunchedEffect(selected) {
        val file = selected ?: return@LaunchedEffect
        content = withContext(Dispatchers.IO) {
            runCatching { file.bufferedReader().use { it.readText().take(8000) } }
                .getOrElse { "読み込みに失敗しました: ${it.message}" }
        }
    }
}

@Composable
private fun TranslatePage(modifier: Modifier, onTranslate: (String) -> Unit) {
    var target by remember { mutableStateOf("英語") }
    var text by remember { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current
    Column(modifier.fillMaxSize().padding(20.dp)) {
        Text("翻訳先", color = PopoMuted, style = MaterialTheme.typography.labelLarge)
        OutlinedTextField(
            value = target, onValueChange = { target = it },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("例: 英語") }
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = text, onValueChange = { text = it },
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            minLines = 5, maxLines = 10,
            placeholder = { Text("翻訳したい文章を入力") }
        )
        Spacer(Modifier.height(14.dp))
        Button(
            onClick = {
                val request = "次の文章を${target.trim().ifBlank { "英語" }}に翻訳して。訳文だけ返して。\n\n${text.trim()}"
                onTranslate(request)
                text = ""
                keyboard?.hide()
            },
            enabled = text.isNotBlank() && target.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) { Text("翻訳する") }
        Text(
            "翻訳はエージェントの翻訳ツールまたは会話モデルで行います。",
            color = PopoMuted, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 8.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConsoleSheet(onDismiss: () -> Unit) {
    val logs by AppLogger.logs.collectAsState()
    val listState = rememberLazyListState()
    DisposableEffect(Unit) {
        AppLogger.setConsoleVisible(true)
        onDispose { AppLogger.setConsoleVisible(false) }
    }
    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) listState.animateScrollToItem(logs.lastIndex)
    }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Color(0xFF1E2026)) {
        Column(Modifier.fillMaxWidth().height(440.dp).padding(horizontal = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("リアルタイムログ", color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                TextButton(onClick = { AppLogger.clear() }) { Text("消去") }
            }
            HorizontalDivider(color = Color(0xFF393C45))
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 8.dp)) {
                items(logs) { line ->
                    Text(
                        line,
                        color = when {
                            line.contains("エラー") || line.contains("失敗") -> Color(0xFFFF8585)
                            line.contains("成功") || line.contains("送信") -> Color(0xFF8EE6A3)
                            else -> Color(0xFFE0E2E8)
                        },
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyPage(modifier: Modifier, title: String, subtitle: String) {
    Column(
        modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(subtitle, color = PopoMuted, modifier = Modifier.padding(top = 8.dp))
    }
}
