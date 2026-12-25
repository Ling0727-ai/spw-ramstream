package com.ramstream.playback.hook.nativeui

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.logging.Level
import java.util.logging.Logger

/**
 * 可逆替换 Salt Player 1.20.0 (Windows/Steam) 导航 lambda 的 `_block`，
 * 将私有路由 [ROUTE_ID] 映射到本插件的原生 Compose 页面，其他路由一律原样交还宿主。
 */
class RamStreamPageBinding(
    private val hostLoader: ClassLoader,
    private val wrapProvider: (original: Any) -> Any,
    private val active: () -> Boolean,
) : AutoCloseable {

    private val logger = Logger.getLogger(RamStreamPageBinding::class.java.name)

    private var slot: Any? = null
    private var blockField: Field? = null
    private var updateMethod: Method? = null
    private var originalBlock: Any? = null
    private var installedBlock: Any? = null

    @Volatile
    private var closed = false

    @Synchronized
    fun install(): Boolean {
        if (closed || !active()) return false
        return runCatching {
            val singleton = Class.forName(SINGLETON, true, hostLoader)
            val getter = singleton.getMethod(GETTER)
            val targetSlot = getter.invoke(singleton.getField("INSTANCE").get(null))
            val lambdaClass = Class.forName(LAMBDA, false, hostLoader)
            if (!lambdaClass.isInstance(targetSlot)) {
                throw IllegalStateException("Unexpected navigation lambda class: ${targetSlot?.javaClass?.name}")
            }
            val field = lambdaClass.getDeclaredField("_block").apply { isAccessible = true }
            val update = lambdaClass.getMethod("update", Any::class.java)

            val current = field.get(targetSlot)
            val wrappedRaw = wrapProvider(current)
            val replacement = if (lambdaClass.isInstance(wrappedRaw)) field.get(wrappedRaw) else wrappedRaw

            slot = targetSlot
            blockField = field
            updateMethod = update
            originalBlock = current
            update.invoke(targetSlot, replacement)
            installedBlock = replacement
            logger.info { "RamStreamPageBinding installed on $GETTER" }
            true
        }.getOrElse { error ->
            logger.log(Level.WARNING, "RamStreamPageBinding install failed", error)
            false
        }
    }

    fun isInstalled(): Boolean {
        val currentSlot = slot ?: return false
        val field = blockField ?: return false
        val expected = installedBlock ?: return false
        if (closed) return false
        return runCatching { field.get(currentSlot) === expected }.getOrDefault(false)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        val currentSlot = slot
        val field = blockField
        val update = updateMethod
        val prev = originalBlock
        val expected = installedBlock
        if (currentSlot != null && field != null && update != null && prev != null && expected != null) {
            runCatching {
                if (field.get(currentSlot) === expected) {
                    update.invoke(currentSlot, prev)
                }
            }
        }
        installedBlock = null
        originalBlock = null
        slot = null
    }

    companion object {
        const val ROUTE_ID = "com.ramstream.spw-ramstream/native/main"
        private const val SINGLETON =
            "com.xuncorp.voxzen.ui.navigation.ComposableSingletons\$AppNavigation_desktopKt"
        private const val GETTER = "getLambda\$-2079794870\$Voxzen_composeApp"
        private const val LAMBDA = "androidx.compose.runtime.internal.ComposableLambdaImpl"
    }
}
