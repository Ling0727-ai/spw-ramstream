package com.ramstream.playback.hook

import com.ramstream.playback.hook.nativeui.NativePageBackend
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.util.logging.Logger

/**
 * SPW Direct Hook API（CLASS_TRANSFORM）门面。
 * 统一管理权限校验、SpwPlaybackHook 与 SpwSidebarHook 生命周期，不向核心域暴露混淆类。
 */
@OptIn(UnstableSpwWorkshopApi::class)
class SpwHookBridge(
    private val pageBackend: NativePageBackend,
    private val onOpenConsole: () -> Unit = {},
    private val onTrackLoaded: (String) -> Unit = {},
) {

    private val logger: Logger = Logger.getLogger(SpwHookBridge::class.java.name)

    @Volatile
    private var playbackHook: SpwPlaybackHook? = null

    @Volatile
    private var sidebarHook: SpwSidebarHook? = null

    @Volatile
    private var metadataPresenter: SpwMetadataPresenter? = null

    fun install() {
        if (!isPermissionGranted()) {
            logger.info {
                "CLASS_TRANSFORM permission is not granted; native SPW hooks stay inactive."
            }
            return
        }
        val hooks = WorkshopApi.hookRegistrar
        val pHook = SpwPlaybackHook(
            hostLoader = javaClass.classLoader,
            authorized = ::isPermissionGranted,
            onTrackLoaded = onTrackLoaded,
        )
        playbackHook = pHook
        pHook.install(hooks)
        metadataPresenter = SpwMetadataPresenter(javaClass.classLoader)

        val sHook = SpwSidebarHook(
            hostLoader = javaClass.classLoader,
            authorized = ::isPermissionGranted,
            pageBackend = pageBackend,
            fallbackOpenWebUi = onOpenConsole,
        )
        sidebarHook = sHook
        sHook.install(hooks)
    }

    fun isPermissionGranted(): Boolean = runCatching {
        WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)
    }.getOrDefault(false)

    fun isNativePlaybackReady(): Boolean = playbackHook?.isReady() == true

    fun isSidebarHookInstalled(): Boolean = sidebarHook?.isInstalled() == true

    fun statusSummary(): String {
        val playback = playbackHook?.statusSummary()
            ?: if (isPermissionGranted()) "已授权但尚未安装" else "未授权 CLASS_TRANSFORM"
        val sidebar = when {
            sidebarHook?.isPageBound() == true -> "原生页面已挂载"
            isSidebarHookInstalled() -> "侧边栏已挂载"
            else -> "侧边栏未挂载"
        }
        return "$playback · $sidebar"
    }

    fun playInSpw(
        id: String,
        title: String,
        artist: String,
        album: String,
        loopbackUrl: String,
    ): Boolean {
        val hook = playbackHook ?: return false
        return hook.playTrack(
            SpwPlaybackHook.QueueTrack(
                id = id,
                title = title,
                artist = artist,
                album = album,
                loopbackUrl = loopbackUrl,
            ),
        )
    }

    fun playQueueInSpw(tracks: List<SpwPlaybackHook.QueueTrack>, startIndex: Int): Boolean {
        val hook = playbackHook ?: return false
        return hook.playQueue(tracks, startIndex)
    }

    fun appendQueueInSpw(tracks: List<SpwPlaybackHook.QueueTrack>): Boolean {
        val hook = playbackHook ?: return false
        return hook.appendToQueue(tracks)
    }

    fun publishMetadata(coverBytes: ByteArray?, lyrics: String?): Boolean {
        val presenter = metadataPresenter ?: return false
        return presenter.publish(coverBytes, lyrics)
    }

    fun uninstall() {
        metadataPresenter?.clearOwned()
        metadataPresenter = null
        sidebarHook?.close()
        sidebarHook = null
        playbackHook?.close()
        playbackHook = null
    }
}
