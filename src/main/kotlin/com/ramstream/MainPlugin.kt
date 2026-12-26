package com.ramstream

import com.ramstream.cache.CacheData.CacheConfig
import com.ramstream.cache.CacheData.CacheStats
import com.ramstream.cache.CachingAudioSource
import com.ramstream.cache.LruChunkCache
import com.ramstream.common.config.SourceConfigStore
import com.ramstream.common.config.SourceConfigStore.StoredSource
import com.ramstream.common.config.SourceConfigTemplate
import com.ramstream.common.logging.SensitiveRedactor
import com.ramstream.metadata.RangeTagParser
import com.ramstream.playback.hook.SpwHookBridge
import com.ramstream.playback.hook.SpwMetadataPresenter
import com.ramstream.playback.hook.SpwPlaybackHook
import com.ramstream.playback.hook.nativeui.NativePageBackend
import com.ramstream.playback.preload.PreloadService
import com.ramstream.proxy.LoopbackProxyServer
import com.ramstream.source.lx.LxQuickJsRuntime
import com.ramstream.source.lx.LxScriptData.LxScriptEntry
import com.ramstream.source.lx.LxScriptStore
import com.ramstream.source.memory.InMemoryAudioSource
import com.ramstream.source.online.OnlineChartClient
import com.ramstream.source.online.OnlineMetadataClient
import com.ramstream.source.online.OnlineSearchClient
import com.ramstream.source.online.OnlineTrackData.OnlinePlatform
import com.ramstream.source.online.OnlineTrackData.OnlineTrack
import com.ramstream.source.http.HttpSourceFactory
import com.ramstream.source.shared.AudioSourceData.ByteRange
import com.ramstream.source.shared.LazyRemoteAudioSource
import com.ramstream.source.shared.RemoteSourceData.RemoteEntry
import com.ramstream.source.shared.SeekableAudioSource
import com.ramstream.source.smb.SmbClientSession
import com.ramstream.source.webdav.WebDavClient
import com.ramstream.webui.ManagementHandler
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.SpwPlugin
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Salt RAMStream 插件唯一入口（Kotlin 宿主适配层）。
 * 装配纯内存 LRU 分块缓存（含 Singleflight）、本机回环 HTTP Range 代理、异步预取服务与离线 Web 管理控制台。
 */
@OptIn(UnstableSpwWorkshopApi::class)
class MainPlugin(pluginContext: PluginContext) : SpwPlugin(pluginContext) {

    private val logger: Logger = Logger.getLogger(MainPlugin::class.java.name)

    @Volatile
    private var chunkCache: LruChunkCache? = null

    @Volatile
    private var preloadService: PreloadService? = null

    @Volatile
    private var proxyServer: LoopbackProxyServer? = null

    @Volatile
    private var managementHandler: ManagementHandler? = null

    @Volatile
    private var activeSource: SeekableAudioSource? = null

    @Volatile
    private var configManager: ConfigManager? = null

    @Volatile
    private var hookBridge: SpwHookBridge? = null

