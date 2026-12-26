package com.ramstream.playback.hook

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.HookRegistrar
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.AbstractList
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Salt Player 1.20.0 (Windows/Steam) 原生播放队列与 Pisces 流拦截适配器。
 *
 * 思路与签名对齐社区开源实现 Salt-Asmr-One（仅拦截 `ramstream://` 私有协议路径，不干扰本地歌曲与其他插件）：
 * 1. 创建 `PiscesMediaItem`（path = `ramstream://media/<id>`）并提交给 `PlaybackController.setPlaybackQueue + play`；
 * 2. 通过可逆 `Overlay` 拦截列表挂入 `BassStreamInterceptor` 代理；
 * 3. 当引擎请求打开 `ramstream://` 时，调用宿主内置 `HttpRangeBassStream.create-BWLJW6A$Voxzen_composeApp`
 *    直接读取我们 `127.0.0.1` 的纯内存分块 HTTP Range 流。
 */
@OptIn(UnstableSpwWorkshopApi::class)
class SpwPlaybackHook(
    private val hostLoader: ClassLoader,
    private val authorized: () -> Boolean,
    private val onTrackLoaded: (String) -> Unit = {},
) : AutoCloseable {

    data class QueueTrack(
        val id: String,
        val title: String,
        val artist: String,
        val album: String,
        val loopbackUrl: String,
    )

    private val logger = Logger.getLogger(SpwPlaybackHook::class.java.name)
    private val streamUrls = ConcurrentHashMap<String, String>()
    private val overlays = mutableListOf<InstalledOverlay>()

    @Volatile
    private var hookHandle: HookHandle? = null

    private val startHookHandles = mutableListOf<HookHandle>()
    private val submitting = ThreadLocal.withInitial { false }

    @Volatile
    private var expectedStartId: String? = null

    @Volatile
    private var expectedStartDeadlineNanos: Long = 0L

    @Volatile
    private var closed = false

    @Volatile
    private var ready = false

    @Volatile
    private var lastError: String? = null

    // 宿主反射句柄
    private lateinit var itemCtor: Constructor<*>
    private lateinit var itemIdGetter: Method
    private lateinit var itemPathGetter: Method
    private lateinit var playerCurrentGetter: Method
    private lateinit var playerPlayMethod: Method
    private lateinit var controllerInstance: Any
    private lateinit var controllerServiceField: Field
    private lateinit var serviceGetPlayer: Method
    private lateinit var controllerSetQueue: Method
    private lateinit var controllerAddToPlay: Method
    private lateinit var controllerPlay: Method
    private lateinit var engineClass: Class<*>
    private lateinit var resultBoxImpl: Method
    private lateinit var rangeStreamInstance: Any
    private lateinit var rangeStreamOwner: Any
    private lateinit var rangeStreamRuntime: Any
    private lateinit var rangeStreamCreate: Method
    private lateinit var interceptorProxy: Any

    @Synchronized
    fun install(hooks: HookRegistrar?): Boolean {
        if (closed) return false
        if (!authorized()) {
            lastError = "CLASS_TRANSFORM permission not granted"
            return false
        }
        return runCatching {
            resolveHostAbi()
            buildInterceptorProxy()
            if (hooks != null && hookHandle == null) {
                hookHandle = hooks.hookMethod(
                    SERVICE_CLASS,
                    "onPlayerSet",
                    listOf(PLAYER_CLASS),
                    object : MethodHook() {
                        override fun after(call: MethodHookParam) {
                            if (closed || call.throwable != null) return
                            val player = call.args.firstOrNull() ?: return
                            runCatching { attachToPlayer(player) }
                                .onFailure { err -> logger.log(Level.WARNING, "onPlayerSet attach failed", err) }
                        }
                    },
                )
            }
            attachIfServiceReady()
            if (hooks != null && startHookHandles.isEmpty()) {
                installStartBindings(hooks)
            }
            ready = true
            lastError = null
            logger.info { "SpwPlaybackHook installed (attached=${isAttached()})" }
            true
        }.getOrElse { error ->
            lastError = "${error.javaClass.simpleName}: ${error.message}"
            logger.log(Level.WARNING, "SpwPlaybackHook install failed", error)
            false
        }
    }

    fun isReady(): Boolean = !closed && ready && authorized()

    fun isAttached(): Boolean = !closed && overlays.isNotEmpty() && overlays.all { it.isActive() }

    fun statusSummary(): String {
        if (!authorized()) return "未授权 CLASS_TRANSFORM"
        if (!ready) return lastError ?: "未初始化"
        return if (isAttached()) "已连接 Pisces 引擎" else "就绪（等待播放引擎初始化）"
    }

    /**
     * 将单曲直接送入 Salt Player 原生队列并开始播放。
     */
    @Synchronized
    fun playTrack(track: QueueTrack): Boolean = playQueue(listOf(track), 0)

    /**
     * 将一组曲目直接送入 Salt Player 原生队列并从 startIndex 开始播放。
     */
    @Synchronized
    fun playQueue(tracks: List<QueueTrack>, startIndex: Int): Boolean {
        if (tracks.isEmpty() || !isReady()) return false
        return runCatching {
            attachIfServiceReady()
            if (!isAttached()) {
                lastError = "Host playback engine not initialized yet"
                return false
            }
            val items = tracks.mapIndexed { idx, track ->
                val keyPath = "$SCHEME_PREFIX${safeKey(track.id)}_${System.nanoTime()}_$idx"
                streamUrls[keyPath] = track.loopbackUrl
                itemCtor.newInstance(
                    "ramstream:${track.id}",
                    track.title.ifBlank { track.id },
                    track.artist,
                    track.album,
                    track.artist,
                    keyPath,
                )
            }
            val safeStart = startIndex.coerceIn(0, items.lastIndex)
            val targetId = "ramstream:${tracks[safeStart].id}"
            armStartGate(targetId)
            submitting.set(true)
            try {
                controllerSetQueue.invoke(controllerInstance, items, safeStart)
                controllerPlay.invoke(controllerInstance)
            } catch (ex: Throwable) {
                cancelStartGate()
                throw ex
            } finally {
                submitting.remove()
            }
            lastError = null
            true
        }.getOrElse { error ->
            lastError = "${error.javaClass.simpleName}: ${error.message}"
            logger.log(Level.WARNING, "Failed to play track in SPW native queue", error)
            false
        }
    }

    /**
     * 将曲目批量追加到当前 Salt Player 播放列表（不清空队列、不打断当前播放）。
     */
    @Synchronized
    fun appendToQueue(tracks: List<QueueTrack>): Boolean {
        if (tracks.isEmpty() || !isReady()) return false
        return runCatching {
            attachIfServiceReady()
            if (!isAttached()) {
                lastError = "Host playback engine not initialized yet"
                return false
            }
            for ((idx, track) in tracks.withIndex()) {
                val keyPath = "$SCHEME_PREFIX${safeKey(track.id)}_${System.nanoTime()}_$idx"
                streamUrls[keyPath] = track.loopbackUrl
                val item = itemCtor.newInstance(
                    "ramstream:${track.id}",
                    track.title.ifBlank { track.id },
                    track.artist,
                    track.album,
                    track.artist,
                    keyPath,
                )
                controllerAddToPlay.invoke(controllerInstance, item)
            }
            lastError = null
            true
        }.getOrElse { error ->
            lastError = "${error.javaClass.simpleName}: ${error.message}"
            logger.log(Level.WARNING, "Failed to append tracks to SPW native queue", error)
            false
        }
    }

    private fun resolveHostAbi() {
        val itemClass = loadHost(ITEM_CLASS)
        itemCtor = itemClass.getConstructor(
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
        )
        itemIdGetter = itemClass.getMethod(ITEM_ID_GETTER)
        itemPathGetter = itemClass.getMethod(ITEM_PATH_GETTER)

        val playerClass = loadHost(PLAYER_CLASS)
        playerCurrentGetter = playerClass.getMethod(PLAYER_CURRENT_GETTER)
        playerPlayMethod = playerClass.getMethod(PLAYER_PLAY_METHOD)

        val controllerClass = loadHost(CONTROLLER_CLASS)
        controllerInstance = controllerClass.getField("INSTANCE").get(null)
        controllerServiceField = controllerClass.getDeclaredField("service").apply { trySetAccessible() }
        controllerSetQueue = controllerClass.getMethod("setPlaybackQueue", List::class.java, Int::class.javaPrimitiveType)
        controllerAddToPlay = controllerClass.getMethod("addToPlay", itemClass)
        controllerPlay = controllerClass.getMethod("play")

        val serviceSuper = loadHost(SERVICE_SUPER_CLASS)
        serviceGetPlayer = serviceSuper.getMethod("getPlayer")

        engineClass = loadHost(ENGINE_CLASS)
        val resultClass = loadHost("kotlin.Result")
        resultBoxImpl = resultClass.getMethod("box-impl", Any::class.java)

        val streamClass = loadHost(STREAM_CLASS)
        val ownerClass = loadHost(STREAM_OWNER_CLASS)
        val runtimeClass = loadHost(STREAM_RUNTIME_CLASS)
        rangeStreamInstance = streamClass.getField("INSTANCE").get(null)
        rangeStreamOwner = ownerClass.getField("Unspecified").get(null)
        val defaultRuntimeMethod = streamClass.getDeclaredMethod("defaultRuntime").apply { trySetAccessible() }
        rangeStreamRuntime = defaultRuntimeMethod.invoke(rangeStreamInstance)
        rangeStreamCreate = streamClass.getMethod(
            "create-BWLJW6A\$Voxzen_composeApp",
            String::class.java,
            Int::class.javaPrimitiveType,
            runtimeClass,
            ownerClass,
        )
    }

    private fun buildInterceptorProxy() {
        val interceptorInterface = loadHost(INTERCEPTOR_CLASS)
        interceptorProxy = Proxy.newProxyInstance(
            hostLoader,
            arrayOf(interceptorInterface),
        ) { proxy, method, args ->
            when {
                method.declaringClass == Any::class.java -> when (method.name) {
                    "toString" -> "SpwRamStreamInterceptor"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.get(0)
                    else -> throw UnsupportedOperationException(method.name)
                }
                method.isDefault -> InvocationHandler.invokeDefault(proxy, method, *(args ?: emptyArray()))
                method.name == "createStream-_2kQ-ls" && args != null -> handleCreateStream(args)
                else -> null
            }
        }
    }

    private fun handleCreateStream(args: Array<Any?>): Any? {
        val item = args.getOrNull(1) ?: return null
        val path = itemPathGetter.invoke(item) as? String ?: return null
        if (!path.startsWith(SCHEME_PREFIX)) {
            return null // 非本插件路径，放行给宿主默认加载链
        }
        val loopbackUrl = streamUrls[path] ?: return null
        if (closed || !authorized()) return null
        val flags = (args.getOrNull(4) as? Int) ?: 0
        val rawResult = rangeStreamCreate.invoke(
            rangeStreamInstance,
            loopbackUrl,
            flags,
            rangeStreamRuntime,
            rangeStreamOwner,
        )
        return resultBoxImpl.invoke(null, rawResult)
    }

    private fun attachIfServiceReady() {
        val service = controllerServiceField.get(null) ?: return
        val player = serviceGetPlayer.invoke(service) ?: return
        attachToPlayer(player)
    }

    @Synchronized
    private fun attachToPlayer(player: Any) {
        if (closed || !engineClass.isInstance(player) || isAttached()) return
        detachOverlays()

        val playerClass = player.javaClass
        val properties = readField(player, playerClass.getDeclaredField("\u0528"))
        val coordinator = readField(player, playerClass.getDeclaredField("\u0786"))
        val morvanium = readField(coordinator, coordinator.javaClass.getDeclaredField("\u0528"))
        val hash = readField(player, playerClass.getDeclaredField("\u0789"))

        val targets = listOf(
            properties to properties.javaClass.getDeclaredField("\u052f"),
            morvanium to morvanium.javaClass.getDeclaredField("\u0529"),
            hash to hash.javaClass.getDeclaredField("\u052a"),
        )
        for ((owner, field) in targets) {
            field.trySetAccessible()
            @Suppress("UNCHECKED_CAST")
            val previous = field.get(owner) as? List<Any?> ?: continue
            val overlay = InterceptorOverlay(previous, interceptorProxy)
            field.set(owner, overlay)
            overlays.add(InstalledOverlay(owner, field, overlay))
        }
    }

    private fun detachOverlays() {
        for (installed in overlays.asReversed()) {
            installed.overlay.active = false
            runCatching {
                if (installed.field.get(installed.owner) === installed.overlay) {
                    installed.field.set(installed.owner, installed.overlay.delegate)
                }
            }
        }
        overlays.clear()
    }

    private fun readField(owner: Any, field: Field): Any {
        field.trySetAccessible()
        return checkNotNull(field.get(owner)) { "Host field ${field.name} is null" }
    }

    private fun loadHost(name: String): Class<*> = Class.forName(name, false, hostLoader)

    private fun safeKey(raw: String): String =
        raw.lowercase().replace(Regex("[^a-z0-9]"), "_").take(48).ifEmpty { "track" }

    private fun armStartGate(id: String) {
        expectedStartId = id
        expectedStartDeadlineNanos = System.nanoTime() + 30_000_000_000L
    }

    private fun cancelStartGate() {
        expectedStartId = null
    }

    private fun consumeStartGateIfMatched(id: String): Boolean {
        val expected = expectedStartId ?: return false
        if (System.nanoTime() > expectedStartDeadlineNanos || !authorized()) {
            expectedStartId = null
            return false
        }
        if (expected != id) return false
        expectedStartId = null
        return true
    }

    /**
     * 对齐 Salt-Asmr-One 的 PlaybackStartBindings：
     * 切歌时 setPlaybackQueue 会异步加载流，紧接着的 controller.play() 可能早于加载完成而被丢弃；
     * 在宿主 loaded 回调（PiscesPlayer.\u07a3）里补发一次 play()，同时在任意用户手动控制前取消 gate。
     */
    private fun installStartBindings(hooks: HookRegistrar) {
        try {
            val playerClass = loadHost(PLAYER_CLASS)
            playerClass.getDeclaredMethod(PLAYER_LOADED_METHOD)

            startHookHandles.add(
                hooks.hookMethod(
                    PLAYER_CLASS,
                    PLAYER_LOADED_METHOD,
                    emptyList(),
                    object : MethodHook() {
                        override fun after(call: MethodHookParam) {
                            if (closed || call.throwable != null) return
                            runCatching {
                                val player = call.thisObject ?: return
                                val service = controllerServiceField.get(null) ?: return
                                val activePlayer = serviceGetPlayer.invoke(service) ?: return
                                if (player !== activePlayer) return
                                val item = playerCurrentGetter.invoke(player) ?: return
                                val id = itemIdGetter.invoke(item) as? String ?: return
                                if (consumeStartGateIfMatched(id)) {
                                    playerPlayMethod.invoke(player)
                                }
                                if (id.startsWith("ramstream:")) {
                                    onTrackLoaded(id.removePrefix("ramstream:"))
                                }
                            }.onFailure { cancelStartGate() }
                        }
                    },
                ),
            )

            val cancelHook = object : MethodHook() {
                override fun before(call: MethodHookParam) {
                    if (!submitting.get()) {
                        cancelStartGate()
                    }
                }
            }
            for (action in listOf(
                "pause",
                "stop",
                "previous",
                "next",
                "play",
                "releaseAudioEngine",
                "clearPlaybackQueue",
            )) {
                startHookHandles.add(hooks.hookMethod(CONTROLLER_CLASS, action, emptyList(), cancelHook))
            }
            startHookHandles.add(
                hooks.hookMethod(CONTROLLER_CLASS, "setPlaybackQueue", listOf("java.util.List", "int"), cancelHook),
            )
            startHookHandles.add(
                hooks.hookMethod(CONTROLLER_CLASS, "addToPlay", listOf(ITEM_CLASS), cancelHook),
            )
            startHookHandles.add(
                hooks.hookMethod(CONTROLLER_CLASS, "playMusicAt", listOf("int", "boolean"), cancelHook),
            )
            startHookHandles.add(hooks.hookMethod(CONTROLLER_CLASS, "seekTo", listOf("long"), cancelHook))
            startHookHandles.add(hooks.hookMethod(CONTROLLER_CLASS, "seekToQueued", listOf("long"), cancelHook))
            for (action in listOf(PLAYER_PAUSE_METHOD, PLAYER_STOP_METHOD)) {
                startHookHandles.add(hooks.hookMethod(PLAYER_CLASS, action, emptyList(), cancelHook))
            }
            startHookHandles.add(hooks.hookMethod(PLAYER_CLASS, PLAYER_SEEK_METHOD, listOf("long"), cancelHook))
        } catch (ex: Throwable) {
            for (handle in startHookHandles) {
                runCatching { handle.close() }
            }
            startHookHandles.clear()
            logger.log(Level.WARNING, "Optional start bindings unavailable, using plain setPlaybackQueue/play", ex)
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        ready = false
        cancelStartGate()
        streamUrls.clear()
        for (handle in startHookHandles) {
            runCatching { handle.close() }
        }
        startHookHandles.clear()
        runCatching { hookHandle?.close() }
        hookHandle = null
        detachOverlays()
    }

    private class InterceptorOverlay(
        val delegate: List<Any?>,
        val interceptor: Any,
    ) : AbstractList<Any?>() {
        @Volatile
        var active = true

        override val size: Int
            get() = delegate.size + if (active) 1 else 0

        override fun get(index: Int): Any? {
            val enabled = active
            if (enabled && index == 0) return interceptor
            return delegate[index - if (enabled) 1 else 0]
        }
    }

    private class InstalledOverlay(
        val owner: Any,
        val field: Field,
        val overlay: InterceptorOverlay,
    ) {
        fun isActive(): Boolean = overlay.active
    }

    companion object {
        private const val SCHEME_PREFIX = "ramstream://media/"
        private const val ITEM_CLASS = "com.xuncorp.pisces.PiscesMediaItem"
        private const val ITEM_ID_GETTER = "\u037f"
        private const val ITEM_PATH_GETTER = "\u052c"
        private const val PLAYER_CLASS = "com.xuncorp.pisces.PiscesPlayer"
        private const val PLAYER_CURRENT_GETTER = "\u0796"
        private const val PLAYER_PLAY_METHOD = "\u07fe"
        private const val PLAYER_PAUSE_METHOD = "\u07ff"
        private const val PLAYER_STOP_METHOD = "\u0860"
        private const val PLAYER_SEEK_METHOD = "\u052a"
        private const val PLAYER_LOADED_METHOD = "\u07a3"
        private const val ENGINE_CLASS = "com.xuncorp.pisces.\u0529"
        private const val CONTROLLER_CLASS = "com.xuncorp.voxzen.service.PlaybackController"
        private const val SERVICE_CLASS = "com.xuncorp.voxzen.service.PlaybackService"
        private const val SERVICE_SUPER_CLASS = "androidx.compose.ui.\u0cbd"
        private const val INTERCEPTOR_CLASS = "com.xuncorp.pisces.bass.BassStreamInterceptor"
        private const val STREAM_CLASS = "com.xuncorp.voxzen.cast.HttpRangeBassStream"
        private const val STREAM_OWNER_CLASS = "com.xuncorp.voxzen.cast.HttpRangeStreamOwner"
        private const val STREAM_RUNTIME_CLASS = "com.xuncorp.voxzen.cast.BassFileStreamRuntime"
    }
}
