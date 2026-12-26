@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class,
)

package com.ramstream.playback.hook.nativeui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ramstream.cache.CacheData.CacheStats
import com.ramstream.common.config.SourceConfigStore.StoredSource
import com.ramstream.source.lx.LxScriptData.LxScriptEntry
import com.ramstream.source.online.OnlineChartClient
import com.ramstream.source.online.OnlineTrackData.OnlinePlatform
import com.ramstream.source.online.OnlineTrackData.OnlineTrack
import com.ramstream.source.shared.RemoteSourceData.RemoteEntry
import java.util.concurrent.Executors

/**
 * 原生页面依赖的后端操作窄接口（不向 UI 暴露 OkHttp / smbj / 混淆宿主类）。
 */
interface NativePageBackend {
    fun loadSources(): List<StoredSource>
    fun saveSource(source: StoredSource): StoredSource
    fun deleteSource(id: String): Boolean
    fun browse(sourceId: String, path: String): List<RemoteEntry>
    fun playSingle(sourceId: String, entry: RemoteEntry): Boolean
    fun playDirectory(sourceId: String, entries: List<RemoteEntry>, startIndex: Int): Boolean
    fun appendDirectory(sourceId: String, entries: List<RemoteEntry>): Boolean = false
    fun cacheStats(): CacheStats
    fun maxMemoryBytes(): Long
    fun openWebConfig()
    fun loadLxScripts(): List<LxScriptEntry> = emptyList()
    fun activeLxScriptId(): String? = null
    fun activeLxSources(): String = ""
    fun importLxScript(filePath: String): LxScriptEntry =
        throw UnsupportedOperationException("LX runtime not configured")
    fun activateLxScript(id: String): LxScriptEntry =
        throw UnsupportedOperationException("LX runtime not configured")
    fun deleteLxScript(id: String): Boolean = false
    fun searchOnline(platform: OnlinePlatform?, keyword: String): List<OnlineTrack> = emptyList()
    fun fetchChart(chartId: String): List<OnlineTrack> = emptyList()
    fun playOnlineTrack(track: OnlineTrack, quality: String): Boolean = false
    fun appendOnlineTrack(track: OnlineTrack, quality: String): Boolean = false
}

/**
 * Salt 导航内容 lambda 包装器：仅拦截 [RamStreamPageBinding.ROUTE_ID]，
 * 其余所有宿主与第三方插件配置页一律无条件透传给 original。
 */
object RamStreamNativeContent {
    @JvmStatic
    @Suppress("UNCHECKED_CAST")
    fun provider(
        isOurRoute: (Any?) -> Boolean,
        backend: NativePageBackend,
        original: Any,
    ): Any {
        val fallback = original as @Composable (Any) -> Unit
        val wrapped: @Composable (Any) -> Unit = { route ->
            if (!isOurRoute(route)) {
                fallback(route)
            } else {
                RamStreamNativePage(backend)
            }
        }
        return wrapped
    }
}

private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "spw-ramstream-ui-io").apply { isDaemon = true }
}

private val CardBg = Color(0xCC1B202C)
private val ItemBg = Color(0xB8232938)
private val InputBg = Color(0xE0141822)
private val Accent = Color(0xFF5B8CFF)
private val TextPrimary = Color(0xFFEEF1F7)
private val TextMuted = Color(0xFF9BA4B5)
private val Danger = Color(0xFFFF8F9B)
private val DangerBg = Color(0xDD2A1218)