    private val webDavPool = ConcurrentHashMap<String, WebDavClient>()
    private val smbPool = ConcurrentHashMap<String, SmbClientSession>()
    private val tagParser = RangeTagParser()
    private val trackMetadataLoaders = ConcurrentHashMap<String, () -> Pair<ByteArray?, String>>()
    private val metadataGeneration = AtomicLong(0L)
    private val metadataExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "spw-ramstream-metadata").apply { isDaemon = true }
    }

    @Volatile
    private var onlineSearchClient: OnlineSearchClient? = null

    @Volatile
    private var lxRuntime: LxQuickJsRuntime? = null

    @Volatile
    private var lastOpenConsoleFlag: Boolean = false

    private val configListener: (ConfigHelper) -> Unit = { helper ->
        val openNow = helper.get("ui.open_console", false)
        if (openNow && !lastOpenConsoleFlag) {
            proxyServer?.managementUiUrl()?.let { openInBrowser(it) }
        }
        lastOpenConsoleFlag = openNow
        lxRuntime?.setDebugHttpEnabled(helper.get("lx.debug_http", false))
    }

    override fun start() {
        super.start()
        val dataDir = Path.of(System.getProperty("user.home"), ".spw-ramstream")
        val cache = LruChunkCache(CacheConfig.defaults())
        chunkCache = cache

        val preload = PreloadService(cache)
        preloadService = preload

        val server = LoopbackProxyServer()
        proxyServer = server

        val uiUrl = server.managementUiUrl()
        val store = SourceConfigStore(dataDir)
        val lxStore = LxScriptStore(dataDir)
        val searchClient = OnlineSearchClient.createDefault()
        onlineSearchClient = searchClient
        val chartClient = OnlineChartClient(searchClient.httpClient())
        val onlineMetaClient = OnlineMetadataClient(searchClient.httpClient())
        val quickJs = LxQuickJsRuntime(searchClient.httpClient())
        lxRuntime = quickJs

        runCatching {
            val first = lxStore.loadAll().firstOrNull()
            if (first != null) {
                quickJs.loadScript(first, lxStore.readScriptContent(first))
            }
        }.onFailure { err ->
            logger.log(Level.WARNING, "Failed to auto-load saved LX script", err)
        }

        lateinit var bridgeRef: SpwHookBridge

        fun getWebDav(src: StoredSource): WebDavClient =
            webDavPool.computeIfAbsent(src.id()) { WebDavClient.create(src.toWebDavConfig()) }

        fun getSmb(src: StoredSource): SmbClientSession =
            smbPool.computeIfAbsent(src.id()) { SmbClientSession(src.toSmbConfig()) }

        fun evictSourceClient(id: String) {
            webDavPool.remove(id)
            smbPool.remove(id)?.close()
        }

        fun registerMetadataLoader(stableId: String, loader: () -> Pair<ByteArray?, String>) {
            if (trackMetadataLoaders.size > 512) {
                trackMetadataLoaders.clear()
            }
            trackMetadataLoaders[stableId] = loader
        }

        fun dispatchMetadata(stableId: String) {
            val loader = trackMetadataLoaders[stableId] ?: return
            val gen = metadataGeneration.incrementAndGet()
            metadataExecutor.submit {
                if (metadataGeneration.get() != gen) return@submit
                runCatching {
                    val (cover, lyrics) = loader()
                    SpwMetadataPresenter.logDiag(
                        "FETCH id=$stableId coverLen=${cover?.size ?: 0} lyricsLen=${lyrics.length}",
                    )
                    if (metadataGeneration.get() != gen) return@submit
                    bridgeRef.publishMetadata(cover, lyrics)
                }.onFailure { err ->
                    SpwMetadataPresenter.logDiag("FETCH_FAIL id=$stableId ${err.javaClass.simpleName}: ${err.message}")
                    logger.log(Level.FINE, "Failed to load/publish track metadata for $stableId", err)
                }
            }
        }

        fun readSidecarLrc(src: StoredSource, entry: RemoteEntry): String {
            return runCatching {
                val baseName = entry.name().substringBeforeLast('.')
                val targetName = "$baseName.lrc"
                val parentPath = entry.path().substringBeforeLast('/', "")
                val lrcEntry = if (src.type() == "webdav") {
                    val dav = getWebDav(src)
                    dav.listDirectory(parentPath).firstOrNull { !it.directory() && it.name().equals(targetName, ignoreCase = true) }
                        ?: return@runCatching ""
                } else {
                    val smb = getSmb(src)
                    smb.listDirectory(parentPath).firstOrNull { !it.directory() && it.name().equals(targetName, ignoreCase = true) }
                        ?: return@runCatching ""
                }
                val lrcSource = if (src.type() == "webdav") getWebDav(src).openAudio(lrcEntry) else getSmb(src).openAudio(lrcEntry)
                lrcSource.use { s ->
                    val maxLen = minOf(s.length(), 256L * 1024L).toInt()
                    if (maxLen <= 0) return@runCatching ""
                    val bytes = s.readRange(ByteRange(0L, maxLen)).data()
                    String(bytes, StandardCharsets.UTF_8)
                }
            }.getOrDefault("")
        }

        val pageBackend = object : NativePageBackend {
            override fun loadSources(): List<StoredSource> = store.loadAll()

            override fun saveSource(source: StoredSource): StoredSource {
                val saved = store.upsert(source)
                evictSourceClient(saved.id())
                return saved
            }

            override fun deleteSource(id: String): Boolean {
                val deleted = store.deleteById(id)
                evictSourceClient(id)
                return deleted
            }

            override fun browse(sourceId: String, path: String): List<RemoteEntry> {
                val src = store.findById(sourceId) ?: throw IllegalArgumentException("Source not found: $sourceId")
                return if (src.type() == "webdav") {
                    getWebDav(src).listDirectory(path)
                } else {
                    getSmb(src).listDirectory(path)
                }
            }

            override fun playSingle(sourceId: String, entry: RemoteEntry): Boolean =
                playDirectory(sourceId, listOf(entry), 0)

            override fun playDirectory(sourceId: String, entries: List<RemoteEntry>, startIndex: Int): Boolean {
                val src = store.findById(sourceId) ?: return false
                // 真正按需懒加载：入队时不发任何 HEAD/Range/SMB 打开请求，只有播放器实际读取该曲目时才连接！
                val queueTracks = entries.map { entry ->
                    val stableId = "${src.id()}:${entry.path()}"
                    val lazySource = LazyRemoteAudioSource(
                        stableId,
                        entry.name(),
                        entry.contentType(),
                        entry.contentLength(),
                    ) {
                        if (src.type() == "webdav") {
                            getWebDav(src).openAudio(entry)
                        } else {
                            getSmb(src).openAudio(entry)
                        }
                    }
                    val cached = CachingAudioSource(lazySource, cache, false)
                    val url = server.registerSource(cached)
                    registerMetadataLoader(stableId) {
                        val sidecarLyrics = readSidecarLrc(src, entry)
                        val parsed = runCatching { tagParser.parse(cached) }.getOrNull()
                        val lyrics = sidecarLyrics.ifBlank { parsed?.lyrics().orEmpty() }
                        val cover = parsed?.coverBytes()
                        cover to lyrics
                    }
                    SpwPlaybackHook.QueueTrack(
                        id = stableId,
                        title = entry.name().substringBeforeLast('.'),
                        artist = "",
                        album = "",
                        loopbackUrl = url,
                    )
                }
                if (queueTracks.isEmpty()) return false
                val safeStart = startIndex.coerceIn(0, queueTracks.lastIndex)
                val ok = bridgeRef.playQueueInSpw(queueTracks, safeStart)
                if (ok) {
                    dispatchMetadata(queueTracks[safeStart].id)
                }
                return ok
            }

            override fun appendDirectory(sourceId: String, entries: List<RemoteEntry>): Boolean {
                val src = store.findById(sourceId) ?: return false
                val queueTracks = entries.map { entry ->
                    val stableId = "${src.id()}:${entry.path()}"
                    val lazySource = LazyRemoteAudioSource(
                        stableId,
                        entry.name(),
                        entry.contentType(),
                        entry.contentLength(),
                    ) {
                        if (src.type() == "webdav") {
                            getWebDav(src).openAudio(entry)
                        } else {
                            getSmb(src).openAudio(entry)
                        }
                    }
                    val cached = CachingAudioSource(lazySource, cache, false)
                    val url = server.registerSource(cached)
                    registerMetadataLoader(stableId) {
                        val sidecarLyrics = readSidecarLrc(src, entry)
                        val parsed = runCatching { tagParser.parse(cached) }.getOrNull()
                        val lyrics = sidecarLyrics.ifBlank { parsed?.lyrics().orEmpty() }
                        val cover = parsed?.coverBytes()
                        cover to lyrics
                    }
                    SpwPlaybackHook.QueueTrack(
                        id = stableId,
                        title = entry.name().substringBeforeLast('.'),
                        artist = "",
                        album = "",
                        loopbackUrl = url,
                    )
                }
                if (queueTracks.isEmpty()) return false
                return bridgeRef.appendQueueInSpw(queueTracks)
            }

            override fun cacheStats(): CacheStats = cache.stats()
            override fun maxMemoryBytes(): Long = cache.maxMemoryBytes()
            override fun openWebConfig() = openInBrowser(uiUrl)

            override fun loadLxScripts(): List<LxScriptEntry> = lxStore.loadAll()

            override fun activeLxScriptId(): String? = quickJs.activeScript()?.id()

            override fun activeLxSources(): String = quickJs.supportedSourcesSummary()

            override fun importLxScript(filePath: String): LxScriptEntry {
                val imported = lxStore.importAllFromPathOrUrl(filePath, searchClient.httpClient())
                val first = imported.first()
                // 若是订阅清单 JSON 展开了多个脚本，只加载第一个可用脚本而不阻断全部导入
                runCatching {
                    quickJs.loadScript(first, lxStore.readScriptContent(first))
                }.onFailure { err ->
                    logger.log(Level.WARNING, "Imported ${imported.size} plugin(s), but initial QuickJS load failed for ${first.name()}", err)
                }
                return first
            }

            override fun activateLxScript(id: String): LxScriptEntry {
                val entry = lxStore.loadAll().firstOrNull { it.id() == id }
                    ?: throw IllegalArgumentException("找不到音源脚本: $id")
                quickJs.loadScript(entry, lxStore.readScriptContent(entry))
                return entry
            }

            override fun deleteLxScript(id: String): Boolean = lxStore.deleteById(id)

            override fun searchOnline(platform: OnlinePlatform?, keyword: String): List<OnlineTrack> =
                if (platform == null) {
                    searchClient.searchAll(keyword, 15)
                } else {
                    searchClient.search(platform, keyword, 25)
                }

            override fun fetchChart(chartId: String): List<OnlineTrack> =
                chartClient.fetchChart(chartId, 30)

            override fun playOnlineTrack(track: OnlineTrack, quality: String): Boolean {
                // 像 LX Music 一样按平台自动选择对应音源脚本，无需手动切换
                val allScripts = lxStore.loadAll()
                val preferred = when (track.platform()) {
                    OnlinePlatform.WY -> allScripts.firstOrNull { it.name().contains("网易") || it.name().contains("wy", ignoreCase = true) }
                    OnlinePlatform.TX -> allScripts.firstOrNull { it.name().contains("QQ", ignoreCase = true) || it.name().contains("tx", ignoreCase = true) }
                    OnlinePlatform.KG -> allScripts.firstOrNull { it.name().contains("酷狗") || it.name().contains("kg", ignoreCase = true) }
                }
                if (preferred != null && quickJs.activeScript()?.id() != preferred.id()) {
                    quickJs.loadScript(preferred, lxStore.readScriptContent(preferred))
                }

                val resolvedUri = quickJs.resolveMusicUrl(track, quality)
                val remote = HttpSourceFactory.open(
                    track.stableId(),
                    "${track.title()}.$quality",
                    resolvedUri,
                    searchClient.httpClient(),
                    null,
                )
                val cached = CachingAudioSource(remote, cache, false)
                val loopbackUrl = server.registerSource(cached)
                registerMetadataLoader(track.stableId()) {
                    val meta = onlineMetaClient.fetch(track)
                    meta.coverBytes() to meta.lyrics()
                }
                val ok = bridgeRef.playInSpw(
                    track.stableId(),
                    track.title(),
                    track.artist(),
                    track.album(),
                    loopbackUrl,
                )
                if (ok) {
                    dispatchMetadata(track.stableId())
                }
                return ok
            }

            override fun appendOnlineTrack(track: OnlineTrack, quality: String): Boolean {
                val allScripts = lxStore.loadAll()
                val preferred = when (track.platform()) {
                    OnlinePlatform.WY -> allScripts.firstOrNull { it.name().contains("网易") || it.name().contains("wy", ignoreCase = true) }
                    OnlinePlatform.TX -> allScripts.firstOrNull { it.name().contains("QQ", ignoreCase = true) || it.name().contains("tx", ignoreCase = true) }
                    OnlinePlatform.KG -> allScripts.firstOrNull { it.name().contains("酷狗") || it.name().contains("kg", ignoreCase = true) }
                }
                if (preferred != null && quickJs.activeScript()?.id() != preferred.id()) {
                    quickJs.loadScript(preferred, lxStore.readScriptContent(preferred))
                }
                val resolvedUri = quickJs.resolveMusicUrl(track, quality)
                val remote = HttpSourceFactory.open(
                    track.stableId(),
                    "${track.title()}.$quality",
                    resolvedUri,
                    searchClient.httpClient(),
                    null,
                )
                val cached = CachingAudioSource(remote, cache, false)
                val loopbackUrl = server.registerSource(cached)
                registerMetadataLoader(track.stableId()) {
                    val meta = onlineMetaClient.fetch(track)
                    meta.coverBytes() to meta.lyrics()
                }
                return bridgeRef.appendQueueInSpw(
                    listOf(
                        SpwPlaybackHook.QueueTrack(
                            id = track.stableId(),
                            title = track.title(),
                            artist = track.artist(),
                            album = track.album(),
                            loopbackUrl = loopbackUrl,
                        ),
                    ),
                )
            }
        }

        val bridge = SpwHookBridge(
            pageBackend = pageBackend,
            onOpenConsole = { openInBrowser(uiUrl) },
            onTrackLoaded = { stableId -> dispatchMetadata(stableId) },
        )
        bridgeRef = bridge
        hookBridge = bridge
        bridge.install()

        val nativeSink = object : ManagementHandler.NativePlaybackSink {
            override fun play(
                id: String,
                title: String,
                artist: String,
                album: String,
                loopbackUrl: String,
            ): Boolean = bridge.playInSpw(id, title, artist, album, loopbackUrl)

            override fun status(): String = bridge.statusSummary()
        }
        val handler = ManagementHandler(store, cache, server, nativeSink)
        managementHandler = handler
        server.setManagementHandler(handler)

        logger.info {
            "Salt RAMStream started on 127.0.0.1:${server.port()} " +
                "(chunk=${cache.chunkSizeBytes() / 1024}KB, max=${cache.maxMemoryBytes() / (1024 * 1024)}MB, " +
                "spw=${bridge.statusSummary()}, ui=${SensitiveRedactor.redact(uiUrl)})"
        }

        runCatching {
            SourceConfigTemplate.ensureTemplateExists(dataDir)
            writeConsoleLauncher(dataDir, uiUrl)
        }.onFailure { error ->
            logger.log(Level.WARNING, "Failed to write management console launcher", error)
        }

        runCatching {
            val manager = WorkshopApi.manager.createConfigManager()
            configManager = manager
            val config = manager.getConfig()
            lastOpenConsoleFlag = config.get("ui.open_console", false)
            lxRuntime?.setDebugHttpEnabled(config.get("lx.debug_http", false))
            manager.addConfigChangeListener(configListener)
            if (config.get("ui.auto_open_on_start", false)) {
                openInBrowser(uiUrl)
            }
        }.onFailure { error ->
            logger.log(Level.WARNING, "Failed to attach SPW ConfigManager listener", error)
        }

        val pocPath = System.getProperty("ramstream.poc.file")?.takeIf { it.isNotBlank() }
        if (pocPath != null) {
            runCatching {
                val backing = InMemoryAudioSource.fromFile(Path.of(pocPath))
                val cached = CachingAudioSource(backing, cache, true)
                activeSource = cached
                val streamUrl = server.registerSource(cached)
                logger.info {
                    "PoC audio registered (${cached.length()} bytes): ${SensitiveRedactor.redact(streamUrl)}"
                }
            }.onFailure { error ->
                logger.log(Level.WARNING, "Failed to load PoC audio file", error)
            }
        }
    }

    override fun stop() {
        try {
            hookBridge?.uninstall()
            hookBridge = null
            configManager?.removeConfigChangeListener(configListener)
            configManager = null
            preloadService?.close()
            preloadService = null
            managementHandler?.close()
            managementHandler = null
            activeSource?.let { source ->
                proxyServer?.unregisterSource(source.sourceId())
                source.close()
            }
            activeSource = null
            proxyServer?.close()
            proxyServer = null
            chunkCache?.clear()
            chunkCache = null
            webDavPool.clear()
            smbPool.values.forEach { runCatching { it.close() } }
            smbPool.clear()
            lxRuntime?.close()
            lxRuntime = null
            onlineSearchClient = null
            trackMetadataLoaders.clear()
            metadataExecutor.shutdownNow()
            logger.info { "Salt RAMStream stopped cleanly" }
        } finally {
            super.stop()
        }
    }

    private fun openInBrowser(url: String) {
        runCatching {
            // 优先使用 Windows 系统命令打开默认浏览器，不强依赖精简版 jlink 中可能缺失的 java.desktop 模块
            ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start()
            logger.info { "Opened management console in default browser: ${SensitiveRedactor.redact(url)}" }
        }.onFailure { error ->
            logger.log(Level.WARNING, "Failed to open management console in browser", error)
        }
    }

    private fun writeConsoleLauncher(dataDir: Path, uiUrl: String) {
        Files.createDirectories(dataDir)
        Files.writeString(dataDir.resolve("management-url.txt"), uiUrl, StandardCharsets.UTF_8)
        val launcherHtml = """
            <!DOCTYPE html>
            <html lang="zh-CN"><head><meta charset="UTF-8">
            <meta http-equiv="refresh" content="0; url=$uiUrl">
            <title>打开 Salt RAMStream 控制台</title></head>
            <body style="font-family:sans-serif;background:#0f1117;color:#eef1f7;padding:24px;">
              <p>正在打开 <a href="$uiUrl" style="color:#5b8cff;">Salt RAMStream 本机控制台</a>...</p>
            </body></html>
        """.trimIndent()
        Files.writeString(dataDir.resolve("open-console.html"), launcherHtml, StandardCharsets.UTF_8)
    }
}
