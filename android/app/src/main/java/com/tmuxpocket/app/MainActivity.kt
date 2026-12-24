package com.tmuxpocket.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val BgColor = Color(0xFF0D1117)
private val SurfaceColor = Color(0xFF161B22)
private val Surface2Color = Color(0xFF21262D)
private val TableBgColor = Color(0xFF11161E)
private val TableHeaderBg = Color(0xFF1B222C)
private val BorderColor = Color(0xFF30363D)
private val TextPrimary = Color(0xFFE6EDF3)
private val TextMuted = Color(0xFF8B949E)
private val GutterColor = Color(0xFF484F58)
private val AccentBlue = Color(0xFF58A6FF)
private val OnlineGreen = Color(0xFF3FB950)
private val StaleYellow = Color(0xFFD29922)
private val OfflineRed = Color(0xFFF85149)

private data class CachedScreen(
    val text: String,
    val seq: Long,
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = ConfigStore(this)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = BgColor,
                    surface = SurfaceColor,
                    primary = AccentBlue,
                    onBackground = TextPrimary,
                    onSurface = TextPrimary,
                )
            ) {
                TmuxPocketScreen(store = store)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TmuxPocketScreen(store: ConfigStore) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var config by remember { mutableStateOf(store.load()) }
    var availableSessions by remember { mutableStateOf(listOf("0", "1", "2", "3", "4", "5", "6", "7")) }
    var tabPage by remember { mutableIntStateOf(0) }
    var activeSession by remember { mutableStateOf("0") }
    var wrapMode by remember { mutableStateOf(true) }
    var showPhrases by remember { mutableStateOf(false) }

    val screenCache = remember { mutableStateMapOf<String, CachedScreen>() }
    var hasPreloadedAll by remember { mutableStateOf(false) }
    var agentOnline by remember { mutableStateOf(false) }
    var agentLagMs by remember { mutableLongStateOf(0L) }
    var errorBanner by remember { mutableStateOf<String?>(null) }
    var inputText by remember { mutableStateOf("") }
    var showSettings by remember { mutableStateOf(config.relayUrl.isBlank() || config.psk.isBlank()) }
    var editingAliasSession by remember { mutableStateOf<String?>(null) }
    var pendingUpdate by remember { mutableStateOf<ReleaseInfo?>(null) }
    var isUpdating by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        pendingUpdate = UpdateChecker.checkLatest(BuildConfig.VERSION_NAME)
    }

    val cipher = remember(config.psk) {
        if (config.psk.isNotBlank()) E2ECipher(config.psk) else null
    }
    val client = remember(config.relayUrl, config.nodeId, config.token) {
        if (config.relayUrl.isNotBlank()) {
            RelayClient(config.relayUrl, config.nodeId, config.token)
        } else {
            null
        }
    }

    val currentText = screenCache[activeSession]?.text
        ?: if (config.psk.isBlank() || config.relayUrl.isBlank()) {
            "点击左上角粘贴连接链接即可使用。"
        } else {
            "[等待节点 ${config.nodeId} 推送 Session $activeSession 画面...]"
        }

    val blocks = remember(currentText) { TerminalBlocks.parse(currentText) }
    val listState = rememberLazyListState()
    var autoStick by remember { mutableStateOf(true) }
    val isNearBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total == 0 || lastVisible >= total - 3
        }
    }

    LaunchedEffect(isNearBottom) {
        autoStick = isNearBottom
    }

    LaunchedEffect(blocks.size, activeSession) {
        if (autoStick && blocks.isNotEmpty()) {
            listState.scrollToItem(blocks.lastIndex)
        }
    }

    fun copyText(text: String, toastMsg: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("tmux-pocket", text))
        Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
    }

    suspend fun pollOnce(requestAll: Boolean) {
        val c = client ?: return
        val e2e = cipher ?: return
        try {
            val res = c.poll(
                activeSession = activeSession,
                extendViewer = true,
                includeAll = requestAll || !hasPreloadedAll,
            )
            errorBanner = null
            agentOnline = res.agentOnline
            agentLagMs = res.agentLagMs
            if (res.availableSessions.isNotEmpty() && res.availableSessions != availableSessions) {
                availableSessions = res.availableSessions
            }

            if (res.allScreens.isNotEmpty()) {
                hasPreloadedAll = true
                for ((sess, snap) in res.allScreens) {
                    val prev = screenCache[sess]
                    if (prev == null || prev.seq != snap.seq) {
                        val plain = withContext(Dispatchers.Default) { e2e.decryptText(snap.screenEnc) }
                        screenCache[sess] = CachedScreen(plain, snap.seq)
                    }
                }
            }

            if (res.screenEnc.isNotEmpty()) {
                val prev = screenCache[activeSession]
                if (prev == null || prev.seq != res.screenSeq) {
                    val plain = withContext(Dispatchers.Default) { e2e.decryptText(res.screenEnc) }
                    screenCache[activeSession] = CachedScreen(plain, res.screenSeq)
                }
            }
        } catch (e: Exception) {
            errorBanner = e.message ?: e.toString()
            agentOnline = false
        }
    }

    // Lifecycle-aware foreground polling (default 5s, pauses in background)
    LaunchedEffect(lifecycleOwner, client, cipher, config.pollSec) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (client != null && cipher != null) {
                pollOnce(requestAll = true)
                while (true) {
                    delay(config.pollSec.coerceIn(2, 15) * 1000L)
                    pollOnce(requestAll = false)
                }
            }
        }
    }

    fun sendCommand(type: String, payload: String) {
        val c = client
        val e2e = cipher
        if (c == null || e2e == null) {
            showSettings = true
            Toast.makeText(context, "请先配置连接链接", Toast.LENGTH_SHORT).show()
            return
        }
        scope.launch {
            try {
                val enc = withContext(Dispatchers.Default) { e2e.encryptText(payload) }
                c.sendCommand(activeSession, type, enc)
                val msg = if (type == "text") "已发送指令" else "已发送按键: $payload"
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                delay(1000L)
                pollOnce(requestAll = false)
            } catch (e: Exception) {
                Toast.makeText(context, "发送失败: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun switchSession(target: String) {
        if (target == activeSession) return
        activeSession = target
        val idx = availableSessions.indexOf(target)
        if (idx >= 0) tabPage = idx / 4
        autoStick = true
        val c = client ?: return
        val e2e = cipher ?: return
        scope.launch {
            try {
                val res = c.switchSession(target)
                val enc = res.optString("screen_enc", "")
                val seq = res.optLong("screen_seq", 0L)
                if (enc.isNotEmpty()) {
                    val prev = screenCache[target]
                    if (prev == null || prev.seq != seq) {
                        val plain = withContext(Dispatchers.Default) { e2e.decryptText(enc) }
                        screenCache[target] = CachedScreen(plain, seq)
                    }
                }
                delay(900L)
                pollOnce(requestAll = false)
            } catch (e: Exception) {
                errorBanner = e.message
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgColor)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        // 1. Top Bar (Node status + Paged 8-slot Tabs with persistent subtitles)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SurfaceColor)
                .padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Surface(
                modifier = Modifier
                    .weight(0.32f)
                    .clickable { showSettings = true },
                shape = RoundedCornerShape(10.dp),
                color = Surface2Color,
                border = BorderStroke(1.dp, BorderColor)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val dotColor = when {
                        config.psk.isBlank() || config.relayUrl.isBlank() -> TextMuted
                        agentOnline && agentLagMs < 12000L -> OnlineGreen
                        agentOnline -> StaleYellow
                        else -> OfflineRed
                    }
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = config.nodeId.ifBlank { "未配置" },
                            color = TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val lagText = when {
                            config.psk.isBlank() || config.relayUrl.isBlank() -> "点击设置"
                            !agentOnline -> "离线"
                            agentLagMs < 1000L -> "${agentLagMs.coerceAtLeast(1)}ms"
                            else -> String.format("%.1fs", agentLagMs / 1000.0)
                        }
                        Text(text = lagText, color = TextMuted, fontSize = 10.sp, maxLines = 1)
                    }
                }
            }

            val totalPages = ((availableSessions.size + 3) / 4).coerceAtLeast(1)
            val safePage = tabPage.coerceIn(0, totalPages - 1)
            val pageSlice = availableSessions.drop(safePage * 4).take(4)

            Row(
                modifier = Modifier.weight(0.55f),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                pageSlice.forEach { sess ->
                    val active = sess == activeSession
                    val alias = config.aliases[sess].orEmpty()
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                            .combinedClickable(
                                onClick = { switchSession(sess) },
                                onLongClick = { editingAliasSession = sess }
                            ),
                        shape = RoundedCornerShape(10.dp),
                        color = if (active) AccentBlue.copy(alpha = 0.16f) else Surface2Color,
                        border = BorderStroke(1.dp, if (active) AccentBlue else BorderColor)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 3.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = sess,
                                color = if (active) AccentBlue else TextMuted,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                lineHeight = 15.sp
                            )
                            if (alias.isNotEmpty()) {
                                Text(
                                    text = alias,
                                    color = if (active) Color(0xFFA5D6FF) else TextMuted,
                                    fontSize = 9.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    lineHeight = 11.sp
                                )
                            }
                        }
                    }
                }
            }

            if (totalPages > 1) {
                val nextPage = (safePage + 1) % totalPages
                val nStart = nextPage * 4
                val nEnd = minOf(availableSessions.lastIndex, nStart + 3)
                Surface(
                    modifier = Modifier
                        .height(42.dp)
                        .clickable { tabPage = nextPage },
                    shape = RoundedCornerShape(10.dp),
                    color = Surface2Color,
                    border = BorderStroke(1.dp, BorderColor)
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "${availableSessions[nStart]}-${availableSessions[nEnd]}▸",
                            color = TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
        HorizontalDivider(color = BorderColor)

        if (!errorBanner.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(OfflineRed.copy(alpha = 0.16f))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(text = errorBanner!!, color = Color(0xFFFFA198), fontSize = 12.sp)
            }
        }

        // 2. Terminal View (Structured Tables + Clickable Line-Number Gutter)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(BgColor)
        ) {
            SelectionContainer {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 36.dp)
                ) {
                    items(
                        items = blocks,
                        key = { b ->
                            when (b) {
                                is TerminalBlock.Line -> "L_${b.lineIndex}"
                                is TerminalBlock.Table -> "T_${b.startLineIndex}"
                            }
                        }
                    ) { block ->
                        when (block) {
                            is TerminalBlock.Line -> {
                                val colored = remember(block.rawText) { AnsiParser.parse(block.rawText) }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Text(
                                        text = "${block.lineIndex + 1}",
                                        color = GutterColor,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        textAlign = TextAlign.End,
                                        modifier = Modifier
                                            .width(30.dp)
                                            .clickable {
                                                val sliced = ReplyExtractor.extractFromLineToEnd(currentText, block.lineIndex)
                                                if (sliced.isEmpty()) {
                                                    Toast.makeText(context, "该行下方无有效内容", Toast.LENGTH_SHORT).show()
                                                } else {
                                                    copyText(sliced, "已从第 ${block.lineIndex + 1} 行复制到末尾（共 ${sliced.length} 字）")
                                                }
                                            }
                                            .padding(end = 6.dp, top = 2.dp)
                                    )
                                    val hScroll = rememberScrollState()
                                    Text(
                                        text = colored,
                                        color = Color(0xFFD0D7DE),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = config.fontSizeSp.sp,
                                        lineHeight = (config.fontSizeSp * 1.4f).sp,
                                        softWrap = wrapMode,
                                        modifier = Modifier
                                            .weight(1f)
                                            .then(if (!wrapMode) Modifier.horizontalScroll(hScroll) else Modifier)
                                    )
                                }
                            }

                            is TerminalBlock.Table -> {
                                StructuredTableBlock(
                                    block = block,
                                    fontSizeSp = (config.fontSizeSp - 0.5f).coerceAtLeast(10f),
                                )
                            }
                        }
                    }
                }
            }

            if (!isNearBottom) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(14.dp)
                        .clickable {
                            autoStick = true
                            scope.launch {
                                if (blocks.isNotEmpty()) listState.animateScrollToItem(blocks.lastIndex)
                            }
                        },
                    shape = RoundedCornerShape(999.dp),
                    color = SurfaceColor.copy(alpha = 0.95f),
                    border = BorderStroke(1.dp, AccentBlue),
                    shadowElevation = 6.dp
                ) {
                    Text(
                        text = "↓ 回到底部",
                        color = AccentBlue,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp)
                    )
                }
            }
        }

        // Phrases Drawer
        if (showPhrases) {
            HorizontalDivider(color = BorderColor)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .background(Color(0xFF12171F))
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                config.phrases.forEach { phrase ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clickable {
                                    showPhrases = false
                                    sendCommand("text", phrase)
                                },
                            shape = RoundedCornerShape(8.dp),
                            color = Surface2Color,
                            border = BorderStroke(1.dp, BorderColor)
                        ) {
                            Text(
                                text = phrase,
                                color = TextPrimary,
                                fontSize = 12.5.sp,
                                lineHeight = 16.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                            )
                        }
                        Surface(
                            modifier = Modifier.clickable {
                                inputText = phrase
                                showPhrases = false
                            },
                            shape = RoundedCornerShape(8.dp),
                            color = SurfaceColor,
                            border = BorderStroke(1.dp, BorderColor)
                        ) {
                            Text(
                                text = "填入",
                                color = AccentBlue,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = BorderColor)

        // 3. One-Hand Quick-Action Pill Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SurfaceColor)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            QuickPill(
                label = "复制最新回复",
                textColor = AccentBlue,
                bgColor = AccentBlue.copy(alpha = 0.16f),
                borderColor = AccentBlue,
            ) {
                val reply = ReplyExtractor.extractLatestReply(currentText, config.customRegex)
                if (reply.isEmpty()) {
                    Toast.makeText(context, "当前画面无可提取的回复内容", Toast.LENGTH_SHORT).show()
                } else {
                    copyText(reply, "已复制最新回复（共 ${reply.length} 字）")
                }
            }
            QuickPill(
                label = "惯用语",
                textColor = if (showPhrases) Color(0xFFE3B341) else TextPrimary,
                bgColor = if (showPhrases) StaleYellow.copy(alpha = 0.18f) else Surface2Color,
                borderColor = if (showPhrases) StaleYellow else BorderColor,
            ) { showPhrases = !showPhrases }

            QuickPill(label = if (wrapMode) "横滑看表" else "自动折行") { wrapMode = !wrapMode }

            QuickPill(
                label = "y + 回车",
                textColor = OnlineGreen,
                bgColor = OnlineGreen.copy(alpha = 0.16f),
                borderColor = OnlineGreen.copy(alpha = 0.6f),
            ) { sendCommand("key", "y_enter") }

            QuickPill(
                label = "Ctrl+C",
                textColor = Color(0xFFFF7B72),
                bgColor = OfflineRed.copy(alpha = 0.14f),
                borderColor = OfflineRed.copy(alpha = 0.55f),
            ) { sendCommand("key", "C-c") }

            QuickPill(label = "Esc") { sendCommand("key", "Escape") }
            QuickPill(label = "回车") { sendCommand("key", "Enter") }
            QuickPill(label = "↑") { sendCommand("key", "Up") }
            QuickPill(label = "↓") { sendCommand("key", "Down") }
        }

        HorizontalDivider(color = BorderColor)

        // 4. Bottom Input Area
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SurfaceColor)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = inputText,
                onValueChange = { inputText = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("输入指令或语音转文字...", color = TextMuted, fontSize = 14.sp) },
                maxLines = 4,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = BgColor,
                    unfocusedContainerColor = BgColor,
                    focusedBorderColor = AccentBlue,
                    unfocusedBorderColor = BorderColor,
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary,
                )
            )
            Button(
                onClick = {
                    val trimmed = inputText.trimEnd('\n', '\r')
                    if (trimmed.isBlank()) {
                        sendCommand("key", "Enter")
                    } else {
                        inputText = ""
                        sendCommand("text", trimmed)
                    }
                },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = BgColor),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Text("发送", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            }
        }
    }

    // Long-press Tab Alias Editor Dialog
    editingAliasSession?.let { sess ->
        var aliasText by remember(sess) { mutableStateOf(config.aliases[sess].orEmpty()) }
        AlertDialog(
            onDismissRequest = { editingAliasSession = null },
            containerColor = SurfaceColor,
            title = { Text("设置 Session $sess 恒常小标题", color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = aliasText,
                    onValueChange = { aliasText = it },
                    placeholder = { Text("例如：agent实验（留空清除）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val updatedMap = config.aliases.toMutableMap()
                        val trimmed = aliasText.trim()
                        if (trimmed.isEmpty()) updatedMap.remove(sess) else updatedMap[sess] = trimmed
                        store.save(config.copy(aliases = updatedMap))
                        config = store.load()
                        editingAliasSession = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = BgColor)
                ) { Text("保存", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { editingAliasSession = null }) {
                    Text("取消", color = TextMuted)
                }
            }
        )
    }

    if (showSettings) {
        SettingsDialog(
            initial = config,
            sessions = availableSessions.take(8),
            onDismiss = { showSettings = false },
            onCheckUpdate = {
                scope.launch {
                    Toast.makeText(context, "正在检查更新...", Toast.LENGTH_SHORT).show()
                    val found = UpdateChecker.checkLatest(BuildConfig.VERSION_NAME)
                    if (found != null) {
                        showSettings = false
                        pendingUpdate = found
                    } else {
                        Toast.makeText(context, "已是最新版本 (v${BuildConfig.VERSION_NAME})", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onSave = { updated ->
                store.save(updated)
                config = store.load()
                screenCache.clear()
                hasPreloadedAll = false
                showSettings = false
                Toast.makeText(context, "配置已保存", Toast.LENGTH_SHORT).show()
            }
        )
    }

    pendingUpdate?.let { rel ->
        AlertDialog(
            onDismissRequest = { if (!isUpdating) pendingUpdate = null },
            containerColor = SurfaceColor,
            title = { Text("发现新版本 ${rel.version}", color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    text = if (isUpdating) "正在下载安装包，请稍候..." else "${rel.notes}\n\n覆盖安装不会丢失已保存的鉴权配置与小标题。",
                    color = TextMuted,
                    fontSize = 13.sp,
                )
            },
            confirmButton = {
                Button(
                    enabled = !isUpdating,
                    onClick = {
                        isUpdating = true
                        scope.launch {
                            try {
                                UpdateChecker.downloadAndInstall(context, rel.apkUrl)
                                pendingUpdate = null
                            } catch (e: Exception) {
                                Toast.makeText(context, "更新失败: ${e.message}", Toast.LENGTH_LONG).show()
                            } finally {
                                isUpdating = false
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = BgColor)
                ) {
                    Text(if (isUpdating) "下载中..." else "立即更新", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                if (!isUpdating) {
                    TextButton(onClick = { pendingUpdate = null }) {
                        Text("稍后", color = TextMuted)
                    }
                }
            }
        )
    }
}

@Composable
private fun StructuredTableBlock(
    block: TerminalBlock.Table,
    fontSizeSp: Float,
) {
    val colCount = block.rows.maxOfOrNull { it.size } ?: return
    val colWidths = remember(block.rows) {
        IntArray(colCount) { c ->
            block.rows.maxOf { row ->
                val plain = AnsiParser.stripAnsi(row.getOrElse(c) { "" })
                // Approximate visual width: CJK counts as 2, ASCII as 1
                var w = 0
                for (ch in plain) w += if (ch.code > 0x2E80) 2 else 1
                w.coerceIn(4, 34)
            }
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 30.dp, top = 5.dp, bottom = 7.dp),
        shape = RoundedCornerShape(8.dp),
        color = TableBgColor,
        border = BorderStroke(1.dp, BorderColor)
    ) {
        Column(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .width(IntrinsicSize.Max)
        ) {
            block.rows.forEachIndexed { rIdx, row ->
                val isHeader = rIdx == 0 && block.hasHeader
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            when {
                                isHeader -> TableHeaderBg
                                rIdx % 2 == 0 -> Color.White.copy(alpha = 0.02f)
                                else -> Color.Transparent
                            }
                        )
                ) {
                    for (c in 0 until colCount) {
                        val cellRaw = row.getOrElse(c) { "" }
                        val cellAnnotated = remember(cellRaw) { AnsiParser.parse(cellRaw) }
                        val cellDp = (colWidths[c] * (fontSizeSp * 0.68f) + 18f).dp
                        Box(
                            modifier = Modifier
                                .widthIn(min = cellDp)
                                .border(0.5.dp, Color(0xFF262C36))
                                .padding(horizontal = 7.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = cellAnnotated,
                                color = if (isHeader) TextPrimary else Color(0xFFD0D7DE),
                                fontFamily = FontFamily.Monospace,
                                fontSize = fontSizeSp.sp,
                                fontWeight = if (isHeader) FontWeight.Bold else FontWeight.Normal,
                                lineHeight = (fontSizeSp * 1.32f).sp,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickPill(
    label: String,
    textColor: Color = TextPrimary,
    bgColor: Color = Surface2Color,
    borderColor: Color = BorderColor,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .height(33.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(999.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 11.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(text = label, color = textColor, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun SettingsDialog(
    initial: AppConfig,
    sessions: List<String>,
    onDismiss: () -> Unit,
    onCheckUpdate: () -> Unit,
    onSave: (AppConfig) -> Unit,
) {
    var quickLink by remember { mutableStateOf("") }
    var relayUrl by remember { mutableStateOf(initial.relayUrl) }
    var nodeId by remember { mutableStateOf(initial.nodeId) }
    var token by remember { mutableStateOf(initial.token) }
    var psk by remember { mutableStateOf(initial.psk) }
    var pollSec by remember { mutableIntStateOf(initial.pollSec) }
    var customRegex by remember { mutableStateOf(initial.customRegex) }
    var fontSizeSp by remember { mutableStateOf(initial.fontSizeSp.toFloat()) }
    var phrasesText by remember { mutableStateOf(initial.phrases.joinToString("\n")) }
    val aliasStates = remember {
        mutableStateMapOf<String, String>().apply {
            sessions.forEach { s -> put(s, initial.aliases[s].orEmpty()) }
        }
    }

    fun parseQuickLink(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        try {
            val uri = android.net.Uri.parse(trimmed)
            val scheme = uri.scheme
            val host = uri.host
            if (!scheme.isNullOrBlank() && !host.isNullOrBlank()) {
                val portPart = if (uri.port != -1) ":${uri.port}" else ""
                relayUrl = "$scheme://$host$portPart"
            }
            val frag = uri.fragment.orEmpty()
            if (frag.isNotBlank()) {
                frag.split("&").forEach { kv ->
                    val idx = kv.indexOf('=')
                    if (idx > 0) {
                        val k = java.net.URLDecoder.decode(kv.substring(0, idx), "UTF-8")
                        val v = java.net.URLDecoder.decode(kv.substring(idx + 1), "UTF-8")
                        when (k) {
                            "relay" -> if (v.isNotBlank()) relayUrl = v
                            "node" -> if (v.isNotBlank()) nodeId = v
                            "token" -> token = v
                            "psk" -> psk = v
                        }
                    }
                }
            }
        } catch (_: Exception) {}
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceColor,
        title = { Text("设置 (v${BuildConfig.VERSION_NAME})", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                OutlinedTextField(
                    value = quickLink,
                    onValueChange = { quickLink = it; parseQuickLink(it) },
                    label = { Text("一键粘贴连接链接（免逐项填）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = relayUrl,
                    onValueChange = { relayUrl = it },
                    label = { Text("Relay URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = nodeId,
                    onValueChange = { nodeId = it },
                    label = { Text("Node ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("Bearer Token") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = psk,
                    onValueChange = { psk = it },
                    label = { Text("E2E_PSK") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("刷新间隔（秒）", color = TextMuted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(2, 5, 10).forEach { sec ->
                        QuickPill(
                            label = "${sec}s",
                            textColor = if (pollSec == sec) AccentBlue else TextMuted,
                            borderColor = if (pollSec == sec) AccentBlue else BorderColor,
                        ) { pollSec = sec }
                    }
                }
                Text("会话恒常小标题（也可长按顶栏 Tab 修改）", color = TextMuted, fontSize = 12.sp)
                sessions.chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        pair.forEach { s ->
                            OutlinedTextField(
                                value = aliasStates[s].orEmpty(),
                                onValueChange = { aliasStates[s] = it },
                                label = { Text("Tab $s") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = phrasesText,
                    onValueChange = { phrasesText = it },
                    label = { Text("个人惯用语（每行一条）") },
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = customRegex,
                    onValueChange = { customRegex = it },
                    label = { Text("自定义切分正则（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("终端字号: ${fontSizeSp.toInt()}sp", color = TextMuted, fontSize = 12.sp)
                Slider(
                    value = fontSizeSp,
                    onValueChange = { fontSizeSp = it },
                    valueRange = 11f..18f,
                    steps = 6
                )
                TextButton(onClick = onCheckUpdate, modifier = Modifier.fillMaxWidth()) {
                    Text("检查 APK 新版本（覆盖安装保留配置）", color = AccentBlue, fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val phrases = phrasesText.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
                    val aliases = initial.aliases.toMutableMap()
                    aliasStates.forEach { (k, v) ->
                        if (v.isBlank()) aliases.remove(k) else aliases[k] = v.trim()
                    }
                    onSave(
                        initial.copy(
                            relayUrl = relayUrl.trim(),
                            nodeId = nodeId.trim().ifEmpty { "default" },
                            token = token.trim(),
                            psk = psk.trim(),
                            pollSec = pollSec,
                            customRegex = customRegex.trim(),
                            fontSizeSp = fontSizeSp.toInt(),
                            aliases = aliases,
                            phrases = if (phrases.isNotEmpty()) phrases else DEFAULT_PHRASES,
                        )
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = BgColor)
            ) { Text("保存并连接", fontWeight = FontWeight.Bold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = TextMuted) }
        }
    )
}
