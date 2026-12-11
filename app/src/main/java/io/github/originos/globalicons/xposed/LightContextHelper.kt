package io.github.originos.globalicons.xposed

import android.content.Context
import android.content.res.Configuration
import io.github.originos.globalicons.render.PaletteResolver
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

object LightContextHelper {
    private class FieldHolder(val field: Field?)
    private class PinState(
        var depth: Int,
        val originalContext: Context?,
        val pinnedContext: Context
    )

    private val cacheLock = Any()
    private val pinLock = Any()
    private val appContextCache = WeakHashMap<Context, WeakReference<Context>>()
    private val pinStates = WeakHashMap<Any, PinState>()
    private val mContextFieldCache = ConcurrentHashMap<Class<*>, FieldHolder>()

    class PinnedRedrawContext(
        val previousContext: Context?,
        val changed: Boolean
    ) {
        private val released = AtomicBoolean(false)

        internal fun markReleased(): Boolean = released.compareAndSet(false, true)
    }

    fun isDarkConfiguration(context: Context?): Boolean {
        val config = context?.resources?.configuration ?: return false
        return (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_NO
    }

    fun pinLight(context: Context): Context {
        if (!isDarkConfiguration(context)) {
            return context
        }
        val appCtx = context.applicationContext
        if (appCtx != null && appCtx === context) {
            synchronized(cacheLock) {
                val cached = appContextCache[context]?.get()
                if (cached != null && !isDarkConfiguration(cached)) {
                    return cached
                }
                val pinned = PaletteResolver.createLightPinnedContext(context)
                if (pinned !== context) {
                    if (appContextCache.size > 32) {
                        appContextCache.clear()
                    }
                    appContextCache[context] = WeakReference(pinned)
                }
                return pinned
            }
        }
        return PaletteResolver.createLightPinnedContext(context)
    }

    fun pinRedrawManagerContext(irm: Any?, fallbackContext: Context?): PinnedRedrawContext? {
        if (irm == null) return null
        val field = resolveContextField(irm.javaClass) ?: return null
        return try {
            synchronized(pinLock) {
                val state = pinStates[irm]
                if (state != null) {
                    state.depth += 1
                    val current = field.get(irm) as? Context
                    if (current == null || isDarkConfiguration(current)) {
                        field.set(irm, state.pinnedContext)
                    }
                    return PinnedRedrawContext(state.originalContext, changed = true)
                }

                val prev = field.get(irm) as? Context
                val targetBase = prev ?: fallbackContext ?: return null
                if (!isDarkConfiguration(targetBase)) {
                    return PinnedRedrawContext(prev, changed = false)
                }
                val light = pinLight(targetBase)
                if (light !== prev) {
                    field.set(irm, light)
                    pinStates[irm] = PinState(
                        depth = 1,
                        originalContext = prev,
                        pinnedContext = light
                    )
                    PinnedRedrawContext(prev, changed = true)
                } else {
                    PinnedRedrawContext(prev, changed = false)
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun restoreRedrawManagerContext(irm: Any?, saved: PinnedRedrawContext?) {
        if (irm == null || saved == null || !saved.changed) return
        if (!saved.markReleased()) return
        val field = resolveContextField(irm.javaClass) ?: return
        try {
            synchronized(pinLock) {
                val state = pinStates[irm] ?: return
                state.depth -= 1
                if (state.depth <= 0) {
                    pinStates.remove(irm)
                    field.set(irm, state.originalContext)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun resolveContextField(clazz: Class<*>): Field? {
        mContextFieldCache[clazz]?.let { return it.field }
        var found: Field? = null
        var cur: Class<*>? = clazz
        while (cur != null) {
            found = try {
                cur.getDeclaredField("mContext").apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            }
            if (found != null) break
            cur = cur.superclass
        }
        mContextFieldCache.putIfAbsent(clazz, FieldHolder(found))
        return found
    }
}
