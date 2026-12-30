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
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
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

private data class CachedScreen(
    val text: String,
    val seq: Long,
    val blocks: List<TerminalBlock>,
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
            TmuxPocketRoot(store = store)
        }
    }
}

@Composable
private fun TmuxPocketRoot(store: ConfigStore) {
    var config by remember { mutableStateOf(store.load()) }
    val palette = remember(config.theme) { themeById(config.theme) }
    val colorScheme = if (palette.isLight) {
        lightColorScheme(
            background = palette.bg,
            surface = palette.surface,
            primary = palette.accent,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary,
        )
    } else {
        darkColorScheme(
            background = palette.bg,
            surface = palette.surface,
            primary = palette.accent,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary,
        )
    }
    MaterialTheme(colorScheme = colorScheme) {
        TmuxPocketScreen(
            store = store,
            config = config,
            palette = palette,
            onConfigUpdated = { updated ->
                store.save(updated)
                config = store.load()
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TmuxPocketScreen(
    store: ConfigStore,
    config: AppConfig,
    palette: ThemePalette,
    onConfigUpdated: (AppConfig) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var availableSessions by remember { mutableStateOf(listOf("0", "1", "2", "3", "4", "5", "6", "7")) }
    var tabPage by remember { mutableIntStateOf(0) }
    var activeSession by remember { mutableStateOf("0") }
    var wrapMode by remember { mutableStateOf(true) }
    var showPhrases by remember { mutableStateOf(false) }
    var showKeysDrawer by remember { mutableStateOf(false) }
    var showSearchBar by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var searchCurHit by remember { mutableIntStateOf(-1) }

    val screenCache = remember { mutableStateMapOf<String, CachedScreen>() }
    val sessionBadges = remember { mutableStateMapOf<String, String>() }
    val seenTailHashes = remember { mutableStateMapOf<String, String>() }
    var latestGpus by remember { mutableStateOf<List<GpuInfo>>(emptyList()) }
    var knownNodes by remember { mutableStateOf<List<NodeSummary>>(emptyList()) }
    val pendingCmdIds = remember { mutableSetOf<String>() }
    var hasPreloadedAll by remember { mutableStateOf(false) }
    var lastTelemetrySeq by remember { mutableLongStateOf(0L) }
    var lastTelemetryEnc by remember { mutableStateOf("") }
    var consecutivePollErrors by remember { mutableIntStateOf(0) }
    var usingBackupRelay by remember { mutableStateOf(false) }
    var lastActivityMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var agentOnline by remember { mutableStateOf(false) }
    var agentLagMs by remember { mutableLongStateOf(0L) }
    var errorBanner by remember { mutableStateOf<String?>(null) }

    var inputText by remember { mutableStateOf(store.loadDraft()) }
    var isSending by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(config.relayUrl.isBlank() || config.psk.isBlank()) }
    var showGpuDialog by remember { mutableStateOf(false) }
    var showNodeSwitcher by remember { mutableStateOf(false) }
    var showNewSessionDialog by remember { mutableStateOf(false) }
    var editingAliasSession by remember { mutableStateOf<String?>(null) }
    var pendingUpdate by remember { mutableStateOf<ReleaseInfo?>(null) }
    var isUpdating by remember { mutableStateOf(false) }
    var lastAppCopiedAt by remember { mutableLongStateOf(0L) }
    var pinchFontFloat by remember(config.fontSizeSp) { mutableFloatStateOf(config.fontSizeSp.toFloat()) }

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
    val effectiveRelayUrl = if (usingBackupRelay && config.backupRelayUrl.isNotBlank()) {
        config.backupRelayUrl
    } else {
        config.relayUrl
    }
    val client = remember(effectiveRelayUrl, config.nodeId, config.token) {
        if (effectiveRelayUrl.isNotBlank()) {
            RelayClient(effectiveRelayUrl, config.nodeId, config.token)
        } else {
            null
        }
    }

    val cachedActive = screenCache[activeSession]
    val currentText = cachedActive?.text
        ?: if (config.psk.isBlank() || config.relayUrl.isBlank()) {
            "点击左上角粘贴连接链接即可使用。"
        } else {
            "[等待节点 ${config.nodeId} 推送 Session $activeSession 画面...]"
        }

    val blocks = remember(cachedActive, currentText) {
        cachedActive?.blocks ?: TerminalBlocks.parse(currentText)
    }
    val searchHitBlockIndices = remember(blocks, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) emptyList()
        else blocks.mapIndexedNotNull { idx, b ->
            val hit = when (b) {
                is TerminalBlock.Line -> b.plainLower.contains(q)
                is TerminalBlock.Table -> b.plainLower.contains(q)
                is TerminalBlock.Divider -> false
            }
            if (hit) idx else null
        }
    }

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
        if (autoStick && searchQuery.isBlank() && blocks.isNotEmpty()) {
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
        val curCached = screenCache[reqSession]
        try {
            val res = c.poll(
                activeSession = reqSession,
                extendViewer = true,
                includeAll = requestAll || !hasPreloadedAll,
                forceRefresh = forceRefresh,
                lastSeq = if (!forceRefresh && curCached != null) curCached.seq else 0L,
                lastTelemetrySeq = if (forceRefresh) 0L else lastTelemetrySeq,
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

            if (res.telemetrySeq > 0L) lastTelemetrySeq = res.telemetrySeq
            if (res.telemetryEnc.isNotEmpty() && !res.telemetryUnchanged && res.telemetryEnc != lastTelemetryEnc) {
                lastTelemetryEnc = res.telemetryEnc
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
                            val prevBadge = sessionBadges[s]
                            val prevH = seenTailHashes[s]

                            if (st == "idle_star") {
                                seenTailHashes[s] = h
                                if (prevBadge != "idle_star") {
                                    sessionBadges[s] = "idle_star"
                                    if (prevH != null && s != activeSession) {
                                        Toast.makeText(context, "★ Session $s 已大停（无后台任务）", Toast.LENGTH_SHORT).show()
                                    }
                                }
                                continue
                            }

                            if (prevBadge == "idle_star") {
                                sessionBadges.remove(s)
                            }

                            if (s == activeSession) {
                                seenTailHashes[s] = h
                                sessionBadges.remove(s)
                            } else {
                                if (prevH == null) {
                                    seenTailHashes[s] = h
                                } else if (prevH != h) {
                                    seenTailHashes[s] = h
                                    val nextBadge = when (st) {
                                        "error" -> "error"
                                        "done" -> "done"
                                        else -> "updated"
                                    }
                                    sessionBadges[s] = nextBadge
                                    if (prevBadge != nextBadge && (nextBadge == "error" || nextBadge == "done")) {
                                        val label = if (nextBadge == "error") "检测到异常/OOM" else "任务已完赛"
                                        Toast.makeText(context, "Session $s $label", Toast.LENGTH_SHORT).show()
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
                        val parsed = withContext(Dispatchers.Default) {
                            val plain = e2e.decryptText(snap.screenEnc)
                            CachedScreen(plain, snap.seq, TerminalBlocks.parse(plain))
                        }
                        screenCache[sess] = parsed
                    }
                }
            }

            val respSession = res.activeSession.ifEmpty { reqSession }
            if (res.screenEnc.isNotEmpty() && !res.screenUnchanged) {
                val prev = screenCache[respSession]
                if (forceRefresh || prev == null || prev.seq != res.screenSeq) {
                    lastActivityMs = System.currentTimeMillis()
                    val parsed = withContext(Dispatchers.Default) {
                        val plain = e2e.decryptText(res.screenEnc)
                        CachedScreen(plain, res.screenSeq, TerminalBlocks.parse(plain))
                    }
                    screenCache[respSession] = parsed
                }
            }
        } catch (e: Exception) {
            consecutivePollErrors += 1
            if (consecutivePollErrors >= 3 && config.backupRelayUrl.isNotBlank()) {
                usingBackupRelay = !usingBackupRelay
                consecutivePollErrors = 0
                val msg = if (usingBackupRelay) "主中继异常，已切至备用中继" else "已切回主中继重试"
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            } else if (consecutivePollErrors >= 3) {
                errorBanner = e.message ?: e.toString()
                agentOnline = false
            }
        }
    }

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

    suspend fun sendCommandSuspending(type: String, payload: String): Boolean {
        val c = client
        val e2e = cipher
        if (c == null || e2e == null) {
            showSettings = true
            Toast.makeText(context, "请先配置连接链接", Toast.LENGTH_SHORT).show()
            return false
        }
        return try {
            val enc = withContext(Dispatchers.Default) { e2e.encryptText(payload) }
            val res = c.sendCommand(activeSession, type, enc)
            val cmdId = res.optString("id", "")
            if (cmdId.isNotEmpty()) pendingCmdIds.add(cmdId)
            lastActivityMs = System.currentTimeMillis()
            val msg = when (type) {
                "text" -> formatPreviewToast("已发送成功", payload)
                "new_session" -> "已请求新建 Session $payload"
                else -> "已发送按键：$payload"
            }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            delay(450L)
            pollOnce(requestAll = false, forceRefresh = type == "new_session")
            true
        } catch (e: Exception) {
            Toast.makeText(context, "发送失败（内容已保留）: ${e.message}", Toast.LENGTH_SHORT).show()
            false
        }
    }

    fun sendCommand(type: String, payload: String) {
        scope.launch { sendCommandSuspending(type, payload) }
    }

    fun switchSession(target: String) {
        if (target == activeSession) return
        activeSession = target
        lastActivityMs = System.currentTimeMillis()
        if (sessionBadges[target] != "idle_star") sessionBadges.remove(target)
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
                        val parsed = withContext(Dispatchers.Default) {
                            val plain = e2e.decryptText(enc)
                            CachedScreen(plain, seq, TerminalBlocks.parse(plain))
                        }
                        screenCache[target] = parsed
                    }
                }
                delay(500L)
                pollOnce(requestAll = false, forceRefresh = !screenCache.containsKey(target))
            } catch (e: Exception) {
                errorBanner = e.message
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        // 1. Top Bar (strictly uniform 44.dp square blocks)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.surface)
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Surface(
                modifier = Modifier
                    .weight(0.24f)
                    .height(44.dp)
                    .clickable {
                        if (config.psk.isBlank() || config.relayUrl.isBlank()) showSettings = true
                        else showNodeSwitcher = true
                    },
                shape = RectangleShape,
                color = palette.surface2,
                border = BorderStroke(1.dp, palette.border)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    val dotColor = when {
                        config.psk.isBlank() || config.relayUrl.isBlank() -> palette.textMuted
                        agentOnline && agentLagMs < 12000L -> palette.green
                        agentOnline -> palette.yellow
                        else -> palette.red
                    }
                    Box(modifier = Modifier.size(7.dp).background(dotColor))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = config.nodeId.ifBlank { "未配置" },
                            color = palette.textPrimary,
                            fontSize = 11.sp,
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
                        Text(text = lagText, color = palette.textMuted, fontSize = 9.sp, maxLines = 1)
                    }
                }
            }

            // Top-left GPUINFO block
            Surface(
                modifier = Modifier
                    .height(44.dp)
                    .clickable { showGpuDialog = true },
                shape = RectangleShape,
                color = palette.surface2,
                border = BorderStroke(1.dp, palette.border)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = "GPUINFO",
                        color = palette.accent,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 8.5.sp,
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
                        color = palette.textPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 11.sp
                    )
                }
            }

            val totalPages = ((availableSessions.size + 3) / 4).coerceAtLeast(1)
            val safePage = tabPage.coerceIn(0, totalPages - 1)
            val pageSlice = availableSessions.drop(safePage * 4).take(4)

            Row(
                modifier = Modifier.weight(0.50f),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                pageSlice.forEach { sess ->
                    val active = sess == activeSession
                    val alias = config.aliases[sess].orEmpty()
                    val rawBadge = sessionBadges[sess]
                    val badge = if (rawBadge == "idle_star") "idle_star" else if (!active) rawBadge else null
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .combinedClickable(
                                onClick = { switchSession(sess) },
                                onLongClick = { editingAliasSession = sess }
                            ),
                        shape = RectangleShape,
                        color = if (active) palette.accent.copy(alpha = 0.16f) else palette.surface2,
                        border = BorderStroke(1.dp, if (active) palette.accent else palette.border)
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 2.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = sess,
                                    color = if (active) palette.accent else palette.textMuted,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    lineHeight = 15.sp
                                )
                                if (alias.isNotEmpty()) {
                                    Text(
                                        text = alias,
                                        color = if (active) palette.accent else palette.textMuted,
                                        fontSize = 8.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        lineHeight = 10.sp
                                    )
                                }
                            }
                            if (badge == "idle_star") {
                                Text(
                                    text = "★",
                                    color = if (palette.isLight) Color(0xFFB45309) else Color(0xFFF2C94C),
                                    fontSize = 10.sp,
                                    lineHeight = 10.sp,
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(top = 1.dp, end = 2.dp)
                                )
                            } else if (badge != null) {
                                val bColor = when (badge) {
                                    "error" -> palette.red
                                    "done" -> palette.green
                                    else -> palette.accent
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
                    color = palette.surface2,
                    border = BorderStroke(1.dp, palette.border)
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 5.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "${availableSessions[nStart]}-${availableSessions[nEnd]}▸",
                            color = palette.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            // "+" New tmux session button (supports 8..12 or custom names)
            Surface(
                modifier = Modifier
                    .height(44.dp)
                    .width(30.dp)
                    .clickable { showNewSessionDialog = true },
                shape = RectangleShape,
                color = palette.surface2,
                border = BorderStroke(1.dp, palette.border)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text("+", color = palette.accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        HorizontalDivider(color = palette.border)

        // Search Bar
        if (showSearchBar) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.surface)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .height(32.dp),
                    shape = RectangleShape,
                    color = palette.bg,
                    border = BorderStroke(1.dp, palette.border)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (searchQuery.isEmpty()) {
                            Text("搜索当前会话关键字...", color = palette.textMuted, fontSize = 12.sp)
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = {
                                searchQuery = it
                                searchCurHit = if (it.isBlank()) -1 else 0
                            },
                            singleLine = true,
                            textStyle = TextStyle(color = palette.textPrimary, fontSize = 12.5.sp),
                            cursorBrush = SolidColor(palette.accent),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                val hitLabel = if (searchHitBlockIndices.isEmpty()) "0/0" else "${(searchCurHit.coerceIn(0, searchHitBlockIndices.lastIndex)) + 1}/${searchHitBlockIndices.size}"
                Text(hitLabel, color = palette.textMuted, fontSize = 11.sp, modifier = Modifier.width(34.dp), textAlign = TextAlign.Center)
                QuickPill(label = "↑", palette = palette) {
                    if (searchHitBlockIndices.isNotEmpty()) {
                        searchCurHit = (searchCurHit - 1 + searchHitBlockIndices.size) % searchHitBlockIndices.size
                        autoStick = false
                        scope.launch { listState.animateScrollToItem(searchHitBlockIndices[searchCurHit]) }
                    }
                }
                QuickPill(label = "↓", palette = palette) {
                    if (searchHitBlockIndices.isNotEmpty()) {
                        searchCurHit = (searchCurHit + 1) % searchHitBlockIndices.size
                        autoStick = false
                        scope.launch { listState.animateScrollToItem(searchHitBlockIndices[searchCurHit]) }
                    }
                }
                QuickPill(label = "✕", palette = palette) {
                    showSearchBar = false
                    searchQuery = ""
                    searchCurHit = -1
                }
            }
            HorizontalDivider(color = palette.border)
        }

        if (!errorBanner.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.red.copy(alpha = 0.16f))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(text = errorBanner!!, color = palette.red, fontSize = 12.sp)
            }
        }

        // 2. Terminal View (Structured Tables + Native Dividers + Gutter Copy + Pinch-to-Zoom)
        val latestConfig by rememberUpdatedState(config)
        val latestOnConfigUpdated by rememberUpdatedState(onConfigUpdated)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(palette.bg)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val pressedCount = event.changes.count { it.pressed }
                            if (pressedCount >= 2) {
                                val zoom = event.calculateZoom()
                                if (zoom != 1f && zoom.isFinite()) {
                                    event.changes.forEach { it.consume() }
                                    val next = (pinchFontFloat * zoom).coerceIn(2f, 24f)
                                    pinchFontFloat = next
                                    val nextInt = next.toInt().coerceIn(2, 24)
                                    val curCfg = latestConfig
                                    if (nextInt != curCfg.fontSizeSp) {
                                        latestOnConfigUpdated(curCfg.copy(fontSizeSp = nextInt))
                                    }
                                }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                }
        ) {
            val activeHitBlockIdx = if (searchHitBlockIndices.isNotEmpty() && searchCurHit in searchHitBlockIndices.indices) {
                searchHitBlockIndices[searchCurHit]
            } else -1
            val hitSet = remember(searchHitBlockIndices) { searchHitBlockIndices.toHashSet() }

            SelectionContainer {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 36.dp)
                ) {
                    itemsIndexed(
                        items = blocks,
                        key = { _, b ->
                            when (b) {
                                is TerminalBlock.Line -> "L_${b.lineIndex}"
                                is TerminalBlock.Divider -> "D_${b.lineIndex}"
                                is TerminalBlock.Table -> "T_${b.startLineIndex}"
                            }
                        }
                    ) { blockIdx, block ->
                        val rowHighlight = when {
                            blockIdx == activeHitBlockIdx -> palette.accent.copy(alpha = 0.28f)
                            blockIdx in hitSet -> palette.yellow.copy(alpha = 0.20f)
                            else -> Color.Transparent
                        }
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
                                        color = palette.gutter,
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
                                    HorizontalDivider(modifier = Modifier.weight(1f), thickness = 1.dp, color = palette.border)
                                }
                            }

                            is TerminalBlock.Line -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(rowHighlight),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Text(
                                        text = "${block.lineIndex + 1}",
                                        color = palette.gutter,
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
                                    Text(
                                        text = block.annotated,
                                        color = palette.termText,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = config.fontSizeSp.sp,
                                        lineHeight = (config.fontSizeSp * 1.4f).sp,
                                        softWrap = wrapMode,
                                        modifier = Modifier
                                            .weight(1f)
                                            .then(if (!wrapMode) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
                                    )
                                }
                            }

                            is TerminalBlock.Table -> {
                                StructuredTableBlock(
                                    block = block,
                                    palette = palette,
                                    fontSizeSp = (config.fontSizeSp - 0.5f).coerceAtLeast(2f),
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
                    color = palette.surface.copy(alpha = 0.95f),
                    border = BorderStroke(1.dp, palette.accent),
                    shadowElevation = 6.dp
                ) {
                    Text(
                        text = "↓ 回到底部",
                        color = palette.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp)
                    )
                }
            }
        }

        // Phrases Drawer
        if (showPhrases) {
            HorizontalDivider(color = palette.border)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .background(palette.surface)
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
                            color = palette.surface2,
                            border = BorderStroke(1.dp, palette.border)
                        ) {
                            Text(
                                text = phrase,
                                color = palette.textPrimary,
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
                                    store.saveDraft(phrase)
                                    showPhrases = false
                                },
                            shape = RectangleShape,
                            color = palette.bg,
                            border = BorderStroke(1.dp, palette.border)
                        ) {
                            Box(modifier = Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                                Text(text = "填入", color = palette.accent, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }

        // Extended Keys Drawer
        if (showKeysDrawer) {
            HorizontalDivider(color = palette.border)
            val extKeys = listOf(
                listOf("Alt+M" to "M-m", "Shift+Tab" to "BTab", "Tab" to "Tab", "Ctrl+O" to "C-o"),
                listOf("Ctrl+U" to "C-u", "Ctrl+L" to "C-l", "Ctrl+D" to "C-d", "Ctrl+Z" to "C-z"),
                listOf("←" to "Left", "→" to "Right", "Space" to "Space", "退格" to "BSpace"),
                listOf("n + 回车" to "n_enter", "Ctrl+A" to "C-a", "Ctrl+E" to "C-e", "Ctrl+R" to "C-r"),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.surface)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                extKeys.forEach { rowItems ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        rowItems.forEach { (label, keyCode) ->
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(34.dp)
                                    .clickable { sendCommand("key", keyCode) },
                                shape = RectangleShape,
                                color = palette.surface2,
                                border = BorderStroke(1.dp, palette.border)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = label,
                                        color = palette.textPrimary,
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

        HorizontalDivider(color = palette.border)

        // 3. One-Hand Quick-Action Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.surface)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            QuickPill(label = "刷新", palette = palette) {
                Toast.makeText(context, "正在刷新画面...", Toast.LENGTH_SHORT).show()
                scope.launch {
                    pollOnce(requestAll = false, forceRefresh = true)
                    delay(1400L)
                    pollOnce(requestAll = false, forceRefresh = false)
                }
            }
            QuickPill(
                label = "搜索",
                palette = palette,
                textColor = if (showSearchBar) palette.yellow else palette.textPrimary,
                bgColor = if (showSearchBar) palette.yellow.copy(alpha = 0.16f) else palette.surface2,
                borderColor = if (showSearchBar) palette.yellow else palette.border,
            ) {
                showSearchBar = !showSearchBar
                if (!showSearchBar) { searchQuery = ""; searchCurHit = -1 }
            }
            QuickPill(
                label = "复制最新回复",
                palette = palette,
                textColor = palette.accent,
                bgColor = palette.accent.copy(alpha = 0.16f),
                borderColor = palette.accent,
            ) {
                val reply = ReplyExtractor.extractLatestReply(currentText, config.customRegex)
                if (reply.isEmpty()) Toast.makeText(context, "当前画面无可提取的回复内容", Toast.LENGTH_SHORT).show()
                else copyText(reply)
            }
            QuickPill(
                label = "惯用语",
                palette = palette,
                textColor = if (showPhrases) palette.yellow else palette.textPrimary,
                bgColor = if (showPhrases) palette.yellow.copy(alpha = 0.16f) else palette.surface2,
                borderColor = if (showPhrases) palette.yellow else palette.border,
            ) {
                showKeysDrawer = false
                showPhrases = !showPhrases
            }
            QuickPill(
                label = "快捷键",
                palette = palette,
                textColor = if (showKeysDrawer) palette.yellow else palette.textPrimary,
                bgColor = if (showKeysDrawer) palette.yellow.copy(alpha = 0.16f) else palette.surface2,
                borderColor = if (showKeysDrawer) palette.yellow else palette.border,
            ) {
                showPhrases = false
                showKeysDrawer = !showKeysDrawer
            }
            QuickPill(label = if (wrapMode) "横滑看表" else "自动折行", palette = palette) { wrapMode = !wrapMode }
            QuickPill(
                label = "y + 回车",
                palette = palette,
                textColor = palette.green,
                bgColor = palette.green.copy(alpha = 0.16f),
                borderColor = palette.green.copy(alpha = 0.6f),
            ) { sendCommand("key", "y_enter") }
            QuickPill(label = "Alt+M", palette = palette) { sendCommand("key", "M-m") }
            QuickPill(label = "Shift+Tab", palette = palette) { sendCommand("key", "BTab") }
            QuickPill(
                label = "Ctrl+C",
                palette = palette,
                textColor = palette.red,
                bgColor = palette.red.copy(alpha = 0.14f),
                borderColor = palette.red.copy(alpha = 0.55f),
            ) { sendCommand("key", "C-c") }
            QuickPill(label = "Esc", palette = palette) { sendCommand("key", "Escape") }
            QuickPill(label = "回车", palette = palette) { sendCommand("key", "Enter") }
            QuickPill(label = "↑", palette = palette) { sendCommand("key", "Up") }
            QuickPill(label = "↓", palette = palette) { sendCommand("key", "Down") }
        }

        HorizontalDivider(color = palette.border)

        // 4. Bottom Input Area (equal 44.dp height + draft persistence + confirmed clear)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.surface)
                .padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 44.dp, max = 120.dp),
                shape = RectangleShape,
                color = palette.bg,
                border = BorderStroke(1.dp, palette.border)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 11.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (inputText.isEmpty()) {
                        Text("输入指令或语音转文字（自动防丢草稿）...", color = palette.textMuted, fontSize = 13.5.sp)
                    }
                    BasicTextField(
                        value = inputText,
                        onValueChange = {
                            inputText = it
                            store.saveDraft(it)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        textStyle = TextStyle(color = palette.textPrimary, fontSize = 14.sp, lineHeight = 20.sp),
                        cursorBrush = SolidColor(palette.accent),
                        maxLines = 4,
                    )
                }
            }
            Surface(
                modifier = Modifier
                    .height(44.dp)
                    .clickable(enabled = !isSending) {
                        val trimmed = inputText.trimEnd('\n', '\r')
                        if (trimmed.isBlank()) {
                            sendCommand("key", "Enter")
                        } else {
                            scope.launch {
                                isSending = true
                                try {
                                    val ok = sendCommandSuspending("text", trimmed)
                                    if (ok) {
                                        inputText = ""
                                        store.saveDraft("")
                                    }
                                } finally {
                                    isSending = false
                                }
                            }
                        }
                    },
                shape = RectangleShape,
                color = if (isSending) palette.surface2 else palette.accent,
                border = BorderStroke(1.dp, palette.accent)
            ) {
                Box(modifier = Modifier.padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (isSending) "发送中" else "发送",
                        color = if (isSending) palette.accent else palette.bg,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                }
            }
        }
    }

    // New Session Dialog (supports 8..12 or custom names)
    if (showNewSessionDialog) {
        val suggested = remember(availableSessions) {
            var n = 0
            while (availableSessions.contains(n.toString())) n++
            n.toString()
        }
        var newName by remember(suggested) { mutableStateOf(suggested) }
        AlertDialog(
            shape = RectangleShape,
            onDismissRequest = { showNewSessionDialog = false },
            containerColor = palette.surface,
            title = { Text("新建 tmux 会话", color = palette.textPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("默认推荐下一个空编号（支持 8~12 或字母）：", color = palette.textMuted, fontSize = 12.sp)
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("8", "9", "10", "11", "12").filter { it !in availableSessions }.take(4).forEach { slot ->
                            QuickPill(label = slot, palette = palette) { newName = slot }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    shape = RectangleShape,
                    onClick = {
                        val clean = newName.trim()
                        if (!Regex("^[A-Za-z0-9_.-]{1,32}$").matches(clean)) {
                            Toast.makeText(context, "仅支持字母、数字、._-（1~32字）", Toast.LENGTH_SHORT).show()
                        } else {
                            showNewSessionDialog = false
                            scope.launch {
                                val ok = sendCommandSuspending("new_session", clean)
                                if (ok) {
                                    if (clean !in availableSessions) {
                                        availableSessions = availableSessions + clean
                                    }
                                    delay(700L)
                                    switchSession(clean)
                                }
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.bg)
                ) { Text("创建并切换", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showNewSessionDialog = false }) { Text("取消", color = palette.textMuted) }
            }
        )
    }

    // Long-press Tab Alias Dialog
    editingAliasSession?.let { sess ->
        var aliasText by remember(sess) { mutableStateOf(config.aliases[sess].orEmpty()) }
        AlertDialog(
            shape = RectangleShape,
            onDismissRequest = { editingAliasSession = null },
            containerColor = palette.surface,
            title = { Text("设置 Session $sess 恒常小标题", color = palette.textPrimary, fontWeight = FontWeight.Bold) },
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
                    shape = RectangleShape,
                    onClick = {
                        val updatedMap = config.aliases.toMutableMap()
                        val trimmed = aliasText.trim()
                        if (trimmed.isEmpty()) updatedMap.remove(sess) else updatedMap[sess] = trimmed
                        onConfigUpdated(config.copy(aliases = updatedMap))
                        editingAliasSession = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.bg)
                ) { Text("保存", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { editingAliasSession = null }) { Text("取消", color = palette.textMuted) }
            }
        )
    }

    // GPU Dialog
    if (showGpuDialog) {
        AlertDialog(
            shape = RectangleShape,
            onDismissRequest = { showGpuDialog = false },
            containerColor = palette.surface,
            title = { Text("GPU 实时监控", color = palette.textPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (latestGpus.isEmpty()) {
                        Text("暂无 GPU 数据（等待节点上报或无 NVIDIA GPU）", color = palette.textMuted, fontSize = 13.sp)
                    } else {
                        latestGpus.forEach { g ->
                            val pct = if (g.memTotal > 0) (g.memUsed * 100 / g.memTotal).coerceIn(0, 100) else 0
                            val barColor = when {
                                pct >= 90 -> palette.red
                                pct >= 60 -> palette.yellow
                                else -> palette.accent
                            }
                            Surface(
                                shape = RectangleShape,
                                color = palette.bg,
                                border = BorderStroke(1.dp, palette.border),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("GPU ${g.index} · ${g.name}", color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                        Text("${g.util}% · ${g.temp}°C", color = palette.textMuted, fontSize = 11.sp)
                                    }
                                    Box(modifier = Modifier.fillMaxWidth().height(7.dp).background(palette.surface2)) {
                                        Box(modifier = Modifier.fillMaxWidth(pct / 100f).height(7.dp).background(barColor))
                                    }
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("显存 ${g.memUsed} / ${g.memTotal} MiB", color = palette.textMuted, fontSize = 11.sp)
                                        Text("$pct%", color = palette.textMuted, fontSize = 11.sp)
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        if (g.owners.isEmpty()) {
                                            Surface(shape = RectangleShape, color = palette.surface, border = BorderStroke(1.dp, palette.green)) {
                                                Text("空闲", color = palette.green, fontFamily = FontFamily.Monospace, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                                            }
                                        } else {
                                            g.owners.forEach { o ->
                                                val gb = String.format("%.1fG", o.memMib / 1024.0)
                                                Surface(shape = RectangleShape, color = palette.surface, border = BorderStroke(1.dp, palette.border)) {
                                                    Text("${o.user} $gb", color = palette.textPrimary, fontFamily = FontFamily.Monospace, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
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
            confirmButton = { TextButton(onClick = { showGpuDialog = false }) { Text("关闭", color = palette.accent) } }
        )
    }

    // Multi-Node Switcher Dialog
    if (showNodeSwitcher) {
        val mergedNodes = remember(knownNodes, config.recentNodes, config.nodeId) {
            val map = LinkedHashMap<String, NodeSummary>()
            knownNodes.forEach { map[it.nodeId] = it }
            config.recentNodes.forEach { nid -> if (!map.containsKey(nid)) map[nid] = NodeSummary(nid, false, 0L) }
            if (config.nodeId.isNotBlank() && !map.containsKey(config.nodeId)) {
                map[config.nodeId] = NodeSummary(config.nodeId, false, 0L)
            }
            map.values.toList()
        }
        AlertDialog(
            shape = RectangleShape,
            onDismissRequest = { showNodeSwitcher = false },
            containerColor = palette.surface,
            title = { Text("切换节点", color = palette.textPrimary, fontWeight = FontWeight.Bold) },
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
                                        onConfigUpdated(config.copy(nodeId = n.nodeId))
                                        screenCache.clear()
                                        sessionBadges.clear()
                                        seenTailHashes.clear()
                                        latestGpus = emptyList()
                                        hasPreloadedAll = false
                                        lastTelemetrySeq = 0L
                                        lastTelemetryEnc = ""
                                        Toast.makeText(context, "已切换节点：${n.nodeId}", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            shape = RectangleShape,
                            color = palette.bg,
                            border = BorderStroke(1.dp, if (isCur) palette.accent else palette.border)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(modifier = Modifier.size(8.dp).background(if (n.agentOnline) palette.green else palette.red))
                                    Text(n.nodeId, color = if (isCur) palette.accent else palette.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                                }
                                val lagStr = if (n.agentOnline) {
                                    if (n.agentLagMs < 1000L) "${n.agentLagMs.coerceAtLeast(1)}ms" else String.format("%.1fs", n.agentLagMs / 1000.0)
                                } else "离线"
                                Text(lagStr, color = palette.textMuted, fontSize = 11.sp)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    shape = RectangleShape,
                    onClick = { showNodeSwitcher = false; showSettings = true },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.bg)
                ) { Text("完整设置", fontWeight = FontWeight.Bold) }
            },
            dismissButton = { TextButton(onClick = { showNodeSwitcher = false }) { Text("关闭", color = palette.textMuted) } }
        )
    }

    // Settings Dialog
    if (showSettings) {
        SettingsDialog(
            initial = config,
            palette = palette,
            sessions = availableSessions.take(16),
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
                usingBackupRelay = false
                onConfigUpdated(updated)
                screenCache.clear()
                hasPreloadedAll = false
                showSettings = false
                Toast.makeText(context, "配置已保存", Toast.LENGTH_SHORT).show()
            }
        )
    }

    // Auto-Update Dialog
    pendingUpdate?.let { rel ->
        AlertDialog(
            shape = RectangleShape,
            onDismissRequest = { if (!isUpdating) pendingUpdate = null },
            containerColor = palette.surface,
            title = { Text("发现新版本 ${rel.version}", color = palette.textPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    text = if (isUpdating) "正在下载安装包，请稍候..." else "${rel.notes}\n\n覆盖安装不会丢失已保存的鉴权配置与小标题。",
                    color = palette.textMuted,
                    fontSize = 13.sp,
                )
            },
            confirmButton = {
                Button(
                    shape = RectangleShape,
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
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.bg)
                ) { Text(if (isUpdating) "下载中..." else "立即更新", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                if (!isUpdating) {
                    TextButton(onClick = { pendingUpdate = null }) { Text("稍后", color = palette.textMuted) }
                }
            }
        )
    }
}

@Composable
private fun StructuredTableBlock(
    block: TerminalBlock.Table,
    palette: ThemePalette,
    fontSizeSp: Float,
) {
    val colCount = block.rows.maxOfOrNull { it.size } ?: return
    val colWidths = remember(block.rows) {
        IntArray(colCount) { c ->
            block.rows.maxOf { row ->
                val plain = AnsiParser.stripAnsi(row.getOrElse(c) { "" })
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
        color = palette.tableBg,
        border = BorderStroke(1.dp, palette.border)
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
                        .background(if (isHeader) palette.tableHeaderBg else Color.Transparent)
                ) {
                    for (c in 0 until colCount) {
                        val cellAnnotated = block.annotatedRows.getOrNull(rIdx)?.getOrNull(c) ?: AnsiParser.parse(row.getOrElse(c) { "" })
                        val cellDp = (colWidths[c] * (fontSizeSp * 0.68f) + 18f).dp
                        Box(
                            modifier = Modifier
                                .widthIn(min = cellDp)
                                .border(0.5.dp, palette.border)
                                .padding(horizontal = 7.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = cellAnnotated,
                                color = if (isHeader) palette.textPrimary else palette.termText,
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
    palette: ThemePalette,
    textColor: Color = palette.textPrimary,
    bgColor: Color = palette.surface2,
    borderColor: Color = palette.border,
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
        Box(modifier = Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
            Text(text = label, color = textColor, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun SettingsDialog(
    initial: AppConfig,
    palette: ThemePalette,
    sessions: List<String>,
    onDismiss: () -> Unit,
    onCheckUpdate: () -> Unit,
    onSave: (AppConfig) -> Unit,
) {
    var quickLink by remember { mutableStateOf("") }
    var relayUrl by remember { mutableStateOf(initial.relayUrl) }
    var backupRelayUrl by remember { mutableStateOf(initial.backupRelayUrl) }
    var themeId by remember { mutableStateOf(initial.theme) }
    var nodeId by remember { mutableStateOf(initial.nodeId) }
    var token by remember { mutableStateOf(initial.token) }
    var psk by remember { mutableStateOf(initial.psk) }
    var pollSec by remember { mutableIntStateOf(initial.pollSec) }
    var customRegex by remember { mutableStateOf(initial.customRegex) }
    var fontSizeSp by remember { mutableFloatStateOf(initial.fontSizeSp.toFloat()) }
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
        containerColor = palette.surface,
        title = { Text("设置 (v${BuildConfig.VERSION_NAME})", color = palette.textPrimary, fontWeight = FontWeight.Bold) },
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
                Text("界面皮肤（纯直角终端风）", color = palette.textMuted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    THEMES.forEach { t ->
                        QuickPill(
                            label = t.label,
                            palette = palette,
                            textColor = if (themeId == t.id) palette.accent else palette.textMuted,
                            borderColor = if (themeId == t.id) palette.accent else palette.border,
                        ) { themeId = t.id }
                    }
                }
                OutlinedTextField(value = relayUrl, onValueChange = { relayUrl = it }, label = { Text("主 Relay URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = backupRelayUrl, onValueChange = { backupRelayUrl = it }, label = { Text("备用 Relay URL（可选，断连自动切）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = nodeId, onValueChange = { nodeId = it }, label = { Text("Node ID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = token, onValueChange = { token = it }, label = { Text("Bearer Token") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = psk, onValueChange = { psk = it }, label = { Text("E2E_PSK") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("前台刷新频率（后台暂停，Agent 10s 保活）", color = palette.textMuted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1 to "1s", 0 to "自适应", 2 to "2s", 5 to "5s", 10 to "10s").forEach { (sec, label) ->
                        QuickPill(
                            label = label,
                            palette = palette,
                            textColor = if (pollSec == sec) palette.accent else palette.textMuted,
                            borderColor = if (pollSec == sec) palette.accent else palette.border,
                        ) { pollSec = sec }
                    }
                }
                Text("会话恒常小标题（也可长按顶栏 Tab 修改）", color = palette.textMuted, fontSize = 12.sp)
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
                OutlinedTextField(value = phrasesText, onValueChange = { phrasesText = it }, label = { Text("个人惯用语（每行一条）") }, maxLines = 5, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = customRegex, onValueChange = { customRegex = it }, label = { Text("自定义切分正则（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("终端字号: ${fontSizeSp.toInt()}pt (2~24，支持双指捏合)", color = palette.textMuted, fontSize = 12.sp)
                Slider(value = fontSizeSp, onValueChange = { fontSizeSp = it }, valueRange = 2f..24f, steps = 21)
                TextButton(onClick = onCheckUpdate, modifier = Modifier.fillMaxWidth()) {
                    Text("检查 APK 新版本（覆盖安装保留配置）", color = palette.accent, fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            Button(
                shape = RectangleShape,
                onClick = {
                    val phrases = phrasesText.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
                    val aliases = initial.aliases.toMutableMap()
                    aliasStates.forEach { (k, v) ->
                        if (v.isBlank()) aliases.remove(k) else aliases[k] = v.trim()
                    }
                    onSave(
                        initial.copy(
                            relayUrl = relayUrl.trim(),
                            backupRelayUrl = backupRelayUrl.trim(),
                            theme = themeId,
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
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.bg)
            ) { Text("保存并连接", fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = palette.textMuted) } }
    )
}
