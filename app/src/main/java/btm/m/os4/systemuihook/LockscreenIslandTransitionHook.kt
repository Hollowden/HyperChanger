// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Sends the existing island screen-state event before Keyguard starts its sleep work. */
internal class LockscreenIslandTransitionHook(private val module: XposedModule) {
    private val handler = Handler(Looper.getMainLooper())
    private val installed = Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val scheduled = Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val generation = AtomicInteger()
    private var preferences: SharedPreferences? = null
    private var preferenceListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile private var enabled = false
    private var controller = WeakReference<Any>(null)
    private var contentGetter: Method? = null
    private var sentSleep = false
    private var loggedEvents = 0

    fun install(loader: ClassLoader, prefs: SharedPreferences) {
        if (!ModuleSafetyRuntime.allows(SafetySection.ISLAND)) return
        if (preferences == null) {
            preferences = prefs
            enabled = prefs.getBoolean(KEY_LOCKSCREEN_ISLAND_TRANSITION, false)
            preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == KEY_LOCKSCREEN_ISLAND_TRANSITION) {
                    enabled = prefs.getBoolean(KEY_LOCKSCREEN_ISLAND_TRANSITION, false)
                }
            }.also(prefs::registerOnSharedPreferenceChangeListener)
        }
        listOf(PLUGIN_CONTROLLER, KEYGUARD_CALLBACK).forEach { name ->
            runCatching { loader.loadClass(name) }.getOrNull()?.let(::installClass)
        }
    }

    fun onClassLoaded(clazz: Class<*>) {
        if (preferences == null ||
            clazz.name != PLUGIN_CONTROLLER && clazz.name != KEYGUARD_CALLBACK) return
        synchronized(scheduled) { if (!scheduled.add(clazz)) return }
        // Do not enumerate methods in ClassLoader.loadClass's callback on ART.
        handler.post { installClass(clazz) }
    }

    private fun installClass(clazz: Class<*>) {
        synchronized(installed) { if (!installed.add(clazz)) return }
        runCatching {
            if (clazz.name == PLUGIN_CONTROLLER) {
                val getter = clazz.declaredMethods.first {
                    it.name.startsWith("getContent") && it.parameterCount == 0 &&
                        it.returnType.name == "com.android.systemui.plugins.miui.dynamicisland.DynamicIslandContent"
                }.apply { isAccessible = true }
                clazz.declaredMethods.filter { it.name == "onPluginLoaded" || it.name == "onPluginUnloaded" }
                    .forEach { method ->
                        module.hook(method).setExceptionMode(ExceptionMode.PROTECTIVE)
                            .setId("lockscreen-island:plugin:${method.name}")
                            .intercept { chain ->
                                val result = chain.proceed()
                                if (method.name == "onPluginLoaded") {
                                    controller = WeakReference(chain.thisObject)
                                    contentGetter = getter
                                } else {
                                    controller.clear()
                                    contentGetter = null
                                }
                                result
                            }
                    }
            } else {
                clazz.declaredMethods.filter {
                    it.name == "onStartedGoingToSleep" || it.name == "onStartedWakingUp"
                }.forEach { method ->
                    module.hook(method).setExceptionMode(ExceptionMode.PROTECTIVE)
                        .setId("lockscreen-island:early:${method.name}")
                        .intercept { chain ->
                            val interactive = method.name == "onStartedWakingUp"
                            dispatchScreenState(interactive)
                            chain.proceed()
                        }
                }
            }
            HookModuleLogger.log(module, ModuleLog.INFO, "HyperChanger", "Installed lockscreen island transition target: ${clazz.name}")
        }.onFailure {
            synchronized(installed) { installed.remove(clazz) }
            HookModuleLogger.log(module, ModuleLog.WARN, "HyperChanger", "Lockscreen island transition unavailable: ${clazz.name}", it)
        }
    }

    private fun dispatchScreenState(interactive: Boolean) {
        val sequence = generation.incrementAndGet()
        val update = Runnable {
            if (sequence != generation.get() || !ModuleSafetyRuntime.allows(SafetySection.ISLAND)) return@Runnable
            if (!enabled && !(interactive && sentSleep)) return@Runnable
            runCatching {
                val owner = controller.get() ?: return@Runnable
                val content = contentGetter?.invoke(owner) ?: return@Runnable
                val event = Bundle().apply {
                    putString("action_key", "action_screen_on")
                    putBoolean("extra_is_screen_on", interactive)
                }
                content.javaClass.getMethod("handleDynamicIsland", Bundle::class.java).invoke(content, event)
                sentSleep = !interactive
                if (loggedEvents++ < 4) {
                    HookModuleLogger.log(module, ModuleLog.INFO, "HyperChanger", "Early island screen state: $interactive")
                }
            }.onFailure {
                HookModuleLogger.log(module, ModuleLog.WARN, "HyperChanger", "Could not hand off island screen state", it)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) update.run() else handler.postAtFrontOfQueue(update)
    }

    private companion object {
        const val PLUGIN_CONTROLLER = "com.android.systemui.statusbar.notification.DynamicIslandPluginController"
        const val KEYGUARD_CALLBACK = "com.android.systemui.keyguard.KeyguardService\$2"
    }
}
