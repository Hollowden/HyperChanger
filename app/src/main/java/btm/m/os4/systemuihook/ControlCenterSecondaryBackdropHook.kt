// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.view.View
import android.view.ViewGroup
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import java.util.Collections
import java.util.WeakHashMap

/** Keeps the rendered main control center under native secondary panels. */
internal class ControlCenterSecondaryBackdropHook(
    private val module: XposedModule,
) {
    private val scheduled = Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val installed = Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val loggedTargets = Collections.synchronizedSet(mutableSetOf<String>())
    private var restoreLogged = false

    fun install(classLoader: ClassLoader) {
        val loaded = runCatching { classLoader.loadClass(MAIN_PANEL_ANIMATOR) }
            .onFailure {
                HookModuleLogger.log(module, ModuleLog.WARN, "HyperChanger", "secondary backdrop class load failed", it)
            }
            .getOrNull()
        HookModuleLogger.log(
            module,
            ModuleLog.INFO,
            "HyperChanger",
            "secondary backdrop class=${loaded?.name ?: "null"} loader=${loaded?.classLoader}",
        )
        loaded?.let(::onClassLoaded)
    }

    fun onClassLoaded(clazz: Class<*>) {
        if (clazz.name != MAIN_PANEL_ANIMATOR || !scheduled.add(clazz)) return
        HookModuleLogger.log(module, ModuleLog.INFO, "HyperChanger", "secondary backdrop onClassLoaded=${clazz.name}")
        if (!installed.add(clazz)) return
        runCatching {
            clazz.methods.filter { it.name == "onAnimUpdate" && it.parameterCount == 1 }
                .forEach { method ->
                    module.hook(method)
                        .setExceptionMode(ExceptionMode.PROTECTIVE)
                        .setId("control-center:secondary-backdrop:anim")
                        .intercept { chain ->
                            val result = chain.proceed()
                            if (chain.args.firstOrNull() == false) {
                                val panel = chain.thisObject
                                logTarget(panel)
                                if (shouldKeepMainPanel(panel)) {
                                    restoreMainPanel(panel)

                                }
                            }
                            result
                        }
                }
            clazz.methods.filter { it.name == "onHidden" && it.parameterCount == 1 }
                .forEach { method ->
                    module.hook(method)
                        .setExceptionMode(ExceptionMode.PROTECTIVE)
                        .setId("control-center:secondary-backdrop:hidden")
                        .intercept { chain ->
                            val panel = chain.thisObject
                            val target = chain.args.firstOrNull()
                            val result = chain.proceed()
                            if (isSecondaryPanel(target)) restoreMainPanel(panel)
                            result
                        }
                }
            HookModuleLogger.log(module, ModuleLog.INFO, "HyperChanger", "Installed secondary backdrop hook")
        }.onFailure {
            installed.remove(clazz)
            HookModuleLogger.log(module, ModuleLog.WARN, "HyperChanger", "Could not install secondary backdrop hook", it)
        }
    }

    private fun logTarget(panel: Any?) {
        val routerHolder = field(panel, "secondaryPanelRouter") ?: return
        val router = call(routerHolder, "get") ?: return
        val targetName = field(router, "target")?.javaClass?.name ?: "null"
        if (loggedTargets.add(targetName)) {
            HookModuleLogger.log(module, ModuleLog.INFO, "HyperChanger", "secondary backdrop target=$targetName")
        }
    }

    private fun shouldKeepMainPanel(panel: Any?): Boolean {
        val routerHolder = field(panel, "secondaryPanelRouter") ?: return false
        val router = call(routerHolder, "get") ?: return false
        val target = field(router, "target")
        return isSecondaryPanel(target)
    }

    private fun isSecondaryPanel(value: Any?): Boolean {
        val name = value?.javaClass?.name ?: return false
        return name.startsWith("miui.systemui.controlcenter.panel.secondary.")
    }

    private fun restoreMainPanel(panel: Any?) {
        val root = call(panel, "getView") as? ViewGroup ?: run {
            if (!restoreLogged) {
                restoreLogged = true
                HookModuleLogger.log(module, ModuleLog.WARN, "HyperChanger", "secondary backdrop root view unavailable")
            }
            return
        }
        root.visibility = View.VISIBLE
        root.alpha = root.alpha.coerceAtLeast(.16f)
        field(panel, "mainPanelContainer")?.let { container ->
            (container as? View)?.let {
                it.visibility = View.VISIBLE
                it.alpha = 1f
            }
        }
        if (!restoreLogged) {
            restoreLogged = true
            val container = field(panel, "mainPanelContainer") as? View
            HookModuleLogger.log(
                module,
                ModuleLog.INFO,
                "HyperChanger",
                "secondary backdrop restored root=${root.visibility}/${root.alpha} container=${container?.visibility}/${container?.alpha}",
            )
        }
    }

    private fun field(target: Any?, name: String): Any? = target?.let {
        generateSequence(it.javaClass) { type -> type.superclass }
            .mapNotNull { type -> runCatching { type.getDeclaredField(name).apply { isAccessible = true } }.getOrNull() }
            .firstOrNull()
            ?.get(it)
    }

    private fun call(target: Any?, name: String): Any? = target?.let {
        generateSequence(it.javaClass) { type -> type.superclass }
            .mapNotNull { type -> type.methods.firstOrNull { method -> method.name == name && method.parameterCount == 0 } }
            .firstOrNull()
            ?.let { method -> runCatching { method.invoke(it) }.getOrNull() }
    }

    private companion object {
        const val MAIN_PANEL_ANIMATOR = "miui.systemui.controlcenter.panel.main.MainPanelAnimController"
    }
}
