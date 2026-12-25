@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class,
)

package com.ramstream.playback.hook

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocal
import androidx.compose.runtime.currentComposer
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.ramstream.playback.hook.nativeui.NativePageBackend
import com.ramstream.playback.hook.nativeui.RamStreamNativeContent
import com.ramstream.playback.hook.nativeui.RamStreamPageBinding
import com.xuncorp.spw.workshop.api.hook.ComposableHook
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.HookRegistrar
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import java.lang.reflect.Method
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Salt Player 1.20.0 (Windows/Steam) 主界面侧边栏 + 原生内嵌页面 Hook。
 *
 * 在原生「音乐库」条目之后追加一行 `RAMStream`（复用宿主原生行样式与主题色），
 * 点击后直接通过宿主 `Navigator` 跳转到 SPW 窗口内的原生 Compose 页面（无需浏览器）。
 */
class SpwSidebarHook(
    private val hostLoader: ClassLoader,
    private val authorized: () -> Boolean,
    private val pageBackend: NativePageBackend,
    private val fallbackOpenWebUi: () -> Unit,
) : AutoCloseable {

    private val logger = Logger.getLogger(SpwSidebarHook::class.java.name)

    @Volatile
    private var sidebarHandle: HookHandle? = null

    @Volatile
    private var pageBinding: RamStreamPageBinding? = null

    @Volatile
    private var navigator: Any? = null

    @Volatile
    private var closed = false

    private lateinit var routeGetter: Method
    private lateinit var pluginIdGetter: Method
    private lateinit var modRouteClass: Class<*>
    private lateinit var ourRouteInstance: Any
    private lateinit var musicLibraryInstance: Any
    private lateinit var localNavigatorGetter: Method
    private lateinit var navigateMethod: Method
    private lateinit var nativeRowMethod: Method
    private lateinit var themeInstance: Any
    private lateinit var colorsMethod: Method

    @Synchronized
    fun install(hooks: HookRegistrar?): Boolean {
        if (closed || hooks == null || !authorized()) return false
        return runCatching {
            val routeItem = loadHost(ROUTE_ITEM)
            routeGetter = routeItem.getMethod("\u0528")
            musicLibraryInstance = loadHost(MUSIC_LIBRARY_CLASS).getField("INSTANCE").get(null)

            modRouteClass = loadHost(MOD_ROUTE_CLASS)
            pluginIdGetter = modRouteClass.getMethod("getPluginId")
            val modRouteCtor = modRouteClass.getConstructor(String::class.java)
            ourRouteInstance = modRouteCtor.newInstance(RamStreamPageBinding.ROUTE_ID)

            val screenRouteClass = loadHost(SCREEN_ROUTE_CLASS)
            val navigatorClass = loadHost(NAVIGATOR_CLASS)
            localNavigatorGetter = loadHost(APP_NAV_CLASS).getMethod("getLocalNavigator")
            navigateMethod = navigatorClass.getMethod("navigate", screenRouteClass)

            val styleClass = loadHost(ROW_STYLE_CLASS)
            nativeRowMethod = styleClass.methods.firstOrNull {
                it.name == "\u037f" && it.parameterCount == 11
            } ?: throw NoSuchMethodException("Salt native sidebar row method not found")

            val themeClass = loadHost(SALT_THEME_CLASS)
            themeInstance = themeClass.getField("INSTANCE").get(null)
            colorsMethod = themeClass.getMethod(
                "getColors",
                androidx.compose.runtime.Composer::class.java,
                Int::class.javaPrimitiveType,
            )

            val binding = RamStreamPageBinding(
                hostLoader = hostLoader,
                wrapProvider = { original ->
                    RamStreamNativeContent.provider(::isOurRoute, pageBackend, original)
                },
                active = { !closed && authorized() },
            )
            binding.install()
            pageBinding = binding

            val rowHook = RamStreamSidebarRowHook(this)
            sidebarHandle = tryInstallRow(hooks, rowHook, "\u037f")
                ?: tryInstallRow(hooks, rowHook, "\u0528")
                ?: throw NoSuchMethodException("Failed to register sidebar afterComposable hook")

            logger.info { "SpwSidebarHook + native page binding installed" }
            true
        }.getOrElse { error ->
            logger.log(Level.WARNING, "SpwSidebarHook install failed", error)
            false
        }
    }

    private fun tryInstallRow(hooks: HookRegistrar, content: ComposableHook, methodName: String): HookHandle? {
        return runCatching {
            hooks.afterComposable(SIDEBAR_CLASS, methodName, SIDEBAR_CALLER, listOf(ROUTE_ITEM), 50, content)
        }.onFailure { error ->
            logger.log(Level.FINE, "afterComposable($methodName) skipped", error)
        }.getOrNull()
    }

    fun isInstalled(): Boolean = !closed && sidebarHandle != null && authorized()

    fun isPageBound(): Boolean = pageBinding?.isInstalled() == true

    internal fun isMusicLibrary(item: Any): Boolean = runCatching {
        routeGetter.invoke(item) === musicLibraryInstance
    }.getOrDefault(false)

    internal fun isOurRoute(route: Any?): Boolean {
        if (route == null || !modRouteClass.isInstance(route)) return false
        return runCatching {
            RamStreamPageBinding.ROUTE_ID == pluginIdGetter.invoke(route)
        }.getOrDefault(false)
    }

    internal fun captureNavigator(composer: androidx.compose.runtime.Composer) {
        if (navigator != null) return
        runCatching {
            @Suppress("UNCHECKED_CAST")
            val local = localNavigatorGetter.invoke(null) as? CompositionLocal<Any?> ?: return
            val resolved = composer.consume(local)
            if (resolved != null) {
                navigator = resolved
            }
        }
    }

    internal fun handleClick() {
        val nav = navigator
        val bound = isPageBound()
        if (nav != null && bound) {
            val ok = runCatching {
                navigateMethod.invoke(nav, ourRouteInstance)
                true
            }.onFailure { err ->
                logger.log(Level.WARNING, "Native page navigate failed", err)
            }.getOrDefault(false)
            if (ok) return
        }
        runCatching { fallbackOpenWebUi() }
            .onFailure { err -> logger.log(Level.WARNING, "Fallback Web UI open failed", err) }
    }

    internal fun invokeNativeRow(
        label: String,
        modifier: Modifier,
        icon: @Composable BoxScope.() -> Unit,
        composer: androidx.compose.runtime.Composer,
    ) {
        runCatching {
            // 与 SPW 1.20.0 原生行签名严格一致：
            // (label, selected, iconRes, isBadge, modifier, onClick, trailing, iconSlot, composer, changed, defaultMask)
            nativeRowMethod.invoke(
                null,
                label,
                false,
                null,
                false,
                modifier,
                null,
                null,
                icon,
                composer,
                0,
                108,
            )
        }.onFailure { err ->
            logger.log(Level.WARNING, "Native row render failed", err)
        }
    }

    internal fun accentColor(composer: androidx.compose.runtime.Composer): Color {
        return runCatching {
            val colors = colorsMethod.invoke(themeInstance, composer, 0)
            val getter = colors.javaClass.getMethod("getHighlight-0d7_KjU")
            val packed = getter.invoke(colors) as? Long ?: return Color(0xFF5B8CFF)
            Color(packed.toULong())
        }.getOrDefault(Color(0xFF5B8CFF))
    }

    private fun loadHost(name: String): Class<*> = Class.forName(name, false, hostLoader)

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        navigator = null
        runCatching { sidebarHandle?.close() }
        sidebarHandle = null
        runCatching { pageBinding?.close() }
        pageBinding = null
    }

    companion object {
        private const val ROUTE_ITEM = "androidx.compose.ui.\u02ad$\u052a"
        private const val SIDEBAR_CLASS = "androidx.compose.ui.\u09dd"
        private const val SIDEBAR_CALLER = "$SIDEBAR_CLASS$\u052f"
        private const val MUSIC_LIBRARY_CLASS = "com.xuncorp.voxzen.ui.navigation.ScreenRoute\$MusicLibrary"
        private const val MOD_ROUTE_CLASS = "com.xuncorp.voxzen.ui.navigation.ScreenRoute\$ModConfigContent"
        private const val SCREEN_ROUTE_CLASS = "com.xuncorp.voxzen.ui.navigation.ScreenRoute"
        private const val NAVIGATOR_CLASS = "com.xuncorp.voxzen.ui.navigation.Navigator"
        private const val APP_NAV_CLASS = "com.xuncorp.voxzen.ui.navigation.AppNavigationKt"
        private const val ROW_STYLE_CLASS = "androidx.compose.ui.\u060b"
        private const val SALT_THEME_CLASS = "com.moriafly.salt.ui.SaltTheme"
    }
}

