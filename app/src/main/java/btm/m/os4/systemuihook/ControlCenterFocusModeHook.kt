// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import btm.m.os4.systemuihook.ModuleLog as Log
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.roundToInt

/** Keeps the native Do Not Disturb tile and its listeners; changes only the wide card face. */
internal class ControlCenterFocusModeHook(
    private val module: XposedModule,
    private val tr: (Context, String, String) -> String,
) {
    private val scheduled = Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val installed = Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val cardStates = WeakHashMap<ViewGroup, FocusCardState>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var preferenceListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile private var dndWideEnabled = false
    @Volatile private var liquidGlassEnabled = false

    private class FocusCardState {
        var isDndCard = false
        var dndActive = false
        var row: WeakReference<DndRow>? = null
        val hiddenChildren = WeakHashMap<View, Int>()
    }

    fun install(classLoader: ClassLoader, preferences: SharedPreferences) {
        syncPreferenceState(preferences)
        runCatching { classLoader.loadClass(QS_CARD_ITEM_VIEW) }.getOrNull()?.let {
            onClassLoaded(it, preferences)
        }
    }

    @Synchronized
    fun onClassLoaded(clazz: Class<*>, preferences: SharedPreferences) {
        if (clazz.name != QS_CARD_ITEM_VIEW || !scheduled.add(clazz)) return
        syncPreferenceState(preferences)
        // Never enumerate target methods inside ClassLoader.loadClass (ART crash audit).
        mainHandler.post { installCardHooks(clazz) }
    }

    private fun syncPreferenceState(preferences: SharedPreferences) {
        if (preferenceListener != null) return
        fun read() {
            liquidGlassEnabled = readControlCenterLiquidGlass(preferences)
            dndWideEnabled = preferences.getBoolean(KEY_CC_FOCUS_MODE_ENABLED, true) && readIsDndWide(preferences)
        }
        read()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                null, KEY_CC_LIQUID_GLASS, KEY_CC_FOCUS_MODE_ENABLED, KEY_CC_TILE_LAYOUT_ENABLED,
                KEY_CC_TILE_LAYOUT, KEY_CC_TILE_LAYOUT_LANDSCAPE, KEY_CC_TILE_LAYOUT_LANDSCAPE_ADAPTIVE ->
                    mainHandler.post { read(); refreshTrackedCards() }
            }
        }
        preferenceListener = listener
        preferences.registerOnSharedPreferenceChangeListener(listener)
    }

    private fun readIsDndWide(preferences: SharedPreferences): Boolean {
        val layout = readCcTileLayoutSettings(preferences)
        if (!layout.enabled) return false
        if (layout.tiles.any { it.id == "quietmode" && it.w >= 2 }) return true
        val landscape = readCcTileLayoutLandscapeSettings(preferences)
        return !landscape.adaptive && landscape.tiles.any { it.id == "quietmode" && it.w >= 2 }
    }

    private fun installCardHooks(clazz: Class<*>) {
        if (!installed.add(clazz)) return
        runCatching {
            method(clazz, "updateState", 3)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-focus-mode:card-state")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val card = chain.thisObject as? ViewGroup ?: return@intercept result
                        val stateObj = chain.getArg(0)
                        val spec = field(stateObj, "spec") as? String
                        val tileState = (field(stateObj, "state") as? Int) ?: 1
                        val dnd = isDndSpec(spec)
                        val cardState = cardStates[card] ?: if (dnd) FocusCardState().also { cardStates[card] = it }
                            else return@intercept result
                        cardState.isDndCard = dnd
                        cardState.dndActive = tileState == 2
                        syncCardAppearance(card, cardState)
                        if (!dnd) cardStates.remove(card)
                        result
                    }
            }

            method(clazz, "updateBackground", 2)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-focus-mode:card-bg")
                    .intercept { chain ->
                        val card = chain.thisObject as? ViewGroup
                        val cardState = card?.let { cardStates[it] }
                        if (liquidGlassEnabled || card == null || cardState == null || !shouldApplyFocusStyle(card, cardState)) {
                            return@intercept chain.proceed()
                        }
                        val tileStateObj = field(card, "state") ?: return@intercept chain.proceed()
                        val stateField = findField(tileStateObj.javaClass, "state") ?: return@intercept chain.proceed()
                        if (stateField.getInt(tileStateObj) == 2) {
                            // Keep HyperOS native frosted glass card background even while active;
                            // only the circular icon badge flips to solid white + accent color (iOS style).
                            stateField.setInt(tileStateObj, 1)
                            try {
                                chain.proceed()
                            } finally {
                                stateField.setInt(tileStateObj, 2)
                            }
                        } else {
                            chain.proceed()
                        }
                    }
            }

            method(clazz, "updateCornerRadius", 0)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-focus-mode:card-radius")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val card = chain.thisObject as? ViewGroup ?: return@intercept result
                        val cardState = cardStates[card] ?: return@intercept result
                        if (shouldApplyFocusStyle(card, cardState)) {
                            applyPillCornerRadius(card)
                        }
                        result
                    }
            }

            method(clazz, "onLayout", 5)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-focus-mode:card-layout")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val card = chain.thisObject as? ViewGroup ?: return@intercept result
                        val cardState = cardStates[card] ?: return@intercept result
                        syncCardAppearance(card, cardState)
                        result
                    }
            }

        }.onFailure { error ->
            installed.remove(clazz)
            HookModuleLogger.log(module, Log.WARN, "HyperChanger", "Could not install Focus Mode hooks", error)
        }
    }

    private fun isDndSpec(spec: String?): Boolean {
        val s = spec?.lowercase(Locale.ROOT) ?: return false
        return s == "quietmode" || s == "dnd" || s == "zen"
    }

    private fun shouldApplyFocusStyle(card: ViewGroup, state: FocusCardState): Boolean {
        if (!state.isDndCard || !dndWideEnabled) return false
        if (card.width > 0 && card.height > 0 && card.width < (card.height * 1.15f)) return false
        return true
    }

    private fun refreshTrackedCards() {
        cardStates.entries.toList().forEach { (card, state) ->
            if (!state.isDndCard) return@forEach
            syncCardAppearance(card, state)
            runCatching { call(card, "updateBackground", false, true) }
            card.requestLayout()
            card.invalidate()
        }
    }

    private fun syncCardAppearance(card: ViewGroup, state: FocusCardState) {
        val existing = state.row?.get()
        if (!shouldApplyFocusStyle(card, state)) {
            if (existing != null) {
                (existing.parent as? ViewGroup)?.removeView(existing)
                state.hiddenChildren.forEach { (view, visibility) ->
                    if (view.visibility == View.INVISIBLE) view.visibility = visibility
                }
                state.hiddenChildren.clear()
                state.row = null
                runCatching { call(card, "updateCornerRadius") }
            }
            return
        }
        val host = existing?.parent as? ViewGroup ?: (find(card, "scale_content") as? ViewGroup ?: card)
        val row = existing ?: DndRow(card.context).also {
            host.addView(it, ViewGroup.LayoutParams(-1, -1))
            state.row = WeakReference(it)
        }
        for (i in 0 until host.childCount) {
            val child = host.getChildAt(i)
            if (child !== row && child.visibility == View.VISIBLE) {
                state.hiddenChildren[child] = child.visibility
                child.visibility = View.INVISIBLE
            }
        }
        row.bind(state.dndActive, tr)
        if (card.width > 0 && card.height > 0) {
            row.measure(View.MeasureSpec.makeMeasureSpec(card.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(card.height, View.MeasureSpec.EXACTLY))
            row.layout(0, 0, card.width, card.height)
            applyPillCornerRadius(card)
        }
    }

    private class DndRow(context: Context) : ViewGroup(context) {
        private val disk = GradientDrawable().apply { shape = GradientDrawable.OVAL }
        private val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        private val circle = FrameLayout(context).apply {
            background = disk
            addView(icon)
        }
        private val label = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            includeFontPadding = false
        }
        private var active: Boolean? = null
        private var language: Locale? = null
        init {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(circle)
            addView(label)
        }

        fun bind(on: Boolean, tr: (Context, String, String) -> String) {
            val locale = resources.configuration.locales[0]
            if (locale != language) {
                label.text = tr(context, "cc_focus_default_dnd_name", "勿扰模式")
                language = locale
            }
            if (active == on) return
            active = on
            disk.setColor(if (on) Color.WHITE else 0x2EFFFFFF)
            icon.setImageDrawable(CcFocusIcons.moonDrawable(if (on) 0xFF5E5CE6.toInt() else Color.WHITE))
            label.setTextColor(if (on) Color.WHITE else 0xEBFFFFFF.toInt())
        }

        private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
        private fun exact(value: Int) = MeasureSpec.makeMeasureSpec(value, MeasureSpec.EXACTLY)
        private var start = 0
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val w = MeasureSpec.getSize(widthSpec)
            val h = MeasureSpec.getSize(heightSpec)
            val size = minOf(dp(46), (h * .66f).roundToInt()).coerceAtLeast(dp(34))
            start = ((h - size) / 2).coerceIn(dp(10), dp(16))
            circle.measure(exact(size), exact(size))
            val glyph = (size * .48f).roundToInt().coerceAtLeast(dp(18))
            icon.measure(exact(glyph), exact(glyph))
            val width = (w - start - size - dp(24)).coerceAtLeast(1)
            label.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec((h - dp(10)).coerceAtLeast(1), MeasureSpec.AT_MOST))
            setMeasuredDimension(w, h)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val size = circle.measuredWidth
            val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
            val x = if (rtl) width - start - size else start
            val y = (height - size) / 2
            circle.layout(x, y, x + size, y + size)
            val inset = (size - icon.measuredWidth) / 2
            icon.layout(inset, inset, inset + icon.measuredWidth, inset + icon.measuredHeight)
            val tx = if (rtl) x - dp(10) - label.measuredWidth else x + size + dp(10)
            val ty = (height - label.measuredHeight) / 2
            label.layout(tx, ty, tx + label.measuredWidth, ty + label.measuredHeight)
        }
    }

    private fun applyPillCornerRadius(card: ViewGroup) {
        val h = card.height
        if (h <= 0) return
        val targetRadius = glassTrackRadius(card.width.toFloat(), h.toFloat())
        runCatching {
            findField(card.javaClass, "_cornerRadius")?.setFloat(card, targetRadius)
            call(card, "setCornerRadius", targetRadius)
            card.invalidateOutline()
        }
    }

    private fun find(view: View, name: String): View? {
        val id = view.resources.getIdentifier(name, "id", PLUGIN_PACKAGE)
        return if (id != 0) view.findViewById(id) else null
    }

    private fun field(target: Any?, name: String): Any? =
        target?.let { findField(it.javaClass, name)?.get(it) }

    private fun findField(clazz: Class<*>, name: String): Field? =
        generateSequence(clazz) { it.superclass }
            .mapNotNull { runCatching { it.getDeclaredField(name).apply { isAccessible = true } }.getOrNull() }
            .firstOrNull()

    private fun method(clazz: Class<*>, name: String, count: Int): Method? =
        generateSequence(clazz) { it.superclass }
            .mapNotNull { type -> type.declaredMethods.firstOrNull { it.name == name && it.parameterCount == count } }
            .firstOrNull()
            ?.apply { isAccessible = true }

    private fun call(target: Any?, name: String, vararg args: Any): Any? {
        target ?: return null
        val m = generateSequence(target.javaClass) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { m ->
                m.name == name && m.parameterCount == args.size && m.parameterTypes.zip(args).all { (type, arg) ->
                    type.isInstance(arg) ||
                        (type == Int::class.javaPrimitiveType && arg is Int) ||
                        (type == Float::class.javaPrimitiveType && arg is Float) ||
                        (type == Boolean::class.javaPrimitiveType && arg is Boolean)
                }
            } ?: return null
        return m.apply { isAccessible = true }.invoke(target, *args)
    }

    companion object {
        private const val PLUGIN_PACKAGE = "miui.systemui.plugin"
        private const val QS_CARD_ITEM_VIEW = "miui.systemui.controlcenter.qs.tileview.QSCardItemView"
    }
}
