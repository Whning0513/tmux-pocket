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
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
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
import androidx.compose.runtime.DisposableEffect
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
import org.json.JSONObject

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

private fun formatPreviewToast(prefix: String, text: String): String {
    val flat = text.replace(Regex("\\s+"), " ").trim()
    val head = if (flat.length > 5) flat.take(5) + "……" else flat
    return "$prefix：$head（共 ${text.length} chars）"
}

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
    var showKeysDrawer by remember { mutableStateOf(false) }

    val screenCache = remember { mutableStateMapOf<String, CachedScreen>() }
    val sessionBadges = remember { mutableStateMapOf<String, String>() }
    val seenTailHashes = remember { mutableStateMapOf<String, String>() }
    var latestGpus by remember { mutableStateOf<List<GpuInfo>>(emptyList()) }
    var knownNodes by remember { mutableStateOf<List<NodeSummary>>(emptyList()) }
    val pendingCmdIds = remember { mutableSetOf<String>() }
    var hasPreloadedAll by remember { mutableStateOf(false) }
    var consecutivePollErrors by remember { mutableIntStateOf(0) }
    var lastActivityMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var agentOnline by remember { mutableStateOf(false) }
    var agentLagMs by remember { mutableLongStateOf(0L) }
    var errorBanner by remember { mutableStateOf<String?>(null) }
    var inputText by remember { mutableStateOf("") }
    var showSettings by remember { mutableStateOf(config.relayUrl.isBlank() || config.psk.isBlank()) }
    var showGpuDialog by remember { mutableStateOf(false) }
    var showNodeSwitcher by remember { mutableStateOf(false) }
    var editingAliasSession by remember { mutableStateOf<String?>(null) }
    var pendingUpdate by remember { mutableStateOf<ReleaseInfo?>(null) }
    var isUpdating by remember { mutableStateOf(false) }
    var lastAppCopiedAt by remember { mutableLongStateOf(0L) }

    LaunchedEffect(Unit) {
        pendingUpdate = UpdateChecker.checkLatest(BuildConfig.VERSION_NAME)
    }

    // Listen to manual text-selection copy events and show unified preview Toast
    DisposableEffect(context) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            if (System.currentTimeMillis() - lastAppCopiedAt < 400L) return@OnPrimaryClipChangedListener
            val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            if (clipText.isNotEmpty()) {
                Toast.makeText(context, formatPreviewToast("已复制成功", clipText), Toast.LENGTH_SHORT).show()
            }
        }
        cm.addPrimaryClipChangedListener(listener)
        onDispose { cm.removePrimaryClipChangedListener(listener) }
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

    LaunchedEffect(listState.isScrollInProgress, isNearBottom) {
        if (listState.isScrollInProgress || isNearBottom) {
            autoStick = isNearBottom
        }
    }

    LaunchedEffect(activeSession) {
        autoStick = true
        if (blocks.isNotEmpty()) {
            listState.scrollToItem(blocks.lastIndex)
        }
    }

    LaunchedEffect(blocks.size, currentText) {
        if (autoStick && blocks.isNotEmpty()) {
            listState.scrollToItem(blocks.lastIndex)
        }
    }

    fun copyText(text: String) {
        lastAppCopiedAt = System.currentTimeMillis()
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("tmux-pocket", text))
        Toast.makeText(context, formatPreviewToast("已复制成功", text), Toast.LENGTH_SHORT).show()
    }

    suspend fun pollOnce(requestAll: Boolean, forceRefresh: Boolean = false) {
        val c = client ?: return
        val e2e = cipher ?: return
        val reqSession = activeSession
        try {
            val res = c.poll(
                activeSession = reqSession,
                extendViewer = true,
                includeAll = requestAll || !hasPreloadedAll,
                forceRefresh = forceRefresh,
            )
            consecutivePollErrors = 0
            errorBanner = null
            agentOnline = res.agentOnline
            agentLagMs = res.agentLagMs
            if (res.knownNodes.isNotEmpty()) knownNodes = res.knownNodes

            if (res.ackedCmdIds.isNotEmpty() && pendingCmdIds.isNotEmpty()) {
                var acked = false
                for (cid in res.ackedCmdIds) {
                    if (pendingCmdIds.remove(cid)) acked = true
                }
                if (acked) {
                    Toast.makeText(context, "✓ 终端已确认执行", Toast.LENGTH_SHORT).show()
                }
            }

            if (res.telemetryEnc.isNotEmpty()) {
                try {
                    val telJson = withContext(Dispatchers.Default) {
                        JSONObject(e2e.decryptText(res.telemetryEnc))
                    }
                    val gpuArr = telJson.optJSONArray("gpus")
                    if (gpuArr != null) {
                        latestGpus = buildList {
                            for (i in 0 until gpuArr.length()) {
                                val g = gpuArr.optJSONObject(i) ?: continue
                                val ownersArr = g.optJSONArray("owners")
                                val owners = buildList {
                                    if (ownersArr != null) {
                                        for (j in 0 until ownersArr.length()) {
                                            val o = ownersArr.optJSONObject(j) ?: continue
                                            val u = o.optString("user", "")
                                            if (u.isNotEmpty()) add(GpuOwner(u, o.optInt("mem_mib", 0)))
                                        }
                                    }
                                }
                                add(
                                    GpuInfo(
                                        index = g.optInt("index", i),
                                        name = g.optString("name", ""),
                                        memUsed = g.optInt("mem_used", 0),
                                        memTotal = g.optInt("mem_total", 0),
                                        util = g.optInt("util", 0),
                                        temp = g.optInt("temp", 0),
                                        owners = owners,
                                    )
                                )
                            }
                        }
                    }
                    val sessObj = telJson.optJSONObject("sessions")
                    if (sessObj != null) {
                        val keys = sessObj.keys()
                        while (keys.hasNext()) {
                            val s = keys.next()
                            val info = sessObj.optJSONObject(s) ?: continue
                            val h = info.optString("hash", "")
                            val st = info.optString("status", "normal")
                            if (s == activeSession) {
                                seenTailHashes[s] = h
                                sessionBadges.remove(s)
                            } else {
                                val prevH = seenTailHashes[s]
                                if (prevH == null) {
                                    seenTailHashes[s] = h
                                } else if (prevH != h) {
                                    seenTailHashes[s] = h
                                    sessionBadges[s] = when (st) {
                                        "error" -> "error"
                                        "done" -> "done"
                                        else -> "updated"
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }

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

            val respSession = res.activeSession.ifEmpty { reqSession }
            if (res.screenEnc.isNotEmpty()) {
                val prev = screenCache[respSession]
                if (forceRefresh || prev == null || prev.seq != res.screenSeq) {
                    lastActivityMs = System.currentTimeMillis()
                    val plain = withContext(Dispatchers.Default) { e2e.decryptText(res.screenEnc) }
                    screenCache[respSession] = CachedScreen(plain, res.screenSeq)
                }
            }
        } catch (e: Exception) {
            consecutivePollErrors += 1
            if (consecutivePollErrors >= 3) {
                errorBanner = e.message ?: e.toString()
                agentOnline = false
            }
        }
    }

    // Lifecycle-aware foreground polling (adaptive 0.8s burst / 3s steady, or fixed interval)
    LaunchedEffect(lifecycleOwner, client, cipher, config.pollSec) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (client != null && cipher != null) {
                pollOnce(requestAll = true)
                while (true) {
                    val waitMs = if (config.pollSec > 0) {
                        config.pollSec.coerceIn(1, 15) * 1000L
                    } else {
                        if (System.currentTimeMillis() - lastActivityMs < 20_000L) 800L else 3000L
                    }
                    delay(waitMs)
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
                val res = c.sendCommand(activeSession, type, enc)
                val cmdId = res.optString("id", "")
                if (cmdId.isNotEmpty()) pendingCmdIds.add(cmdId)
                lastActivityMs = System.currentTimeMillis()
                val msg = if (type == "text") formatPreviewToast("已发送成功", payload) else "已发送按键：$payload"
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                delay(700L)
                pollOnce(requestAll = false)
            } catch (e: Exception) {
                Toast.makeText(context, "发送失败: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun switchSession(target: String) {
        if (target == activeSession) return
        activeSession = target
        lastActivityMs = System.currentTimeMillis()
        sessionBadges.remove(target)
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
                delay(800L)
                pollOnce(requestAll = false, forceRefresh = !screenCache.containsKey(target))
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
                    .weight(0.26f)
                    .height(44.dp)
                    .clickable {
                        if (config.psk.isBlank() || config.relayUrl.isBlank()) showSettings = true
                        else showNodeSwitcher = true
                    },
                shape = RectangleShape,
                color = Surface2Color,
                border = BorderStroke(1.dp, BorderColor)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    val dotColor = when {
                        config.psk.isBlank() || config.relayUrl.isBlank() -> TextMuted
                        agentOnline && agentLagMs < 12000L -> OnlineGreen
                        agentOnline -> StaleYellow
                        else -> OfflineRed
                    }
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .background(dotColor)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = config.nodeId.ifBlank { "未配置" },
                            color = TextPrimary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val lagText = when {
                            config.psk.isBlank() || config.relayUrl.isBlank() -> "设置"
                            !agentOnline -> "离线"
                            agentLagMs < 1000L -> "${agentLagMs.coerceAtLeast(1)}ms"
                            else -> String.format("%.1fs", agentLagMs / 1000.0)
                        }
                        Text(text = lagText, color = TextMuted, fontSize = 9.5.sp, maxLines = 1)
                    }
                }
            }

            // Top-left GPUINFO button
            Surface(
                modifier = Modifier
                    .height(44.dp)
                    .clickable { showGpuDialog = true },
                shape = RectangleShape,
                color = Surface2Color,
                border = BorderStroke(1.dp, BorderColor)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = "GPUINFO",
                        color = AccentBlue,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = 11.sp
                    )
                    val gpuSummary = if (latestGpus.isEmpty()) {
                        "--"
                    } else {
                        val busy = latestGpus.count { it.util >= 20 || (it.memTotal > 0 && it.memUsed * 5 >= it.memTotal) }
                        val maxU = latestGpus.maxOf { it.util }
                        "$busy/${latestGpus.size}·${maxU}%"
                    }
                    Text(
                        text = gpuSummary,
                        color = TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 11.sp
                    )
                }
            }

            val totalPages = ((availableSessions.size + 3) / 4).coerceAtLeast(1)
            val safePage = tabPage.coerceIn(0, totalPages - 1)
            val pageSlice = availableSessions.drop(safePage * 4).take(4)

            Row(
                modifier = Modifier.weight(0.52f),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                pageSlice.forEach { sess ->
                    val active = sess == activeSession
                    val alias = config.aliases[sess].orEmpty()
                    val badge = if (!active) sessionBadges[sess] else null
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .combinedClickable(
                                onClick = { switchSession(sess) },
                                onLongClick = { editingAliasSession = sess }
                            ),
                        shape = RectangleShape,
                        color = if (active) AccentBlue.copy(alpha = 0.16f) else Surface2Color,
                        border = BorderStroke(1.dp, if (active) AccentBlue else BorderColor)
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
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
                            if (badge != null) {
                                val bColor = when (badge) {
                                    "error" -> OfflineRed
                                    "done" -> OnlineGreen
                                    else -> AccentBlue
                                }
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(3.dp)
                                        .size(6.dp)
                                        .background(bColor)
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
                        .height(44.dp)
                        .clickable { tabPage = nextPage },
                    shape = RectangleShape,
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
                                is TerminalBlock.Divider -> "D_${b.lineIndex}"
                                is TerminalBlock.Table -> "T_${b.startLineIndex}"
                            }
                        }
                    ) { block ->
                        when (block) {
                            is TerminalBlock.Divider -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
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
                                                if (sliced.isNotEmpty()) copyText(sliced)
                                            }
                                            .padding(end = 6.dp)
                                    )
                                    HorizontalDivider(
                                        modifier = Modifier.weight(1f),
                                        thickness = 1.dp,
                                        color = BorderColor
                                    )
                                }
                            }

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
                                                    copyText(sliced)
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
                    shape = RectangleShape,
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
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clickable {
                                    showPhrases = false
                                    sendCommand("text", phrase)
                                },
                            shape = RectangleShape,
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
                            modifier = Modifier
                                .fillMaxHeight()
                                .clickable {
                                    inputText = phrase
                                    showPhrases = false
                                },
                            shape = RectangleShape,
                            color = SurfaceColor,
                            border = BorderStroke(1.dp, BorderColor)
                        ) {
                            Box(
                                modifier = Modifier.padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(text = "填入", color = AccentBlue, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }

        // Extended Keys Drawer
        if (showKeysDrawer) {
            HorizontalDivider(color = BorderColor)
            val extKeys = listOf(
                listOf("Alt+M" to "M-m", "Shift+Tab" to "BTab", "Tab" to "Tab", "Ctrl+O" to "C-o"),
                listOf("Ctrl+U" to "C-u", "Ctrl+L" to "C-l", "Ctrl+D" to "C-d", "Ctrl+Z" to "C-z"),
                listOf("←" to "Left", "→" to "Right", "Space" to "Space", "退格" to "BSpace"),
                listOf("n + 回车" to "n_enter", "Ctrl+A" to "C-a", "Ctrl+E" to "C-e", "Ctrl+R" to "C-r"),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF12171F))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                extKeys.forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        rowItems.forEach { (label, keyCode) ->
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(34.dp)
                                    .clickable { sendCommand("key", keyCode) },
                                shape = RectangleShape,
                                color = Surface2Color,
                                border = BorderStroke(1.dp, BorderColor)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = label,
                                        color = TextPrimary,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                            }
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
            QuickPill(label = "刷新") {
                Toast.makeText(context, "正在刷新画面...", Toast.LENGTH_SHORT).show()
                scope.launch {
                    pollOnce(requestAll = false, forceRefresh = true)
                    delay(1400L)
                    pollOnce(requestAll = false, forceRefresh = false)
                }
            }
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
                    copyText(reply)
                }
            }
            QuickPill(
                label = "惯用语",
                textColor = if (showPhrases) Color(0xFFE3B341) else TextPrimary,
                bgColor = if (showPhrases) StaleYellow.copy(alpha = 0.18f) else Surface2Color,
                borderColor = if (showPhrases) StaleYellow else BorderColor,
            ) {
                showKeysDrawer = false
                showPhrases = !showPhrases
            }
            QuickPill(
                label = "快捷键",
                textColor = if (showKeysDrawer) Color(0xFFE3B341) else TextPrimary,
                bgColor = if (showKeysDrawer) StaleYellow.copy(alpha = 0.18f) else Surface2Color,
                borderColor = if (showKeysDrawer) StaleYellow else BorderColor,
            ) {
                showPhrases = false
                showKeysDrawer = !showKeysDrawer
            }

            QuickPill(label = if (wrapMode) "横滑看表" else "自动折行") { wrapMode = !wrapMode }

            QuickPill(
                label = "y + 回车",
                textColor = OnlineGreen,
                bgColor = OnlineGreen.copy(alpha = 0.16f),
                borderColor = OnlineGreen.copy(alpha = 0.6f),
            ) { sendCommand("key", "y_enter") }

            QuickPill(label = "Alt+M") { sendCommand("key", "M-m") }
            QuickPill(label = "Shift+Tab") { sendCommand("key", "BTab") }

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

        // 4. Bottom Input Area (strictly equal 44.dp height between input box and send button)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(SurfaceColor)
                .padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 44.dp, max = 120.dp),
                shape = RectangleShape,
                color = BgColor,
                border = BorderStroke(1.dp, BorderColor)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 11.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (inputText.isEmpty()) {
                        Text("输入指令或语音转文字...", color = TextMuted, fontSize = 14.sp)
                    }
                    BasicTextField(
                        value = inputText,
                        onValueChange = { inputText = it },
                        modifier = Modifier.fillMaxWidth(),
                        textStyle = TextStyle(color = TextPrimary, fontSize = 14.sp, lineHeight = 20.sp),
                        cursorBrush = SolidColor(AccentBlue),
                        maxLines = 4,
                    )
                }
            }
            Surface(
                modifier = Modifier
                    .height(44.dp)
                    .clickable {
                        val trimmed = inputText.trimEnd('\n', '\r')
                        if (trimmed.isBlank()) {
                            sendCommand("key", "Enter")
                        } else {
                            inputText = ""
                            sendCommand("text", trimmed)
                        }
                    },
                shape = RectangleShape,
                color = AccentBlue,
                border = BorderStroke(1.dp, AccentBlue)
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 18.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("发送", color = BgColor, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                }
            }
        }
    }

    // Long-press Tab Alias Editor Dialog
    editingAliasSession?.let { sess ->
        var aliasText by remember(sess) { mutableStateOf(config.aliases[sess].orEmpty()) }
        AlertDialog(
        shape = RectangleShape,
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

    if (showGpuDialog) {
        AlertDialog(
        shape = RectangleShape,
            onDismissRequest = { showGpuDialog = false },
            containerColor = SurfaceColor,
            title = { Text("GPU 实时监控", color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (latestGpus.isEmpty()) {
                        Text("暂无 GPU 数据（等待节点上报或无 NVIDIA GPU）", color = TextMuted, fontSize = 13.sp)
                    } else {
                        latestGpus.forEach { g ->
                            val pct = if (g.memTotal > 0) (g.memUsed * 100 / g.memTotal).coerceIn(0, 100) else 0
                            val barColor = when {
                                pct >= 90 -> OfflineRed
                                pct >= 60 -> StaleYellow
                                else -> AccentBlue
                            }
                            Surface(
                                shape = RectangleShape,
                                color = BgColor,
                                border = BorderStroke(1.dp, BorderColor),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("GPU ${g.index} · ${g.name}", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                        Text("${g.util}% · ${g.temp}°C", color = TextMuted, fontSize = 11.sp)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(7.dp)
                                            .clip(RectangleShape)
                                            .background(Surface2Color)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(pct / 100f)
                                                .height(7.dp)
                                                .background(barColor)
                                        )
                                    }
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("显存 ${g.memUsed} / ${g.memTotal} MiB", color = TextMuted, fontSize = 11.sp)
                                        Text("$pct%", color = TextMuted, fontSize = 11.sp)
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        if (g.owners.isEmpty()) {
                                            Surface(
                                                shape = RectangleShape,
                                                color = SurfaceColor,
                                                border = BorderStroke(1.dp, OnlineGreen)
                                            ) {
                                                Text(
                                                    text = "空闲",
                                                    color = OnlineGreen,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 10.sp,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        } else {
                                            g.owners.forEach { o ->
                                                val gb = String.format("%.1fG", o.memMib / 1024.0)
                                                Surface(
                                                    shape = RectangleShape,
                                                    color = SurfaceColor,
                                                    border = BorderStroke(1.dp, BorderColor)
                                                ) {
                                                    Text(
                                                        text = "${o.user} $gb",
                                                        color = TextPrimary,
                                                        fontFamily = FontFamily.Monospace,
                                                        fontSize = 10.sp,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showGpuDialog = false }) { Text("关闭", color = AccentBlue) }
            }
        )
    }

    if (showNodeSwitcher) {
        val mergedNodes = remember(knownNodes, config.recentNodes, config.nodeId) {
            val map = LinkedHashMap<String, NodeSummary>()
            knownNodes.forEach { map[it.nodeId] = it }
            config.recentNodes.forEach { nid ->
                if (!map.containsKey(nid)) map[nid] = NodeSummary(nid, false, 0L)
            }
            if (config.nodeId.isNotBlank() && !map.containsKey(config.nodeId)) {
                map[config.nodeId] = NodeSummary(config.nodeId, false, 0L)
            }
            map.values.toList()
        }
        AlertDialog(
        shape = RectangleShape,
            onDismissRequest = { showNodeSwitcher = false },
            containerColor = SurfaceColor,
            title = { Text("切换节点", color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    mergedNodes.forEach { n ->
                        val isCur = n.nodeId == config.nodeId
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showNodeSwitcher = false
                                    if (!isCur) {
                                        store.save(config.copy(nodeId = n.nodeId))
                                        config = store.load()
                                        screenCache.clear()
                                        sessionBadges.clear()
                                        seenTailHashes.clear()
                                        latestGpus = emptyList()
                                        hasPreloadedAll = false
                                        Toast.makeText(context, "已切换节点：${n.nodeId}", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            shape = RectangleShape,
                            color = BgColor,
                            border = BorderStroke(1.dp, if (isCur) AccentBlue else BorderColor)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(RectangleShape)
                                            .background(if (n.agentOnline) OnlineGreen else OfflineRed)
                                    )
                                    Text(n.nodeId, color = if (isCur) AccentBlue else TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                                }
                                val lagStr = if (n.agentOnline) {
                                    if (n.agentLagMs < 1000L) "${n.agentLagMs.coerceAtLeast(1)}ms" else String.format("%.1fs", n.agentLagMs / 1000.0)
                                } else "离线"
                                Text(lagStr, color = TextMuted, fontSize = 11.sp)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showNodeSwitcher = false
                        showSettings = true
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = BgColor)
                ) { Text("完整设置", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showNodeSwitcher = false }) { Text("关闭", color = TextMuted) }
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
        shape = RectangleShape,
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
        shape = RectangleShape,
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
        shape = RectangleShape,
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
        shape = RectangleShape,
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
                Text("前台刷新频率（后台暂停，Agent 退回 60s）", color = TextMuted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1 to "1s", 0 to "自适应", 2 to "2s", 5 to "5s", 10 to "10s").forEach { (sec, label) ->
                        QuickPill(
                            label = label,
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
                Text("终端字号: ${fontSizeSp.toInt()}pt (2~24)", color = TextMuted, fontSize = 12.sp)
                Slider(
                    value = fontSizeSp,
                    onValueChange = { fontSizeSp = it },
                    valueRange = 2f..24f,
                    steps = 21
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