private class RamStreamSidebarRowHook(private val hook: SpwSidebarHook) : ComposableHook() {
    @Composable
    override fun Content(call: UiHookCall) {
        if (!hook.isInstalled()) return
        val item = call.getArgument(0) ?: return
        if (!hook.isMusicLibrary(item)) return
        hook.captureNavigator(currentComposer)
        val icon: @Composable BoxScope.() -> Unit = { RamStreamGlyph(hook.accentColor(currentComposer)) }
        hook.invokeNativeRow(
            "RAMStream",
            Modifier.fillMaxWidth().clickable { hook.handleClick() },
            icon,
            currentComposer,
        )
    }
}

@Composable
private fun RamStreamGlyph(accent: Color) {
    Canvas(Modifier.size(18.dp)) {
        val w = size.width
        val h = size.height
        val stroke = w * 0.12f
        drawArc(
            color = accent,
            startAngle = 180f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(w * 0.14f, h * 0.24f),
            size = Size(w * 0.72f, h * 0.56f),
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
        drawLine(
            color = accent,
            start = Offset(w * 0.20f, h * 0.62f),
            end = Offset(w * 0.80f, h * 0.62f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawCircle(
            color = accent,
            radius = stroke * 0.95f,
            center = Offset(w * 0.50f, h * 0.78f),
        )
    }
}