@Composable
fun RamStreamNativePage(backend: NativePageBackend) {
    var sources by remember { mutableStateOf<List<StoredSource>>(emptyList()) }
    var selectedSourceId by remember { mutableStateOf<String?>(null) }
    var currentPath by remember { mutableStateOf("/") }
    var entries by remember { mutableStateOf<List<RemoteEntry>>(emptyList()) }
    var statusText by remember { mutableStateOf("正在读取远程数据源...") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var activeTab by remember { mutableStateOf("remote") } // remote | online | manager
    var editingSource by remember { mutableStateOf<StoredSource?>(null) }

    fun loadDir(sourceId: String, path: String) {
        loading = true
        errorText = null
        currentPath = path
        statusText = "正在懒加载目录：$path"
        ioExecutor.submit {
            runCatching { backend.browse(sourceId, path) }
                .onSuccess { list ->
                    val sorted = list.sortedWith(compareByDescending<RemoteEntry> { it.directory() }.thenBy { it.name() })
                    entries = sorted
                    statusText = "已加载 ${sorted.size} 项（纯内存懒加载，未下载音频）"
                    loading = false
                }
                .onFailure { err ->
                    errorText = err.message ?: err.javaClass.simpleName
                    statusText = "目录加载失败"
                    loading = false
                }
        }
    }

    fun reloadSources(autoSelectId: String? = null) {
        ioExecutor.submit {
            runCatching { backend.loadSources() }
                .onSuccess { list ->
                    sources = list
                    if (list.isEmpty()) {
                        selectedSourceId = null
                        entries = emptyList()
                        statusText = "暂无数据源，请点击右上角「管理数据源」添加 WebDAV / SMB"
                    } else {
                        val target = autoSelectId?.takeIf { id -> list.any { it.id() == id } }
                            ?: selectedSourceId?.takeIf { id -> list.any { it.id() == id } }
                            ?: list.first().id()
                        selectedSourceId = target
                        loadDir(target, "/")
                    }
                }
                .onFailure { err ->
                    errorText = err.message ?: err.javaClass.simpleName
                }
        }
    }

    LaunchedEffect(Unit) {
        reloadSources()
    }

    val stats = remember(statusText, entries) { backend.cacheStats() }
    val maxMb = backend.maxMemoryBytes() / (1024 * 1024)
    val usedMb = String.format("%.1f", stats.currentBytes() / (1024.0 * 1024.0))

    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 顶部标题与操作栏（根容器透明，直接透出 SPW 自定义背景）
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                BasicText(
                    "RAMStream",
                    style = TextStyle(color = TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.SemiBold),
                )
                Spacer(Modifier.height(4.dp))
                BasicText(
                    "缓存 $usedMb / $maxMb MB · 命中 ${stats.hits()} / 未命中 ${stats.misses()} · 合并 ${stats.coalesced()}",
                    style = TextStyle(color = TextMuted, fontSize = 12.sp),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ActionPill("刷新", CardBg, TextPrimary) {
                    reloadSources()
                }
                ActionPill(
                    "远程",
                    if (activeTab == "remote") Accent else CardBg,
                    if (activeTab == "remote") Color.White else TextPrimary,
                ) {
                    activeTab = "remote"
                    editingSource = null
                }
                ActionPill(
                    "在线",
                    if (activeTab == "online") Accent else CardBg,
                    if (activeTab == "online") Color.White else TextPrimary,
                ) {
                    activeTab = "online"
                    editingSource = null
                }
                ActionPill(
                    "数据源",
                    if (activeTab == "manager") Accent else CardBg,
                    if (activeTab == "manager") Color.White else TextPrimary,
                ) {
                    activeTab = "manager"
                    editingSource = null
                }
            }
        }

        if (activeTab == "online") {
            OnlineSearchPanel(
                backend = backend,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            return@Column
        }

        if (activeTab == "manager") {
            SourceManagerPanel(
                sources = sources,
                editing = editingSource,
                onSelectEdit = { editingSource = it },
                onNew = { editingSource = null },
                onSave = { saved ->
                    errorText = null
                    ioExecutor.submit {
                        runCatching { backend.saveSource(saved) }
                            .onSuccess { stored ->
                                editingSource = null
                                activeTab = "remote"
                                statusText = "已保存数据源：${stored.name()}"
                                reloadSources(stored.id())
                            }
                            .onFailure { err ->
                                errorText = err.message ?: err.javaClass.simpleName
                            }
                    }
                },
                onDelete = { id ->
                    errorText = null
                    ioExecutor.submit {
                        runCatching { backend.deleteSource(id) }
                            .onSuccess {
                                if (editingSource?.id() == id) editingSource = null
                                statusText = "已删除数据源：$id"
                                reloadSources()
                            }
                            .onFailure { err ->
                                errorText = err.message ?: err.javaClass.simpleName
                            }
                    }
                },
                onOpenWebFallback = { backend.openWebConfig() },
                errorText = errorText,
            )
            return@Column
        }

        // 数据源切换条
        if (sources.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                sources.forEach { src ->
                    val isSelected = src.id() == selectedSourceId
                    ActionPill(
                        "${src.name()} (${src.type().uppercase()})",
                        if (isSelected) Accent else CardBg,
                        if (isSelected) Color.White else TextPrimary,
                    ) {
                        selectedSourceId = src.id()
                        loadDir(src.id(), "/")
                    }
                }
            }
        }

        // 面包屑与整目录播放按钮
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(CardBg)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionPill("上级", ItemBg, TextPrimary) {
                    val sid = selectedSourceId ?: return@ActionPill
                    val norm = currentPath.replace('\\', '/').trimEnd('/')
                    val idx = norm.lastIndexOf('/')
                    val parent = if (idx <= 0) "/" else norm.substring(0, idx)
                    loadDir(sid, parent)
                }
                BasicText(currentPath, style = TextStyle(color = TextMuted, fontSize = 13.sp))
            }
            val audioFiles = entries.filter { !it.directory() }
            if (audioFiles.isNotEmpty() && selectedSourceId != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    ActionPill("追加全部 (${audioFiles.size})", ItemBg, TextPrimary) {
                        val sid = selectedSourceId ?: return@ActionPill
                        statusText = "正在批量追加到 SPW 当前播放列表..."
                        ioExecutor.submit {
                            val ok = backend.appendDirectory(sid, audioFiles)
                            statusText = if (ok) "已追加 ${audioFiles.size} 首到 SPW 播放列表" else "追加失败，请确认播放引擎就绪"
                        }
                    }
                    ActionPill("播放全部 (${audioFiles.size})", Accent, Color.White) {
                        val sid = selectedSourceId ?: return@ActionPill
                        statusText = "正在将当前目录加入 SPW 原生队列..."
                        ioExecutor.submit {
                            val ok = backend.playDirectory(sid, audioFiles, 0)
                            statusText = if (ok) "已送入 SPW 原生队列（${audioFiles.size} 首）" else "入队失败，请确认播放引擎就绪"
                        }
                    }
                }
            }
        }

        if (errorText != null) {
            BasicText(
                errorText ?: "",
                style = TextStyle(color = Danger, fontSize = 12.sp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(DangerBg)
                    .padding(10.dp),
            )
        } else {
            BasicText(
                if (loading) "$statusText ..." else statusText,
                style = TextStyle(color = TextMuted, fontSize = 12.sp),
            )
        }

        // 目录/文件列表（带滚动条 + 底部避让浮动播放栏）
        val dirListState = rememberLazyListState()
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = dirListState,
                contentPadding = PaddingValues(end = 12.dp, bottom = 96.dp),
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(entries, key = { "${it.directory()}:${it.path()}" }) { entry ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(ItemBg)
                            .clickable {
                                val sid = selectedSourceId ?: return@clickable
                                if (entry.directory()) {
                                    loadDir(sid, entry.path())
                                } else {
                                    statusText = "正在打开：${entry.name()}"
                                    ioExecutor.submit {
                                        val audioList = entries.filter { !it.directory() }
                                        val idx = audioList.indexOfFirst { it.path() == entry.path() }
                                        val ok = if (idx >= 0) {
                                            backend.playDirectory(sid, audioList, idx)
                                        } else {
                                            backend.playSingle(sid, entry)
                                        }
                                        statusText = if (ok) {
                                            "正在 SPW 中播放：${entry.name()}"
                                        } else {
                                            "播放失败：${entry.name()}"
                                        }
                                    }
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        BasicText(
                            (if (entry.directory()) "📁  " else "🎵  ") + entry.name(),
                            style = TextStyle(color = TextPrimary, fontSize = 14.sp),
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(12.dp))
                        BasicText(
                            if (entry.directory()) "目录" else formatSize(entry.contentLength()),
                            style = TextStyle(color = TextMuted, fontSize = 12.sp),
                        )
                        if (!entry.directory()) {
                            Spacer(Modifier.width(8.dp))
                            ActionPill("+", Color(0x33FFFFFF), TextPrimary) {
                                val sid = selectedSourceId ?: return@ActionPill
                                ioExecutor.submit {
                                    val ok = backend.appendDirectory(sid, listOf(entry))
                                    statusText = if (ok) "已追加到播放列表：${entry.name()}" else "追加失败：${entry.name()}"
                                }
                            }
                        }
                    }
                }
            }
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(dirListState),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun OnlineSearchPanel(
    backend: NativePageBackend,
    modifier: Modifier,
) {
    var scripts by remember { mutableStateOf<List<LxScriptEntry>>(emptyList()) }
    var activeScriptId by remember { mutableStateOf<String?>(null) }
    var activeSources by remember { mutableStateOf("") }
    var scriptPathInput by remember { mutableStateOf("") }
    var keyword by remember { mutableStateOf("") }
    var platformFilter by remember { mutableStateOf<OnlinePlatform?>(null) }
    var quality by remember { mutableStateOf("flac") }
    var results by remember { mutableStateOf<List<OnlineTrack>>(emptyList()) }
    var activeChartId by remember { mutableStateOf<String?>(null) }
    var expandSources by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("请先导入 LX 自定义音源 .js 或订阅链接，然后搜索网易云 / QQ音乐 / 酷狗") }
    var error by remember { mutableStateOf<String?>(null) }

    fun refreshScripts() {
        ioExecutor.submit {
            runCatching { backend.loadLxScripts() }
                .onSuccess { list ->
                    scripts = list
                    activeScriptId = backend.activeLxScriptId()
                    activeSources = backend.activeLxSources()
                    if (list.isEmpty()) {
                        expandSources = true
                    }
                }
        }
    }

    LaunchedEffect(Unit) {
        refreshScripts()
    }

    val activeScriptName = scripts.firstOrNull { it.id() == activeScriptId }?.let { "${it.name()} ${it.version()}" }
        ?: "未选择音源"

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // 紧凑型 LX 音源管理栏（可折叠，给搜索结果留出最大空间）
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(CardBg)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    "自动选源（已导入 ${scripts.size} 个 · 当前：$activeScriptName）",
                    style = TextStyle(color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                ActionPill(
                    if (expandSources) "收起" else "音源管理",
                    ItemBg,
                    TextPrimary,
                ) { expandSources = !expandSources }
            }

            if (expandSources) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LabeledField(
                        "LX 音源本地路径或 https:// 订阅链接（重复链接自动覆盖更新）",
                        scriptPathInput,
                        "https://.../source.js 或 C:\\...\\source.js",
                        Modifier.weight(1f),
                    ) { scriptPathInput = it }
                    Box(modifier = Modifier.padding(top = 16.dp)) {
                        ActionPill("导入音源", Accent, Color.White) {
                            val path = scriptPathInput.trim().removeSurrounding("\"")
                            if (path.isEmpty()) return@ActionPill
                            error = null
                            status = "正在下载/加载音源..."
                            ioExecutor.submit {
                                runCatching { backend.importLxScript(path) }
                                    .onSuccess { imported ->
                                        scriptPathInput = ""
                                        status = "已导入并启用音源：${imported.name()} v${imported.version()}"
                                        refreshScripts()
                                    }
                                    .onFailure { err ->
                                        error = err.message ?: err.javaClass.simpleName
                                        status = "导入失败"
                                    }
                            }
                        }
                    }
                }

                if (scripts.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        scripts.forEach { s ->
                            val selected = s.id() == activeScriptId
                            ActionPill(
                                "${s.name()} ${s.version()}",
                                if (selected) Accent else ItemBg,
                                if (selected) Color.White else TextPrimary,
                            ) {
                                ioExecutor.submit {
                                    runCatching { backend.activateLxScript(s.id()) }
                                        .onSuccess {
                                            status = "已切换音源：${s.name()}"
                                            refreshScripts()
                                        }
                                        .onFailure { err -> error = err.message ?: err.javaClass.simpleName }
                                }
                            }
                            ActionPill("×", DangerBg, Danger) {
                                ioExecutor.submit {
                                    backend.deleteLxScript(s.id())
                                    refreshScripts()
                                }
                            }
                        }
                    }
                }
            }
        }

        // 搜索栏 + 平台 + 音质
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(CardBg)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LabeledField("搜索歌曲 / 歌手", keyword, "输入歌名或歌手...", Modifier.weight(1f)) { keyword = it }
                Box(modifier = Modifier.padding(top = 16.dp)) {
                    ActionPill("搜索", Accent, Color.White) {
                        val kw = keyword.trim()
                        if (kw.isEmpty()) return@ActionPill
                        error = null
                        status = "正在搜索 \"$kw\" ..."
                        ioExecutor.submit {
                            runCatching { backend.searchOnline(platformFilter, kw) }
                                .onSuccess { list ->
                                    results = list
                                    status = "找到 ${list.size} 首结果（点击即可通过 LX 音源解析并送入 SPW 播放）"
                                }
                                .onFailure { err ->
                                    error = err.message ?: err.javaClass.simpleName
                                    status = "搜索失败"
                                }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText("平台：", style = TextStyle(color = TextMuted, fontSize = 11.sp))
                ActionPill("全部", if (platformFilter == null) Accent else ItemBg, if (platformFilter == null) Color.White else TextPrimary) {
                    platformFilter = null
                }
                OnlinePlatform.values().forEach { p ->
                    ActionPill(
                        p.displayName(),
                        if (platformFilter == p) Accent else ItemBg,
                        if (platformFilter == p) Color.White else TextPrimary,
                    ) { platformFilter = p }
                }
                Spacer(Modifier.width(12.dp))
                BasicText("音质：", style = TextStyle(color = TextMuted, fontSize = 11.sp))
                listOf("flac", "320k", "128k").forEach { q ->
                    ActionPill(q.uppercase(), if (quality == q) Accent else ItemBg, if (quality == q) Color.White else TextPrimary) {
                        quality = q
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText("榜单：", style = TextStyle(color = TextMuted, fontSize = 11.sp))
                OnlineChartClient.BUILTIN_CHARTS.forEach { chart ->
                    val selected = activeChartId == chart.id()
                    ActionPill(
                        chart.label(),
                        if (selected) Accent else ItemBg,
                        if (selected) Color.White else TextPrimary,
                    ) {
                        activeChartId = chart.id()
                        error = null
                        status = "正在加载「${chart.label()}」..."
                        ioExecutor.submit {
                            runCatching { backend.fetchChart(chart.id()) }
                                .onSuccess { list ->
                                    results = list
                                    status = "${chart.label()} · 共 ${list.size} 首（点击通过 LX 音源解析并在 SPW 播放）"
                                }
                                .onFailure { err ->
                                    error = err.message ?: err.javaClass.simpleName
                                    status = "榜单加载失败"
                                }
                        }
                    }
                }
            }
        }

        if (error != null) {
            BasicText(
                error ?: "",
                style = TextStyle(color = Danger, fontSize = 12.sp),
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(DangerBg).padding(8.dp),
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(status, style = TextStyle(color = TextMuted, fontSize = 12.sp), modifier = Modifier.weight(1f))
                if (results.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    ActionPill("批量加入全部 (${results.size})", ItemBg, TextPrimary) {
                        val snapshot = results.toList()
                        error = null
                        status = "正在批量解析并加入 0/${snapshot.size} ..."
                        ioExecutor.submit {
                            var added = 0
                            for ((idx, track) in snapshot.withIndex()) {
                                val ok = runCatching { backend.appendOnlineTrack(track, quality) }.getOrDefault(false)
                                if (ok) added++
                                status = "正在批量解析并加入 $added/${idx + 1}（共 ${snapshot.size} 首）..."
                            }
                            refreshScripts()
                            status = "批量加入完成：成功 $added/${snapshot.size} 首"
                        }
                    }
                }
            }
        }

        val resultsListState = rememberLazyListState()
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = resultsListState,
                contentPadding = PaddingValues(end = 12.dp, bottom = 96.dp),
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(results, key = { it.stableId() }) { track ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(ItemBg)
                            .clickable {
                                error = null
                                status = "正在通过 LX 音源解析：${track.title()} (${quality.uppercase()})..."
                                ioExecutor.submit {
                                    runCatching { backend.playOnlineTrack(track, quality) }
                                        .onSuccess { ok ->
                                            refreshScripts()
                                            status = if (ok) {
                                                "正在 SPW 中播放：${track.title()} — ${track.artist()}"
                                            } else {
                                                "播放失败：请确认已导入兼容的 LX 音源且 SPW 引擎已就绪"
                                            }
                                        }
                                        .onFailure { err ->
                                            refreshScripts()
                                            error = err.message ?: err.javaClass.simpleName
                                            status = "解析失败"
                                        }
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            BasicText(
                                track.title(),
                                style = TextStyle(color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium),
                            )
                            BasicText(
                                "${track.artist()}${if (track.album().isNotBlank()) " · ${track.album()}" else ""}",
                                style = TextStyle(color = TextMuted, fontSize = 11.sp),
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        BasicText(
                            track.platform().displayName(),
                            style = TextStyle(color = Accent, fontSize = 12.sp),
                        )
                        Spacer(Modifier.width(8.dp))
                        ActionPill("+", Color(0x33FFFFFF), TextPrimary) {
                            error = null
                            status = "正在加入播放列表：${track.title()}..."
                            ioExecutor.submit {
                                runCatching { backend.appendOnlineTrack(track, quality) }
                                    .onSuccess { ok ->
                                        refreshScripts()
                                        status = if (ok) "已加入播放列表：${track.title()}" else "加入失败：${track.title()}"
                                    }
                                    .onFailure { err ->
                                        refreshScripts()
                                        error = err.message ?: err.javaClass.simpleName
                                        status = "加入失败"
                                    }
                            }
                        }
                    }
                }
            }
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(resultsListState),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun SourceManagerPanel(
    sources: List<StoredSource>,
    editing: StoredSource?,
    onSelectEdit: (StoredSource) -> Unit,
    onNew: () -> Unit,
    onSave: (StoredSource) -> Unit,
    onDelete: (String) -> Unit,
    onOpenWebFallback: () -> Unit,
    errorText: String?,
) {
    var id by remember(editing) { mutableStateOf(editing?.id() ?: "") }
    var name by remember(editing) { mutableStateOf(editing?.name() ?: "") }
    var type by remember(editing) { mutableStateOf(editing?.type() ?: "webdav") }
    var url by remember(editing) { mutableStateOf(editing?.url() ?: "") }
    var tlsPolicy by remember(editing) { mutableStateOf(editing?.tlsPolicy() ?: "insecure") }
    var caPemPath by remember(editing) { mutableStateOf(editing?.caPemPath() ?: "") }
    var certPin by remember(editing) { mutableStateOf(editing?.certPinSha256() ?: "") }
    var host by remember(editing) { mutableStateOf(editing?.host() ?: "") }
    var port by remember(editing) { mutableStateOf((editing?.port() ?: 445).toString()) }
    var share by remember(editing) { mutableStateOf(editing?.share() ?: "") }
    var domain by remember(editing) { mutableStateOf(editing?.domain() ?: "") }
    var username by remember(editing) { mutableStateOf(editing?.username() ?: "") }
    var password by remember(editing) { mutableStateOf("") }
    var localError by remember(editing) { mutableStateOf<String?>(null) }

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 左侧：已有数据源列表
        Column(
            modifier = Modifier
                .width(280.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(CardBg)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText("已保存数据源", style = TextStyle(color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold))
                ActionPill("新建", ItemBg, TextPrimary) { onNew() }
            }
            if (sources.isEmpty()) {
                BasicText("暂无数据源", style = TextStyle(color = TextMuted, fontSize = 12.sp))
            } else {
                sources.forEach { src ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (editing?.id() == src.id()) Color(0x445B8CFF) else ItemBg)
                            .clickable { onSelectEdit(src) }
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            BasicText(src.name(), style = TextStyle(color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium))
                            BasicText(
                                "${src.type().uppercase()} · ${if (src.type() == "webdav") src.url() else "${src.host()}/${src.share()}"}",
                                style = TextStyle(color = TextMuted, fontSize = 11.sp),
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        ActionPill("删", DangerBg, Danger) { onDelete(src.id()) }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            ActionPill("在浏览器中打开控制台", ItemBg, TextMuted) { onOpenWebFallback() }
        }

        // 右侧：表单编辑器
        Column(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(12.dp))
                .background(CardBg)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BasicText(
                if (editing == null) "添加远程数据源" else "编辑数据源：${editing.id()}",
                style = TextStyle(color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LabeledField("数据源 ID", id, "home-nas", Modifier.weight(1f)) { id = it }
                LabeledField("显示名称", name, "家庭 NAS / 123pan", Modifier.weight(1f)) { name = it }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText("协议：", style = TextStyle(color = TextMuted, fontSize = 12.sp))
                ActionPill("WebDAV", if (type == "webdav") Accent else ItemBg, if (type == "webdav") Color.White else TextPrimary) {
                    type = "webdav"
                }
                ActionPill("SMB2/3", if (type == "smb") Accent else ItemBg, if (type == "smb") Color.White else TextPrimary) {
                    type = "smb"
                }
            }

            if (type == "webdav") {
                LabeledField("WebDAV 地址", url, "https://webdav.123pan.cn/webdav/Music", Modifier.fillMaxWidth()) { url = it }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicText("TLS：", style = TextStyle(color = TextMuted, fontSize = 12.sp))
                    listOf(
                        "insecure" to "忽略校验",
                        "strict" to "严格校验",
                        "custom_ca" to "自定义 CA",
                        "cert_pin" to "指纹钉扎",
                    ).forEach { (key, label) ->
                        ActionPill(label, if (tlsPolicy == key) Accent else ItemBg, if (tlsPolicy == key) Color.White else TextPrimary) {
                            tlsPolicy = key
                        }
                    }
                }
                if (tlsPolicy == "custom_ca") {
                    LabeledField("CA PEM 路径", caPemPath, "C:\\certs\\nas-ca.pem", Modifier.fillMaxWidth()) { caPemPath = it }
                } else if (tlsPolicy == "cert_pin") {
                    LabeledField("SHA-256 指纹", certPin, "AA:BB:CC:...", Modifier.fillMaxWidth()) { certPin = it }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LabeledField("主机 / IP", host, "192.168.1.10", Modifier.weight(2f)) { host = it }
                    LabeledField("端口", port, "445", Modifier.weight(1f)) { port = it }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LabeledField("共享名", share, "Music", Modifier.weight(1f)) { share = it }
                    LabeledField("域（可选）", domain, "", Modifier.weight(1f)) { domain = it }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LabeledField("用户名（可选）", username, "", Modifier.weight(1f)) { username = it }
                LabeledField(
                    if (editing != null) "密码（留空则保留）" else "密码（可选）",
                    password,
                    "",
                    Modifier.weight(1f),
                    isPassword = true,
                ) { password = it }
            }

            val shownError = localError ?: errorText
            if (!shownError.isNullOrBlank()) {
                BasicText(
                    shownError,
                    style = TextStyle(color = Danger, fontSize = 12.sp),
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(DangerBg).padding(8.dp),
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionPill("保存并连接", Accent, Color.White) {
                    runCatching {
                        val trimmedId = id.trim()
                        val portNum = port.trim().toIntOrNull() ?: if (type == "smb") 445 else 443
                        StoredSource(
                            trimmedId,
                            name.trim().ifEmpty { trimmedId },
                            type,
                            url.trim(),
                            host.trim(),
                            portNum,
                            share.trim(),
                            domain.trim(),
                            username,
                            password,
                            tlsPolicy,
                            caPemPath.trim(),
                            certPin.trim(),
                        )
                    }.onSuccess { built ->
                        localError = null
                        onSave(built)
                    }.onFailure { err ->
                        localError = err.message ?: "输入参数无效"
                    }
                }
                ActionPill("重置", ItemBg, TextPrimary) {
                    onNew()
                    localError = null
                }
            }
        }
    }
}

@Composable
private fun LabeledField(
    label: String,
    value: String,
    placeholder: String,
    modifier: Modifier,
    isPassword: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BasicText(label, style = TextStyle(color = TextMuted, fontSize = 11.sp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(InputBg)
                .padding(horizontal = 10.dp, vertical = 9.dp),
        ) {
            if (value.isEmpty() && placeholder.isNotEmpty()) {
                BasicText(placeholder, style = TextStyle(color = Color(0xFF5F687B), fontSize = 13.sp))
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(color = TextPrimary, fontSize = 13.sp),
                cursorBrush = SolidColor(Accent),
                visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ActionPill(label: String, bg: Color, fg: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(label, style = TextStyle(color = fg, fontSize = 13.sp, fontWeight = FontWeight.Medium))
    }
}

private fun formatSize(bytes: Long): String {
    if (bytes < 0) return "-"
    if (bytes < 1024) return "$bytes B"
    if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0)
    return String.format("%.2f MB", bytes / (1024.0 * 1024.0))
}
