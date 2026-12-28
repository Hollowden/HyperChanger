// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import android.graphics.drawable.Drawable
import io.github.libxposed.api.XposedInterface.ExceptionMode

/** Native adapter for optional SF-style glyphs. It changes only QSTile.State.icon. */
internal class ControlCenterSfIconHook(private val module: HyperSystemUiModule) {
    private var installed = false

    fun install(loader: ClassLoader, preferences: SharedPreferences) {
        if (installed || !ModuleSafetyRuntime.allows(SafetySection.CONTROL_CENTER)) return
        val klass = runCatching { loader.loadClass("miui.systemui.controlcenter.qs.tileview.QSTileItemIconView") }.getOrNull() ?: return
        hook(klass, preferences)
    }

    fun onClassLoaded(loadedClass: Class<*>, preferences: SharedPreferences) {
        if (installed || loadedClass.name != "miui.systemui.controlcenter.qs.tileview.QSTileItemIconView") return
        hook(loadedClass, preferences)
    }

    private fun hook(klass: Class<*>, preferences: SharedPreferences) {
        val method = klass.methods.firstOrNull { it.name == "updateIcon" && it.parameterCount == 5 } ?: return
        module.hook(method)
            .setExceptionMode(ExceptionMode.PROTECTIVE)
            .setId("hyperchanger:control-center-sf-icons")
            .intercept { chain ->
                // QSTileItemIconView.updateIcon rebuilds the drawable from State.icon.
                // Apply the replacement after the vendor method finishes so it cannot
                // immediately overwrite the SF glyph with the original icon.
                val result = chain.proceed()
                applyIcon(chain.thisObject, chain.getArg(0), preferences)
                result
            }
        installed = true
    }

    private fun applyIcon(view: Any?, state: Any?, preferences: SharedPreferences) {
        if (view == null || state == null) return
        val settings = readControlCenterSfIconSettings(preferences)
        if (!settings.enabled) return
        val spec = readSpec(state) ?: return
        if (spec !in settings.enabledSpecs) return
        val entry = CcSfIconCatalog.entry(spec) ?: return
        val context = view as? Context ?: runCatching {
            view.javaClass.getMethod("getContext").invoke(view) as? Context
        }.getOrNull() ?: return
        val drawableId = if (settings.animations && entry.animatedDrawable != null) entry.animatedDrawable else entry.drawable
        val drawable = loadDrawable(context, drawableId) ?: return
        val loader = view.javaClass.classLoader ?: return
        val iconClass = sequenceOf(
            "miui.systemui.controlcenter.qs.DrawableIcon",
            "miui.systemui.quicksettings.DrawableIcon",
        ).mapNotNull { name -> runCatching { loader.loadClass(name) }.getOrNull() }.firstOrNull() ?: return
        val icon = runCatching { iconClass.getConstructor(Drawable::class.java).newInstance(drawable) }.getOrNull() ?: return
        runCatching { findField(state.javaClass, "icon")?.set(state, icon) }
    }

    private fun readSpec(state: Any): String? = runCatching {
        findField(state.javaClass, "spec")?.get(state)?.toString()?.trim()?.lowercase()
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun findField(type: Class<*>, name: String): java.lang.reflect.Field? =
        generateSequence(type) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.name == name }
            ?.apply { isAccessible = true }

    private fun loadDrawable(context: Context, id: Int): Drawable? = runCatching {
        context.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
            .resources.getDrawable(id, null).mutate()
    }.getOrNull()
}
