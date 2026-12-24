package com.tmuxpocket.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.mutableLongStateOf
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
private val BorderColor = Color(0xFF30363D)
private val TextPrimary = Color(0xFFE6EDF3)
private val TextMuted = Color(0xFF8B949E)
private val AccentBlue = Color(0xFF58A6FF)
private val OnlineGreen = Color(0xFF3FB950)
private val StaleYellow = Color(0xFFD29922)
private val OfflineRed = Color(0xFFF85149)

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

@Composable
private fun TmuxPocketScreen(store: ConfigStore) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var config by remember { mutableStateOf(store.load()) }
    var availableSessions by remember { mutableStateOf(listOf("0", "1", "2", "3")) }
    var activeSession by remember { mutableStateOf("0") }
    var wrapMode by remember { mutableStateOf(true) }
    var screenText by remember {
        mutableStateOf("点击左上角配置 Relay URL、Node ID、Token 与 E2E PSK 即可连接。")
    }
    var lastSeq by remember { mutableLongStateOf(-1L) }
    var agentOnline by remember { mutableStateOf(false) }
    var agentLagMs by remember { mutableLongStateOf(0L) }
    var errorBanner by remember { mutableStateOf<String?>(null) }
    var inputText by remember { mutableStateOf("") }
    var showSettings by remember { mutableStateOf(config.relayUrl.isBlank() || config.psk.isBlank()) }
    var lastRenewMs by remember { mutableLongStateOf(0L) }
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

    val scrollState = rememberScrollState()
    var autoStick by remember { mutableStateOf(true) }
    val isNearBottom by remember {
        derivedStateOf {
            scrollState.maxValue - scrollState.value <= 80
        }
    }

    LaunchedEffect(scrollState.value, scrollState.maxValue) {
        autoStick = isNearBottom
    }

    LaunchedEffect(screenText) {
        if (autoStick) {
            scrollState.scrollTo(scrollState.maxValue)
        }
    }

    suspend fun pollOnce(forceRenew: Boolean) {
        val c = client ?: return
        val e2e = cipher ?: return
        val now = System.currentTimeMillis()
        val shouldRenew = forceRenew || (now - lastRenewMs >= 5000L)
        if (shouldRenew) lastRenewMs = now
        try {
            val res = c.poll(activeSession = activeSession, extendViewer = shouldRenew)
            errorBanner = null
            agentOnline = res.agentOnline
            agentLagMs = res.agentLagMs
            if (res.availableSessions.isNotEmpty() && res.availableSessions != availableSessions) {
                availableSessions = res.availableSessions
                if (activeSession !in availableSessions) {
                    activeSession = availableSessions.first()
                }
            }
            if (res.screenEnc.isNotEmpty()) {
                if (res.screenSeq != lastSeq || lastSeq == -1L) {
                    val plain = withContext(Dispatchers.Default) { e2e.decryptText(res.screenEnc) }
                    screenText = plain.ifEmpty { "[Session $activeSession 暂无输出]" }
                    lastSeq = res.screenSeq
                }
            } else if (lastSeq == -1L) {
                screenText = "[等待节点 ${config.nodeId} 推送 Session $activeSession 画面...]"
            }
        } catch (e: Exception) {
            errorBanner = e.message ?: e.toString()
            agentOnline = false
        }
    }

    // Lifecycle-aware foreground polling (pauses automatically when backgrounded)
    LaunchedEffect(lifecycleOwner, client, cipher, activeSession) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (client != null && cipher != null) {
                pollOnce(forceRenew = true)
                while (true) {
                    delay(1000L)
                    pollOnce(forceRenew = false)
                }
            }
        }
    }

    fun sendCommand(type: String, payload: String) {
        val c = client
        val e2e = cipher
        if (c == null || e2e == null) {
            showSettings = true
            Toast.makeText(context, "请先配置 Relay URL 与 E2E_PSK", Toast.LENGTH_SHORT).show()
            return
        }
        scope.launch {
            try {
                val enc = withContext(Dispatchers.Default) { e2e.encryptText(payload) }
                lastRenewMs = System.currentTimeMillis()
                c.sendCommand(activeSession, type, enc)
                val msg = if (type == "text") "已发送指令" else "已发送按键: $payload"
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                delay(300L)
                pollOnce(forceRenew = false)
            } catch (e: Exception) {
                Toast.makeText(context, "发送失败: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun switchSession(target: String) {
        activeSession = target
        lastSeq = -1L
        screenText = "[正在切换到 Session $target...]"
        val c = client ?: return
        scope.launch {
            try {
                lastRenewMs = System.currentTimeMillis()
                c.switchSession(target)
                pollOnce(forceRenew = true)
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
        // 1. Top Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SurfaceColor)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                modifier = Modifier
                    .weight(0.44f)
                    .clickable { showSettings = true },
                shape = RoundedCornerShape(10.dp),
                color = Surface2Color,
                border = BorderStroke(1.dp, BorderColor)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val dotColor = when {
                        config.psk.isBlank() || config.relayUrl.isBlank() -> TextMuted
                        agentOnline && agentLagMs < 5000L -> OnlineGreen
                        agentOnline -> StaleYellow
                        else -> OfflineRed
                    }
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = config.nodeId.ifBlank { "未配置" },
                            color = TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val lagText = when {
                            config.psk.isBlank() || config.relayUrl.isBlank() -> "点击设置"
                            !agentOnline -> "节点离线"
                            agentLagMs < 1000L -> "${agentLagMs.coerceAtLeast(1)}ms"
                            else -> String.format("%.1fs", agentLagMs / 1000.0)
                        }
                        Text(
                            text = lagText,
                            color = TextMuted,
                            fontSize = 10.sp,
                            maxLines = 1
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .weight(0.56f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)
            ) {
                availableSessions.forEach { sess ->
                    val active = sess == activeSession
                    Surface(
                        modifier = Modifier
                            .height(40.dp)
                            .clickable { switchSession(sess) },
                        shape = RoundedCornerShape(10.dp),
                        color = if (active) AccentBlue.copy(alpha = 0.16f) else Surface2Color,
                        border = BorderStroke(1.dp, if (active) AccentBlue else BorderColor)
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 13.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = sess,
                                color = if (active) AccentBlue else TextMuted,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = BorderColor)

        // Error Banner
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

        // 2. Terminal Plain-Text View
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(BgColor)
        ) {
            val hScroll = rememberScrollState()
            val coloredText = remember(screenText) { AnsiParser.parse(screenText) }
            SelectionContainer {
                Text(
                    text = coloredText,
                    color = Color(0xFFD0D7DE),
                    fontFamily = FontFamily.Monospace,
                    fontSize = config.fontSizeSp.sp,
                    lineHeight = (config.fontSizeSp * 1.38f).sp,
                    softWrap = wrapMode,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(scrollState)
                        .then(if (!wrapMode) Modifier.horizontalScroll(hScroll) else Modifier)
                        .padding(start = 10.dp, end = 10.dp, top = 10.dp, bottom = 36.dp)
                )
            }

            if (!isNearBottom) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(14.dp)
                        .clickable {
                            autoStick = true
                            scope.launch { scrollState.animateScrollTo(scrollState.maxValue) }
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

        HorizontalDivider(color = BorderColor)

        // 3. One-Hand Quick-Action Pill Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SurfaceColor)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            QuickPill(
                label = "复制最新回复",
                textColor = AccentBlue,
                bgColor = AccentBlue.copy(alpha = 0.16f),
                borderColor = AccentBlue,
            ) {
                val reply = ReplyExtractor.extractLatestReply(screenText, config.customRegex)
                if (reply.isEmpty()) {
                    Toast.makeText(context, "当前画面无可提取的回复内容", Toast.LENGTH_SHORT).show()
                } else {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("tmux-pocket-reply", reply))
                    Toast.makeText(context, "已复制最新回复（共 ${reply.length} 字）", Toast.LENGTH_SHORT).show()
                }
            }
            QuickPill(label = if (wrapMode) "横滑看表" else "自动折行") {
                wrapMode = !wrapMode
            }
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
                colors = ButtonDefaults.buttonColors(
                    containerColor = AccentBlue,
                    contentColor = BgColor,
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Text("发送", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            initial = config,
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
                lastSeq = -1L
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
                    text = if (isUpdating) "正在下载安装包，请稍候..." else "${rel.notes}\n\n覆盖安装不会丢失已保存的鉴权配置。",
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
private fun QuickPill(
    label: String,
    textColor: Color = TextPrimary,
    bgColor: Color = Surface2Color,
    borderColor: Color = BorderColor,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .height(34.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(999.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(text = label, color = textColor, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun SettingsDialog(
    initial: AppConfig,
    onDismiss: () -> Unit,
    onCheckUpdate: () -> Unit,
    onSave: (AppConfig) -> Unit,
) {
    var quickLink by remember { mutableStateOf("") }
    var relayUrl by remember { mutableStateOf(initial.relayUrl) }
    var nodeId by remember { mutableStateOf(initial.nodeId) }
    var token by remember { mutableStateOf(initial.token) }
    var psk by remember { mutableStateOf(initial.psk) }
    var customRegex by remember { mutableStateOf(initial.customRegex) }
    var fontSizeSp by remember { mutableStateOf(initial.fontSizeSp.toFloat()) }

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
        } catch (_: Exception) {
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceColor,
        title = { Text("连接与切片设置 (v${BuildConfig.VERSION_NAME})", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = quickLink,
                    onValueChange = {
                        quickLink = it
                        parseQuickLink(it)
                    },
                    label = { Text("一键粘贴连接链接（免逐项填）") },
                    placeholder = { Text("粘贴 https://.../#node=...&token=...&psk=...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = relayUrl,
                    onValueChange = { relayUrl = it },
                    label = { Text("Relay URL") },
                    placeholder = { Text("https://your-worker.workers.dev") },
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
                if (initial.recentNodes.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        initial.recentNodes.forEach { recent ->
                            QuickPill(
                                label = recent,
                                textColor = if (recent == nodeId) AccentBlue else TextMuted,
                                borderColor = if (recent == nodeId) AccentBlue else BorderColor,
                            ) { nodeId = recent }
                        }
                    }
                }
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("Bearer Token (RELAY_TOKEN)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = psk,
                    onValueChange = { psk = it },
                    label = { Text("端到端加密密钥 (E2E_PSK)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = customRegex,
                    onValueChange = { customRegex = it },
                    label = { Text("自定义切分正则（可选）") },
                    placeholder = { Text("留空使用默认规则") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(2.dp))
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
                    onSave(
                        initial.copy(
                            relayUrl = relayUrl.trim(),
                            nodeId = nodeId.trim().ifEmpty { "default" },
                            token = token.trim(),
                            psk = psk.trim(),
                            customRegex = customRegex.trim(),
                            fontSizeSp = fontSizeSp.toInt(),
                        )
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = BgColor)
            ) {
                Text("保存并连接", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = TextMuted)
            }
        }
    )
}
