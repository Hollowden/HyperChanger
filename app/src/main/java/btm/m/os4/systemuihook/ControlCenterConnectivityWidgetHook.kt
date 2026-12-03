// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import btm.m.os4.systemuihook.ModuleLog as Log
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

internal const val CC_FOLDER_GLASS_TAG = "hyperchanger.control_center.folder.glass"
internal const val CC_CONNECTIVITY_TILE_SPEC = "custom_connectivity"

/**
 * Renders the 2x2 iOS-style Connectivity Widget (`custom_connectivity`) inside a native HyperOS
 * `QSCardItemView` and expands it using the same Brightness/Volume secondary-panel transition and
 * native tile glass material as `ControlCenterFocusModeHook`.
 *
 * All icons and localized labels are sourced live from SystemUI's real `QSTile` instances and the
 * user's active theme resources, with AirDrop replaced by Xiaomi Share (`misharetile`).
 */
internal class ControlCenterConnectivityWidgetHook(
    private val module: XposedModule,
    private val tr: (Context, String, String) -> String,
    private val overlayChanged: (ViewGroup?) -> Unit,
    private val openingSettings: () -> Unit,
) {
    private val scheduled = Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val installed = Collections.newSetFromMap(WeakHashMap<Class<*>, Boolean>())
    private val cardStates = WeakHashMap<ViewGroup, ConnectivityCardState>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private var qsControllerRef: WeakReference<Any>? = null
    private var sysUiContextRef: WeakReference<Context>? = null
    private var glassPreferences: SharedPreferences? = null
    private var iconContext: Context? = null
    private var activeOverlay: ActiveConnectivityOverlay? = null
    private var detailPopup: ConnectivityTileMorph? = null
    private val connectionReader by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }
    private var preferenceListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile private var widgetSettings = ControlCenterConnectivityWidgetSettings()
    // 追踪由快捷连接组合卡片发起的原生二级详情会话，仅在返回动画查找来源视图期间生效。
    private var activeDetailSpec: String? = null
    private var activeDetailRecord: WeakReference<Any>? = null
    private var activeDetailTile: WeakReference<Any>? = null
    private var activeDetailFromView: Any? = null
    private var activeDetailCircle: WeakReference<ViewGroup>? = null
    private var inDetailFromViewLookup: Boolean = false

    private enum class SlotKind(
        val candidates: List<String>,
        val showChevronInExpanded: Boolean,
        val fallbackResNames: List<String>,
        val fallbackZh: String,
    ) {
        AIRPLANE(
            listOf("airplane"),
            false,
            listOf("airplane_mode", "quick_settings_airplane_mode_label"),
            "飞行模式",
        ),
        MISHARE(
            listOf("misharetile", "custom(com.miui.mishare.connectivity/.tile.MiShareTileService)", "mishare"),
            true,
            listOf("mishare_tile_label", "mi_share_title", "mishare_title"),
            "小米互传",
        ),
        WIFI(
            listOf("wifi"),
            true,
            listOf("quick_settings_wifi_label", "wifi_label"),
            "WLAN",
        ),
        CELL(
            listOf("cell"),
            false,
            listOf("quick_settings_cellular_detail_title", "mobile_data"),
            "移动数据",
        ),
        BLUETOOTH(
            listOf("bt"),
            true,
            listOf("quick_settings_bluetooth_label", "bluetooth"),
            "蓝牙",
        ),
        HOTSPOT(
            listOf("hotspot"),
            false,
            listOf("quick_settings_hotspot_label", "hotspot"),
            "个人热点",
        ),
        EXTRA(
            listOf("nfc"),
            false,
            listOf("quick_settings_nfc_label"),
            "NFC",
        ),
    }

    private class CircleSlotViews(
        val circle: FrameLayout,
        val icon: ImageView,
        var lastIconKey: Any? = null,
        var lastStateInt: Int = Int.MIN_VALUE,
        var lastTint: Int = 0,
    )

    private class ExpandedSlotViews(
        val circle: FrameLayout,
        val icon: ImageView,
        val title: TextView,
        val status: TextView,
        var lastIconKey: Any? = null,
        var lastStateInt: Int = Int.MIN_VALUE,
        var lastTint: Int = 0,
    )

    private class BoundTileEntry(
        val kind: SlotKind,
        val spec: String,
        val tile: Any,
        val owned: Boolean,
        val listeningToken: Any,
        var listening: Boolean = false,
        var callbackProxy: Any? = null,
        var lastState: Any? = null,
        var detailRecord: Any? = null,
    )

    private class ConnectivityCardState {
        var isConnectivityCard: Boolean = false
        var widgetApplied: Boolean = false
        var attachedToWindow: Boolean = false
        var nativeRecord: Any? = null
        var widgetRoot: FrameLayout? = null
        var miniCluster: FrameLayout? = null
        val collapsedSlots = HashMap<SlotKind, CircleSlotViews>()
        val bindings = HashMap<SlotKind, BoundTileEntry>()
        val listeningToken = Any()
    }

    private class ActiveConnectivityOverlay(
        val cardRef: WeakReference<ViewGroup>,
        val host: ViewGroup,
        val overlayRoot: FrameLayout,
        val stack: LinearLayout,
        val hiddenPanelTarget: View?,
        val collapseDeltaX: Float,
        val collapseDeltaY: Float,
        val expandedSlots: HashMap<SlotKind, ExpandedSlotViews>,
    ) {
        var saved: Map<SlotKind, List<SavedConnection>>? = null
        var whenReady: (() -> Unit)? = null
    }

    private class SavedConnection(val name: String, val connected: Boolean, val connect: () -> Boolean)

    fun install(classLoader: ClassLoader, preferences: SharedPreferences) {
        if (!preferences.getBoolean(KEY_CC_TILE_LAYOUT_ENABLED, false)) return
        syncPreferenceState(preferences)
        listOf(
            QS_CARD_ITEM_VIEW,
            QS_CONTROLLER,
            QS_CARDS_CONTROLLER,
            DETAIL_PANEL_ANIMATOR,
            DETAIL_PANEL_TILES_DELEGATE,
        ).forEach { name ->
            runCatching { classLoader.loadClass(name) }.getOrNull()?.let { onClassLoaded(it, preferences) }
        }
    }

    @Synchronized
    fun onClassLoaded(clazz: Class<*>, preferences: SharedPreferences) {
        if (clazz.name !in TARGET_CLASSES || !preferences.getBoolean(KEY_CC_TILE_LAYOUT_ENABLED, false) || !scheduled.add(clazz)) return
        syncPreferenceState(preferences)
        // Never enumerate target methods inside ClassLoader.loadClass (ART crash audit).
        mainHandler.post {
            when (clazz.name) {
                QS_CONTROLLER -> installQsControllerHooks(clazz)
                QS_CARDS_CONTROLLER -> installQsCardsControllerHooks(clazz)
                QS_CARD_ITEM_VIEW -> installCardHooks(clazz)
                DETAIL_PANEL_ANIMATOR -> installDetailPanelAnimatorHooks(clazz)
                DETAIL_PANEL_TILES_DELEGATE -> installDetailPanelTilesDelegateHooks(clazz)
            }
        }
    }

    private fun syncPreferenceState(preferences: SharedPreferences) {
        glassPreferences = preferences
        widgetSettings = readControlCenterConnectivityWidgetSettings(preferences)
        if (preferenceListener != null) return
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY_CC_CONNECTIVITY_LARGE_SLOTS) {
                widgetSettings = readControlCenterConnectivityWidgetSettings(preferences)
                mainHandler.post {
                    cardStates.entries.toList().forEach { (card, state) ->
                        if (state.isConnectivityCard) {
                            if (key == null || key == KEY_CC_CONNECTIVITY_LARGE_SLOTS) {
                                state.widgetRoot?.let { (it.parent as? ViewGroup)?.removeView(it) }
                                state.widgetRoot = null
                                state.miniCluster = null
                                state.collapsedSlots.clear()
                                state.widgetApplied = false
                                syncCardAppearance(card, state)
                            }
                            card.invalidate()
                        }
                    }
                }
            }
        }
        preferenceListener = listener
        preferences.registerOnSharedPreferenceChangeListener(listener)
    }

    private fun installQsControllerHooks(clazz: Class<*>) {
        if (!installed.add(clazz)) return
        runCatching {
            clazz.declaredMethods
                .filter {
                    it.name in setOf("getCardStyleTileSpecs", "updateExcludeTileSpecs", "getTile") ||
                        (it.name == "handleShowDetail" && it.parameterCount == 2)
                }
                .forEach { target ->
                    module.hook(target)
                        .setExceptionMode(ExceptionMode.PROTECTIVE)
                        .setId("cc-connectivity:qs-ctrl:${target.name}")
                        .intercept { chain ->
                            if (target.name == "handleShowDetail") {
                                val show = chain.args.getOrNull(0) as? Boolean
                                val rec = chain.args.getOrNull(1)
                                if (show == false && rec != null && rec === activeDetailRecord?.get()) {
                                    // 关闭详情时先把磁贴 mShowingDetail 复位，保留 activeDetailRecord 供紧随其后的返回动画查回来源。
                                    activeDetailTile?.get()?.let { tile ->
                                        runCatching { findField(tile.javaClass, "mShowingDetail")?.setBoolean(tile, false) }
                                    }
                                }
                                return@intercept chain.proceed()
                            }
                            val result = chain.proceed()
                            captureQsController(chain.thisObject)
                            if (target.name == "getTile" && inDetailFromViewLookup) {
                                val spec = chain.args.firstOrNull() as? String
                                val activeRec = activeDetailRecord?.get()
                                if (spec != null && spec == activeDetailSpec && activeRec != null &&
                                    call(activeRec, "getHolder") != null
                                ) {
                                    return@intercept activeRec
                                }
                            }
                            if (target.name == "getCardStyleTileSpecs" && creatingDetailFakeTiles && result is List<*>) {
                                val specs = result.filterIsInstance<String>()
                                val merged = ArrayList<String>(specs.size + 2)
                                merged.addAll(specs)
                                if ("wifi" !in merged) merged.add("wifi")
                                if ("cell" !in merged) merged.add("cell")
                                return@intercept merged
                            }
                            result
                        }
                }
        }.onFailure { error ->
            installed.remove(clazz)
            HookModuleLogger.log(module, Log.WARN, "HyperChanger", "Could not hook QSController for connectivity widget", error)
        }
    }

    private fun installDetailPanelAnimatorHooks(clazz: Class<*>) {
        if (!installed.add(clazz)) return
        runCatching {
            clazz.declaredMethods.firstOrNull {
                it.name == "prepareExpand" && it.parameterCount == 1 &&
                    it.parameterTypes[0].name == "miui.systemui.controlcenter.panel.secondary.DetailPanelParams"
            }?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-connectivity:detail-anim:slotOrigin")
                    .intercept { chain ->
                        val params = chain.args.firstOrNull()
                        val holder = call(activeDetailRecord?.get(), "getHolder")
                        val origin = activeDetailFromView
                        if (params != null && holder != null && origin != null &&
                            call(params, "getFromView") === holder &&
                            activeDetailCircle?.get()?.isAttachedToWindow == true
                        ) {
                            findField(params.javaClass, "fromView")?.set(params, origin)
                        }
                        chain.proceed()
                    }
            }
            method(clazz, "checkAndUpdateFromView", 0)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-connectivity:detail-anim:checkFromView")
                    .intercept { chain ->
                        inDetailFromViewLookup = true
                        try {
                            val result = chain.proceed()
                            // Keep the native holder lookup (and its validity checks), then
                            // restore this session's circular origin before collapse reads bounds.
                            val holder = call(activeDetailRecord?.get(), "getHolder")
                            val animator = chain.thisObject
                            val origin = activeDetailFromView
                            if (result == true && animator != null && holder != null && origin != null &&
                                field(animator, "fromView") === holder &&
                                activeDetailCircle?.get()?.isAttachedToWindow == true
                            ) {
                                findField(animator.javaClass, "fromView")?.set(animator, origin)
                            }
                            result
                        } finally {
                            inDetailFromViewLookup = false
                        }
                    }
            }
            method(clazz, "onAnimComplete", 0)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-connectivity:detail-anim:onComplete")
                    .intercept { chain ->
                        val result = chain.proceed()
                        if (call(chain.thisObject, "isCollapsed") == true) {
                            clearActiveDetailState()
                        }
                        result
                    }
            }
        }.onFailure { error ->
            installed.remove(clazz)
            HookModuleLogger.log(module, Log.WARN, "HyperChanger", "Could not hook DetailPanelAnimator for connectivity widget", error)
        }
    }

    private fun installDetailPanelTilesDelegateHooks(clazz: Class<*>) {
        if (!installed.add(clazz)) return
        runCatching {
            method(clazz, "createTiles", 0)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-connectivity:detail-tiles:createTiles")
                    .intercept { chain ->
                        creatingDetailFakeTiles = true
                        try {
                            chain.proceed()
                        } finally {
                            creatingDetailFakeTiles = false
                        }
                    }
            }
        }.onFailure { error ->
            installed.remove(clazz)
            HookModuleLogger.log(module, Log.WARN, "HyperChanger", "Could not hook DetailPanelTilesDelegate for connectivity widget", error)
        }
    }

    private fun clearActiveDetailState() {
        activeDetailTile?.get()?.let { tile ->
            runCatching { findField(tile.javaClass, "mShowingDetail")?.setBoolean(tile, false) }
        }
        activeDetailSpec = null
        activeDetailRecord = null
        activeDetailTile = null
        activeDetailFromView = null
        activeDetailCircle = null
    }

    private fun installQsCardsControllerHooks(clazz: Class<*>) {
        if (!installed.add(clazz)) return
        runCatching {
            clazz.declaredMethods
                .filter { it.name in setOf("createCardTiles", "onStart") && it.parameterCount == 0 }
                .forEach { target ->
                    module.hook(target)
                        .setExceptionMode(ExceptionMode.PROTECTIVE)
                        .setId("cc-connectivity:qs-cards:${target.name}")
                        .intercept { chain ->
                            val result = chain.proceed()
                            val qs = call(field(chain.thisObject, "qsController"), "get")
                            captureQsController(qs)
                            result
                        }
                }
        }.onFailure { error ->
            installed.remove(clazz)
            HookModuleLogger.log(module, Log.WARN, "HyperChanger", "Could not hook QSCardsController for connectivity widget", error)
        }
    }

    private fun captureQsController(controller: Any?) {
        if (controller == null) return
        val changed = qsControllerRef?.get() !== controller
        qsControllerRef = WeakReference(controller)
        (call(controller, "getContext") as? Context)?.let { ctx ->
            sysUiContextRef = WeakReference(ctx)
        }
        if (changed) {
            mainHandler.post {
                cardStates.entries.toList().forEach { (card, state) ->
                    if (state.isConnectivityCard && state.widgetApplied) {
                        ensureTileBindings(card, state)
                        refreshAllSlots(card, state)
                    }
                }
            }
        }
    }

    fun bindConnectivityCard(card: ViewGroup, qsController: Any?) {
        if (qsController != null) {
            captureQsController(qsController)
        }
        installCardHooks(card.javaClass)
        val cardState = cardStates.getOrPut(card) { ConnectivityCardState() }
        cardState.isConnectivityCard = true
        syncCardAppearance(card, cardState)
    }

    private fun installCardHooks(clazz: Class<*>) {
        if (!installed.add(clazz)) return
        runCatching {
            method(clazz, "onBindViewHolder", 1)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-connectivity:card-bind")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val card = chain.thisObject as? ViewGroup ?: return@intercept result
                        val record = chain.getArg(0)
                        val spec = call(record, "getSpec") as? String
                        field(record, "qsController")?.let(::captureQsController)
                        if (spec != null) {
                            val cardState = cardStates.getOrPut(card) { ConnectivityCardState() }
                            cardState.nativeRecord = record
                            cardState.isConnectivityCard = spec == CC_CONNECTIVITY_TILE_SPEC
                            syncCardAppearance(card, cardState)
                        }
                        result
                    }
            }

            method(clazz, "updateState", 3)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-connectivity:card-state")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val card = chain.thisObject as? ViewGroup ?: return@intercept result
                        val stateObj = chain.getArg(0)
                        val spec = field(stateObj, "spec") as? String
                        val cardState = cardStates.getOrPut(card) { ConnectivityCardState() }
                        if (spec != null) {
                            cardState.isConnectivityCard = spec == CC_CONNECTIVITY_TILE_SPEC
                        }
                        syncCardAppearance(card, cardState)
                        result
                    }
            }

            method(clazz, "updateBackground", 2)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-connectivity:card-bg")
                    .intercept { chain ->
                        val card = chain.thisObject as? ViewGroup
                        val cardState = card?.let { cardStates[it] }
                        val tileStateObj = card?.let { field(it, "state") }
                        val stateField = tileStateObj?.let { findField(it.javaClass, "state") }
                        val forceInactiveGlass = card != null &&
                            cardState?.isConnectivityCard == true &&
                            stateField != null &&
                            runCatching { stateField.getInt(tileStateObj) != 1 }.getOrDefault(false)
                        if (forceInactiveGlass) {
                            val fieldRef = stateField
                            val previous = fieldRef.getInt(tileStateObj)
                            fieldRef.setInt(tileStateObj, 1)
                            try {
                                chain.proceed()
                            } finally {
                                fieldRef.setInt(tileStateObj, previous)
                            }
                        } else {
                            chain.proceed()
                        }
                    }
            }

            method(clazz, "attachListeners", 4)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-connectivity:card-listeners")
                    .intercept { chain ->
                        val card = chain.thisObject as? ViewGroup
                        val rawClick = chain.getArg(0)
                        val rawLongClick = chain.getArg(3)
                        if (card != null) {
                            val wrappedClick = rawClick?.let { wrapFunction1(it, card, isLongClick = false) }
                            val wrappedLongClick = rawLongClick?.let { wrapFunction1(it, card, isLongClick = true) }
                            val args = arrayOf(
                                wrappedClick ?: rawClick,
                                chain.getArg(1),
                                chain.getArg(2),
                                wrappedLongClick ?: rawLongClick,
                            )
                            return@intercept chain.proceed(args)
                        }
                        chain.proceed()
                    }
            }

            method(clazz, "onLayout", 5)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-connectivity:card-layout")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val card = chain.thisObject as? ViewGroup ?: return@intercept result
                        val cardState = cardStates[card] ?: return@intercept result
                        if (cardState.isConnectivityCard) {
                            syncCardAppearance(card, cardState)
                        }
                        result
                    }
            }

            method(clazz, "onAttachedToWindow", 0)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-connectivity:card-attach")
                    .intercept { chain ->
                        val result = chain.proceed()
                        val card = chain.thisObject as? ViewGroup ?: return@intercept result
                        val cardState = cardStates[card] ?: return@intercept result
                        cardState.attachedToWindow = true
                        if (cardState.isConnectivityCard) {
                            ensureTileBindings(card, cardState)
                            setTileBindingsListening(cardState, true)
                            refreshAllSlots(card, cardState)
                        }
                        result
                    }
            }

            method(clazz, "onDetachedFromWindow", 0)?.let { target ->
                module.hook(target)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("cc-connectivity:card-detach")
                    .intercept { chain ->
                        val card = chain.thisObject as? ViewGroup
                        val cardState = card?.let { cardStates[it] }
                        if (card != null && cardState != null) {
                            cardState.attachedToWindow = false
                            setTileBindingsListening(cardState, false)
                            if (activeOverlay?.cardRef?.get() === card) {
                                dismissExpandedOverlay(immediate = true)
                            }
                        }
                        chain.proceed()
                    }
            }
        }.onFailure { error ->
            installed.remove(clazz)
            HookModuleLogger.log(module, Log.WARN, "HyperChanger", "Could not install Connectivity widget hooks", error)
        }
    }

    private fun wrapFunction1(original: Any, card: ViewGroup, isLongClick: Boolean): Any? {
        val fnInterface = original.javaClass.interfaces.firstOrNull { iface ->
            iface.declaredMethods.any { it.name == "invoke" && it.parameterCount == 1 }
        } ?: return null
        val cardRef = WeakReference(card)
        return runCatching {
            Proxy.newProxyInstance(fnInterface.classLoader, arrayOf(fnInterface)) { _, method, args ->
                if (method.name == "invoke" && args?.size == 1) {
                    val view = cardRef.get()
                    val state = view?.let { cardStates[it] }
                    if (view != null && state?.isConnectivityCard == true) {
                        if (isLongClick) {
                            showExpandedOverlay(view, state)
                            return@newProxyInstance true
                        }
                        // Plain click on empty gap of the 2x2 container does nothing accidental.
                        return@newProxyInstance Unit
                    }
                }
                method.invoke(original, *(args ?: emptyArray()))
            }
        }.getOrNull()
    }

    private fun syncCardAppearance(card: ViewGroup, state: ConnectivityCardState) {
        val scaleContent = find(card, "scale_content") as? ViewGroup
        val host = scaleContent ?: card
        if (!state.isConnectivityCard) {
            if (state.widgetApplied) {
                state.widgetApplied = false
                state.widgetRoot?.visibility = View.GONE
                setTileBindingsListening(state, false)
                detachTileBindings(state)
                for (i in 0 until host.childCount) {
                    val child = host.getChildAt(i)
                    if (child !== state.widgetRoot) child.visibility = View.VISIBLE
                }
            }
            return
        }

        for (i in 0 until host.childCount) {
            val child = host.getChildAt(i)
            if (child !== state.widgetRoot) child.visibility = View.GONE
        }

        val wasApplied = state.widgetApplied
        val widgetRoot = ensureWidgetViews(card, host, state)
        widgetRoot.visibility = View.VISIBLE
        state.widgetApplied = true
        state.attachedToWindow = card.isAttachedToWindow

        ensureTileBindings(card, state)
        if (!wasApplied) {
            if (card.isAttachedToWindow) {
                setTileBindingsListening(state, true)
            }
            refreshAllSlots(card, state)
        }
        if (card.width > 0 && card.height > 0) {
            layoutConnectivityWidget(card, state)
        }
    }

    private fun ensureWidgetViews(card: ViewGroup, host: ViewGroup, state: ConnectivityCardState): FrameLayout {
        state.widgetRoot?.let { existing ->
            if (existing.parent === host) return existing
            (existing.parent as? ViewGroup)?.removeView(existing)
            host.addView(existing)
            return existing
        }

        val context = card.context
        val root = object : FrameLayout(context) {
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                layoutWidgetChildren(this, state, right - left, bottom - top)
            }
        }.apply {
            clipChildren = false
            clipToPadding = false
            isClickable = true
            isFocusable = true
            setOnClickListener {
                // Consume empty-gap taps without triggering the underlying placeholder tile.
            }
            setOnLongClickListener {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showExpandedOverlay(card, state)
                true
            }
        }

        fun makeCircle(kind: SlotKind, interactiveDirectToggle: Boolean): CircleSlotViews {
            val circle = FrameLayout(context).apply {
                clipToOutline = true
                outlineProvider = OVAL_OUTLINE_PROVIDER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x2EFFFFFF)
                }
                if (interactiveDirectToggle) {
                    isClickable = true
                    isFocusable = true
                    setOnTouchListener { v, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.91f).scaleY(0.91f).setDuration(80L).start()
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                                v.animate().scaleX(1f).scaleY(1f).setDuration(130L).start()
                        }
                        false
                    }
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        invokeSlotClick(card, state, kind)
                    }
                    setOnLongClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        if (!showNativeDetail(card, state, kind)) showExpandedOverlay(card, state)
                        true
                    }
                } else {
                    isClickable = false
                    isFocusable = false
                }
            }
            val icon = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            circle.addView(icon, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            return CircleSlotViews(circle, icon).also { state.collapsedSlots[kind] = it }
        }

        val largeKinds = widgetSettings.largeSlots.map(SlotKind::valueOf)
        val largeViews = largeKinds.map { makeCircle(it, interactiveDirectToggle = true) }

        val miniCluster = FrameLayout(context).apply {
            contentDescription = tr(context, "cc_open_connections", "展开快捷连接")
            clipChildren = false
            clipToPadding = false
            isClickable = true
            isFocusable = true
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.91f).scaleY(0.91f).setDuration(80L).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f).setDuration(130L).start()
                }
                false
            }
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                showExpandedOverlay(card, state)
            }
            setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showExpandedOverlay(card, state)
                true
            }
        }
        SlotKind.entries.filter { it !in largeKinds }.forEach { kind ->
            miniCluster.addView(makeCircle(kind, interactiveDirectToggle = false).circle)
        }
        largeViews.forEach { root.addView(it.circle) }
        root.addView(miniCluster)

        host.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        state.widgetRoot = root
        state.miniCluster = miniCluster
        return root
    }

    private fun layoutConnectivityWidget(card: ViewGroup, state: ConnectivityCardState) {
        val root = state.widgetRoot ?: return
        val w = card.width
        val h = card.height
        if (w <= 0 || h <= 0) return

        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, w, h)
        layoutWidgetChildren(root, state, w, h)
    }

    private fun layoutWidgetChildren(root: FrameLayout, state: ConnectivityCardState, w: Int, h: Int) {
        val miniCluster = state.miniCluster ?: return
        if (w <= 0 || h <= 0) return

        val side = minOf(w, h)
        val pad = (side * CcConnectionAppearance.inset).roundToInt()
        val gap = (side * CcConnectionAppearance.gap).roundToInt()
        val quad = ((side - 2 * pad - gap) / 2f).roundToInt().coerceAtLeast(1)
        val originX = (w - side) / 2 + pad
        val originY = (h - side) / 2 + pad
        val rtl = root.layoutDirection == View.LAYOUT_DIRECTION_RTL

        fun colX(col: Int): Int = if (rtl) {
            originX + (1 - col) * (quad + gap)
        } else {
            originX + col * (quad + gap)
        }

        fun layoutCircle(views: CircleSlotViews?, x: Int, y: Int, size: Int, iconRatio: Float) {
            views ?: return
            views.circle.measure(
                View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
            )
            views.circle.layout(x, y, x + size, y + size)
            val iconSize = (size * iconRatio).roundToInt().coerceAtLeast(1)
            val inset = (size - iconSize) / 2
            views.icon.measure(
                View.MeasureSpec.makeMeasureSpec(iconSize, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(iconSize, View.MeasureSpec.EXACTLY),
            )
            views.icon.layout(inset, inset, inset + iconSize, inset + iconSize)
        }

        val largeKinds = widgetSettings.largeSlots.map(SlotKind::valueOf)
        largeKinds.forEachIndexed { index, kind ->
            layoutCircle(state.collapsedSlots[kind], colX(index % 2),
                originY + index / 2 * (quad + gap), quad, CcConnectionAppearance.largeGlyph)
        }

        val clusterX = colX(1)
        val clusterY = originY + quad + gap
        miniCluster.measure(
            View.MeasureSpec.makeMeasureSpec(quad, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(quad, View.MeasureSpec.EXACTLY),
        )
        miniCluster.layout(clusterX, clusterY, clusterX + quad, clusterY + quad)

        val miniGap = (quad * CcConnectionAppearance.miniGap).roundToInt().coerceAtLeast(1)
        val miniSize = ((quad - miniGap) / 2f).roundToInt().coerceAtLeast(1)
        fun miniColX(col: Int): Int = if (rtl) (1 - col) * (miniSize + miniGap) else col * (miniSize + miniGap)

        SlotKind.entries.filter { it !in largeKinds }.forEachIndexed { index, kind ->
            layoutCircle(state.collapsedSlots[kind], miniColX(index % 2),
                index / 2 * (miniSize + miniGap), miniSize, CcConnectionAppearance.miniGlyph)
        }
    }

    // --- Live SystemUI QSTile Resolution & Real-Time State Sync ---

    private fun ensureTileBindings(card: ViewGroup, state: ConnectivityCardState) {
        if (state.bindings.size == SlotKind.entries.size) return
        val controller = qsControllerRef?.get() ?: return
        val pluginLoader = card.javaClass.classLoader ?: return

        val hostTileMap = HashMap<String, Any>()
        val host = field(controller, "host")
        val hostTiles = host?.let { call(it, "getTiles") as? Iterable<*> }
        hostTiles?.forEach { tile ->
            if (tile != null) {
                val spec = runCatching { call(tile, "getTileSpec") as? String }.getOrNull()
                if (!spec.isNullOrEmpty()) hostTileMap[spec] = tile
            }
        }

        val getTileMethod = method(controller.javaClass, "getTile", 1)
        val createTileMethod = method(controller.javaClass, "createTile", 1)

        SlotKind.entries.forEach { kind ->
            if (state.bindings.containsKey(kind)) return@forEach
            val resolved = resolveTile(controller, getTileMethod, createTileMethod, hostTileMap, kind.candidates) ?: return@forEach
            val (spec, tile, owned) = resolved
            val entry = BoundTileEntry(
                kind = kind,
                spec = spec,
                tile = tile,
                owned = owned,
                listeningToken = state.listeningToken,
                lastState = readTileState(tile),
            )
            registerTileCallback(pluginLoader, card, state, entry)
            state.bindings[kind] = entry
            if (state.attachedToWindow) {
                setEntryListening(entry, true)
            }
        }
    }

    private fun resolveTile(
        controller: Any,
        getTileMethod: Method?,
        createTileMethod: Method?,
        hostTileMap: Map<String, Any>,
        candidates: List<String>,
    ): Triple<String, Any, Boolean>? {
        // 1. Reuse existing live tile from QSCardsController / QSListController / MiuiQSHost (zero IPC).
        for (spec in candidates) {
            val record = getTileMethod?.let { runCatching { it.invoke(controller, spec) }.getOrNull() }
            val recordTile = record?.let { call(it, "getTile") }
            val tile = recordTile ?: hostTileMap[spec]
            if (tile != null) {
                val available = (call(tile, "isAvailable") as? Boolean) ?: true
                if (available) return Triple(spec, tile, false)
            }
        }
        // 2. Lazily create missing tile via QSController.createTile(spec).
        if (createTileMethod != null) {
            for (spec in candidates) {
                val created = runCatching { createTileMethod.invoke(controller, spec) }.getOrNull()
                if (created != null) {
                    val available = (call(created, "isAvailable") as? Boolean) ?: true
                    if (available) {
                        return Triple(spec, created, true)
                    } else {
                        runCatching { call(created, "destroy") }
                    }
                }
            }
        }
        return null
    }

    private fun registerTileCallback(
        pluginLoader: ClassLoader,
        card: ViewGroup,
        cardState: ConnectivityCardState,
        entry: BoundTileEntry,
    ) {
        val callbackIface = runCatching {
            pluginLoader.loadClass("com.android.systemui.plugins.qs.QSTile\$Callback")
        }.getOrNull() ?: return
        val cardRef = WeakReference(card)
        val proxy = Proxy.newProxyInstance(callbackIface.classLoader, arrayOf(callbackIface)) { self, method, args ->
            when (method.name) {
                "onStateChanged" -> {
                    val tileState = args?.firstOrNull()
                    entry.lastState = tileState
                    mainHandler.post {
                        val view = cardRef.get() ?: return@post
                        renderSlot(view, cardState, entry.kind, tileState)
                        // 单独把状态同步给 DetailPanelTilesDelegate，避免走原生 QSRecord UI 回调覆盖组合卡片。
                        entry.detailRecord?.let { rec ->
                            runCatching {
                                call(call(rec, "getTilesDelegate"), "updateTile", entry.tile)
                            }
                        }
                    }
                    null
                }
                "onScanStateChanged", "onToggleStateChanged", "onShowDetail", "onShowingDetail" -> {
                    val record = entry.detailRecord
                    val controller = qsControllerRef?.get()
                    if (record != null && controller != null && field(controller, "detailRecord") === record) {
                        when (method.name) {
                            "onScanStateChanged" -> call(controller, "fireScanStateChanged", record, args?.firstOrNull())
                            "onToggleStateChanged" -> call(controller, "fireToggleStateChanged", record, args?.firstOrNull())
                            "onShowDetail", "onShowingDetail" -> if (args?.firstOrNull() == false) {
                                call(controller, "showDetail", false, record)
                            }
                        }
                    }
                    null
                }
                "getCallbackType" -> 0
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.firstOrNull()
                "toString" -> "HyperChangerConnectivityCallback-${entry.kind.name}"
                else -> null
            }
        }
        entry.callbackProxy = proxy
        runCatching {
            entry.tile.javaClass.methods.firstOrNull { it.name == "addCallback" && it.parameterCount == 1 }
                ?.invoke(entry.tile, proxy)
        }
    }

    private fun setTileBindingsListening(state: ConnectivityCardState, listening: Boolean) {
        state.bindings.values.forEach { setEntryListening(it, listening) }
    }

    private fun setEntryListening(entry: BoundTileEntry, listening: Boolean) {
        if (entry.listening == listening) return
        entry.listening = listening
        runCatching {
            val m2 = entry.tile.javaClass.methods.firstOrNull { it.name == "setListening" && it.parameterCount == 2 }
            val m1 = entry.tile.javaClass.methods.firstOrNull { it.name == "setListening" && it.parameterCount == 1 }
            when {
                m2 != null -> m2.invoke(entry.tile, entry.listeningToken, listening)
                m1 != null -> m1.invoke(entry.tile, listening)
            }
            if (listening) {
                // Only force an initial refresh on tiles we created ourselves; refreshing shared
                // host tiles (especially MiShareTile, which allocates a new DrawableIcon on every
                // refreshState()) causes both the lower small tile and this widget to flash.
                if (entry.owned && entry.lastState == null) {
                    runCatching { call(entry.tile, "refreshState") }
                }
                entry.lastState = readTileState(entry.tile)
            }
        }
    }

    private fun detachTileBindings(state: ConnectivityCardState) {
        state.bindings.values.forEach { entry ->
            setEntryListening(entry, false)
            entry.detailRecord?.let { record ->
                runCatching {
                    if (field(qsControllerRef?.get(), "detailRecord") === record) {
                        call(entry.tile, "setDetailListening", false)
                    }
                    call(record, "setHolder", null)
                    findField(record.javaClass, "tile")?.set(record, null)
                }
            }
            entry.detailRecord = null
            entry.callbackProxy?.let { cb ->
                runCatching {
                    entry.tile.javaClass.methods.firstOrNull { it.name == "removeCallback" && it.parameterCount == 1 }
                        ?.invoke(entry.tile, cb)
                }
            }
            if (entry.owned) {
                runCatching { call(entry.tile, "destroy") }
            }
        }
        state.bindings.clear()
    }

    private fun readTileState(tile: Any): Any? = runCatching { call(tile, "getState") }.getOrNull()

    private fun invokeSlotClick(card: ViewGroup, state: ConnectivityCardState, kind: SlotKind) {
        val entry = state.bindings[kind] ?: run {
            ensureTileBindings(card, state)
            state.bindings[kind]
        } ?: return
        runCatching {
            val click0 = entry.tile.javaClass.methods.firstOrNull { it.name == "click" && it.parameterCount == 0 }
            val click1 = entry.tile.javaClass.methods.firstOrNull { it.name == "click" && it.parameterCount == 1 }
            when {
                click1 != null -> click1.invoke(entry.tile, null)
                click0 != null -> click0.invoke(entry.tile)
            }
        }
    }

    private fun showNativeDetail(card: ViewGroup, state: ConnectivityCardState, kind: SlotKind): Boolean {
        if (kind !in setOf(SlotKind.WIFI, SlotKind.BLUETOOTH, SlotKind.CELL)) return false
        val entry = state.bindings[kind] ?: return false
        val controller = qsControllerRef?.get() ?: return false
        return runCatching {
            val detailAdapter = call(entry.tile, "getDetailAdapter") ?: return false
            val holder = call(state.nativeRecord, "getHolder") ?: return false
            // 兜底确保返回动画和假视图委托的 Hook 已挂入（幂等）。
            val detailController = call(field(controller, "detailController"), "get")
            detailController?.let { dc ->
                field(dc, "animator")?.javaClass?.let(::installDetailPanelAnimatorHooks)
            }
            val record = entry.detailRecord ?: run {
                val listController = call(field(controller, "qsListController"), "get") ?: return false
                val factory = field(listController, "recordFactory") ?: return false
                val create = factory.javaClass.methods.firstOrNull {
                    it.name == "create" && it.parameterCount == 2 &&
                        it.parameterTypes[0] == String::class.java &&
                        it.parameterTypes[1] == Boolean::class.javaPrimitiveType
                } ?: return false
                create.invoke(factory, entry.spec, true).also { created ->
                    // This record owns the detail lifecycle, not the combination card's
                    // main view. Reuse our existing tile callback instead of attachQSTile:
                    // its stock callback would asynchronously overwrite the whole card
                    // with Wi-Fi/Bluetooth state, even after removeCallback was requested.
                    val tileField = findField(created.javaClass, "tile") ?: return false
                    tileField.set(created, entry.tile)
                    entry.detailRecord = created
                }
            }
            val tilesDelegate = call(record, "getTilesDelegate")
            if (tilesDelegate != null) {
                installDetailPanelTilesDelegateHooks(tilesDelegate.javaClass)
                val existingTiles = call(tilesDelegate, "getTiles") as? Map<*, *>
                if (existingTiles == null || !existingTiles.containsKey(entry.spec)) {
                    creatingDetailFakeTiles = true
                    try {
                        call(tilesDelegate, "createTiles")
                    } finally {
                        creatingDetailFakeTiles = false
                    }
                }
                runCatching { call(tilesDelegate, "updateTile", entry.tile) }
            }
            call(record, "setHolder", holder)
            val showDetail = method(controller.javaClass, "showDetail", 2) ?: return false
            dismissExpandedOverlay(immediate = true)
            // 蓝牙 updateItemsRunnable 与移动数据 createDetailView 均要求 QSTileImpl.mShowingDetail == true，
            // 否则会直接跳过设备/SIM 卡列表加载导致详情页空白。
            runCatching { findField(entry.tile.javaClass, "mShowingDetail")?.setBoolean(entry.tile, true) }
            activeDetailSpec = entry.spec
            activeDetailRecord = WeakReference(record)
            activeDetailTile = WeakReference(entry.tile)
            activeDetailFromView = null
            activeDetailCircle = null
            state.collapsedSlots[kind]?.circle?.let { circle ->
                if (circle.isAttachedToWindow && circle.width > 0 && circle.height > 0) {
                    activeDetailFromView = createSlotDetailFromView(holder, circle)
                    activeDetailCircle = WeakReference(circle)
                }
            }
            // QSController owns detailRecord, setDetailListening and the toggle/scan
            // callbacks. Routing only the adapter creates an empty WLAN/BT page.
            showDetail.invoke(controller, true, record)
            runCatching { call(detailAdapter, "updateItems") }
            true
        }.onFailure { error ->
            HookModuleLogger.log(module, Log.WARN, "HyperChanger", "Native connectivity detail unavailable for $kind", error)
        }.getOrDefault(false)
    }

    private fun createSlotDetailFromView(holder: Any, circle: ViewGroup): Any? = runCatching {
        val fromViewClass = holder.javaClass.classLoader!!.loadClass(
            "miui.systemui.controlcenter.panel.secondary.DetailFromView",
        )
        Proxy.newProxyInstance(fromViewClass.classLoader, arrayOf(fromViewClass)) { proxy, target, args ->
            when (target.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "ConnectivitySlotDetailFromView"
                "getItemFrame", "getChangeFrame" -> circle
                // Treat the whole circle as the source surface, including its icon.
                // Returning the card's native icon frame would restore card-sized bounds.
                "getIconFrame" -> null
                "getCornerRadius" -> minOf(circle.width, circle.height) / 2f
                "setCornerRadius" -> null
                else -> target.invoke(holder, *(args ?: emptyArray()))
            }
        }
    }.onFailure { error ->
        HookModuleLogger.log(module, Log.WARN, "HyperChanger", "Could not bind connectivity detail to its circle", error)
    }.getOrNull()

    private fun invokeSlotLongClick(state: ConnectivityCardState, kind: SlotKind): Boolean {
        val entry = state.bindings[kind] ?: return false
        return runCatching {
            val long1 = entry.tile.javaClass.methods.firstOrNull { it.name == "longClick" && it.parameterCount == 1 }
            val long0 = entry.tile.javaClass.methods.firstOrNull { it.name == "longClick" && it.parameterCount == 0 }
            if (long1 != null || long0 != null) openingSettings()
            when {
                long1 != null -> { long1.invoke(entry.tile, null); true }
                long0 != null -> { long0.invoke(entry.tile); true }
                else -> false
            }
        }.getOrDefault(false)
    }

    private fun refreshAllSlots(card: ViewGroup, state: ConnectivityCardState) {
        SlotKind.entries.forEach { kind ->
            val entry = state.bindings[kind]
            val tileState = entry?.let { readTileState(it.tile) ?: it.lastState }
            renderSlot(card, state, kind, tileState)
        }
    }

    private fun renderSlot(card: ViewGroup, state: ConnectivityCardState, kind: SlotKind, tileState: Any?) {
        val entry = state.bindings[kind]
        val sysContext = resolveSystemUiContext(card, entry?.tile)
        val stateInt = (field(tileState, "state") as? Int) ?: 0
        val active = stateInt == 2
        val unavailable = stateInt == 0

        val circleColor = CcConnectionAppearance.face(kind.name, stateInt)
        val iconTint = CcConnectionAppearance.ink(kind.name, stateInt)

        // 1. Update collapsed 2x2 circle
        state.collapsedSlots[kind]?.let { views ->
            val bg = (views.circle.background as? GradientDrawable) ?: GradientDrawable().also {
                it.shape = GradientDrawable.OVAL
                views.circle.background = it
            }
            bg.setColor(circleColor)
            val iconObj = resolveTileIconObject(tileState)
            val stableMiShare = kind == SlotKind.MISHARE &&
                views.lastStateInt == stateInt &&
                views.lastTint == iconTint &&
                views.icon.drawable != null
            val sameIcon = (iconObj != null && iconObj == views.lastIconKey && views.lastStateInt == stateInt && views.lastTint == iconTint && views.icon.drawable != null)
            if (!stableMiShare && !sameIcon) {
                bindThemedTileIcon(views.icon, card, entry?.tile, iconObj, iconTint, kind, active)
                views.lastIconKey = iconObj
                views.lastStateInt = stateInt
                views.lastTint = iconTint
            }
            views.circle.contentDescription = resolveLocalizedTitleAndStatus(sysContext, card.context, kind, tileState, stateInt)
                .let { (title, status) -> "$title, $status" }
            views.circle.isEnabled = entry != null && !unavailable
            views.circle.alpha = if (entry != null) 1f else 0.45f
        }

        // 2. Update expanded overlay card if currently open for this card
        val overlay = activeOverlay
        if (overlay != null && overlay.cardRef.get() === card) {
            overlay.expandedSlots[kind]?.let { views ->
                val bg = (views.circle.background as? GradientDrawable) ?: GradientDrawable().also {
                    it.shape = GradientDrawable.OVAL
                    views.circle.background = it
                }
                bg.setColor(circleColor)
                val iconObj = resolveTileIconObject(tileState)
                val stableMiShare = kind == SlotKind.MISHARE &&
                    views.lastStateInt == stateInt &&
                    views.lastTint == iconTint &&
                    views.icon.drawable != null
                val sameIcon = (iconObj != null && iconObj == views.lastIconKey && views.lastStateInt == stateInt && views.lastTint == iconTint && views.icon.drawable != null)
                if (!stableMiShare && !sameIcon) {
                    bindThemedTileIcon(views.icon, card, entry?.tile, iconObj, iconTint, kind, active)
                    views.lastIconKey = iconObj
                    views.lastStateInt = stateInt
                    views.lastTint = iconTint
                }
                val (title, status) = resolveLocalizedTitleAndStatus(sysContext, card.context, kind, tileState, stateInt)
                views.title.text = title
                views.status.text = status
            }
        }
    }

    private fun resolveTileIconObject(tileState: Any?): Any? {
        if (tileState == null) return null
        val supplier = field(tileState, "iconSupplier")
        val suppliedIcon = supplier?.let { runCatching { call(it, "get") }.getOrNull() }
        return suppliedIcon ?: field(tileState, "icon")
    }

    private fun resolveSystemUiContext(card: ViewGroup, tile: Any?): Context {
        val candidates = candidateIconContexts(card, tile)
        return candidates.firstOrNull { it.packageName == SYSTEM_UI_PACKAGE }
            ?: candidates.firstOrNull()
            ?: card.context
    }

    private fun candidateIconContexts(card: ViewGroup, tile: Any?): List<Context> {
        val list = ArrayList<Context>(5)
        fun addUnique(ctx: Context?) {
            if (ctx != null && list.none { it === ctx }) list.add(ctx)
        }
        // 1. QSTileImpl.mContext (real com.android.systemui themed Context for SystemUI tiles)
        addUnique(tile?.let { field(it, "mContext") as? Context })
        // 2. Native QSCardItemIconView's Context (constructed with sysUIContext in HyperOS)
        addUnique((call(card, "getIcon") as? View)?.context)
        // 3. Process applicationContext (com.android.systemui in SystemUI process)
        addUnique(card.context.applicationContext)
        // 4. Captured QSController context + plugin card context (for plugin tiles like MiShareTile)
        addUnique(sysUiContextRef?.get())
        addUnique(card.context)
        return list
    }

    /**
     * Loads and binds the live icon Drawable directly from `QSTile.State` (`iconSupplier` -> `icon`)
     * using `com.android.systemui`'s themed Context (with plugin Context fallback), preserving
     * user-applied MIUI/HyperOS themes and matching `QSCardItemIconView`'s AVD final-frame rendering.
     */
    private fun bindThemedTileIcon(
        targetView: ImageView,
        card: ViewGroup,
        tile: Any?,
        iconObj: Any?,
        tintColor: Int,
        kind: SlotKind,
        active: Boolean,
    ) {
        val resource = CcConnectionAppearance.icon(kind.name, active)
        if (resource != null) {
            val drawable = runCatching {
                val context = iconContext ?: card.context.createPackageContext(BuildConfig.APPLICATION_ID, 0)
                    .also { iconContext = it }
                context.getDrawable(resource)?.mutate()
            }.getOrNull()
            if (drawable != null) {
                drawable.setTint(tintColor)
                targetView.scaleX = 1f
                targetView.scaleY = 1f
                targetView.setImageDrawable(drawable)
                return
            }
        }
        if (iconObj == null) {
            targetView.setImageDrawable(null)
            return
        }

        val contexts = candidateIconContexts(card, tile)
        var rawDrawable: Drawable? = null
        var loadedContext: Context? = null
        for (ctx in contexts) {
            rawDrawable = runCatching { call(iconObj, "getInvisibleDrawable", ctx) as? Drawable }.getOrNull()
                ?: runCatching { call(iconObj, "getDrawable", ctx) as? Drawable }.getOrNull()
            if (rawDrawable != null) {
                loadedContext = ctx
                break
            }
        }
        if (rawDrawable == null) {
            targetView.setImageDrawable(null)
            return
        }

        val isAvd = rawDrawable is AnimatedVectorDrawable
        // Clone static drawables (e.g. MiShareTile's shared DrawableIcon) using the exact Context
        // that loaded them so tinting here NEVER mutates or flashes the lower small tile's icon.
        val drawable = if (!isAvd) {
            val cs = rawDrawable.constantState
            (if (cs != null && loadedContext != null) cs.newDrawable(loadedContext.resources) else rawDrawable).mutate()
        } else {
            rawDrawable.mutate()
        }
        drawable.setAutoMirrored(false)
        drawable.setTint(tintColor)

        // HyperOS SystemUI QS AnimatedVectorDrawables use a 71.5dp canvas around a ~34dp glyph,
        // while static plugin icons (e.g. MiShareTile) fill their 34dp viewport tightly.
        val visualScale = if (isAvd) 1.95f else 1f
        targetView.scaleX = visualScale
        targetView.scaleY = visualScale
        targetView.setImageDrawable(drawable)

        if (isAvd) {
            val avd = drawable as AnimatedVectorDrawable
            runCatching {
                val utils = card.javaClass.classLoader?.loadClass("miui.systemui.util.AnimatedVectorDrawableUtils")
                utils?.getMethod("forceAnimationOnUI", AnimatedVectorDrawable::class.java)?.invoke(null, avd)
            }
            runCatching {
                if (!avd.isRunning) avd.start()
                avd.stop()
            }
        }
    }

    /**
     * Resolves localized title & subtitle directly from the real `QSTile.State` and SystemUI/Plugin
     * string resources (`accessibility_sliding_button_state_description_on/off`).
     */
    private fun resolveLocalizedTitleAndStatus(
        sysContext: Context,
        pluginContext: Context,
        kind: SlotKind,
        tileState: Any?,
        stateInt: Int,
    ): Pair<String, String> {
        val rawLabel = (field(tileState, "label") as? CharSequence)?.toString()?.trim().orEmpty()
        val rawSecondary = (field(tileState, "secondaryLabel") as? CharSequence)?.toString()?.trim().orEmpty()

        val defaultTitle = lookupSystemString(sysContext, pluginContext, kind.fallbackResNames)
            ?: tr(sysContext, "cc_connection_${kind.name.lowercase()}", kind.fallbackZh)

        val onText = lookupSystemString(
            pluginContext,
            sysContext,
            listOf("accessibility_sliding_button_state_description_on", "abc_capital_on"),
        ) ?: tr(sysContext, "cc_connection_on", "已开启")

        val offText = lookupSystemString(
            pluginContext,
            sysContext,
            listOf("accessibility_sliding_button_state_description_off", "abc_capital_off"),
        ) ?: tr(sysContext, "cc_connection_off", "已关闭")

        val active = stateInt == 2
        val baseStatus = if (active) onText else offText

        // HyperOS WifiTile / BluetoothTile / CellularTile sometimes replace `state.label` with the
        // connected SSID / device / carrier name when active while leaving `secondaryLabel` blank.
        val replacesLabelWithDetail = kind == SlotKind.WIFI || kind == SlotKind.BLUETOOTH || kind == SlotKind.CELL
        if (active && replacesLabelWithDetail && rawSecondary.isBlank() && rawLabel.isNotBlank() && !rawLabel.equals(defaultTitle, ignoreCase = true)) {
            return defaultTitle to rawLabel
        }

        val title = rawLabel.ifBlank { defaultTitle }
        val status = when {
            rawSecondary.isNotBlank() -> rawSecondary
            else -> baseStatus
        }
        return title to status
    }

    private fun lookupSystemString(primary: Context, secondary: Context, names: List<String>): String? {
        for (ctx in arrayOf(primary, secondary)) {
            val res = ctx.resources
            val pkg = ctx.packageName
            for (name in names) {
                val id = res.getIdentifier(name, "string", pkg)
                if (id != 0) {
                    val value = runCatching { res.getString(id).trim() }.getOrNull()
                    if (!value.isNullOrEmpty()) return value
                }
            }
        }
        return null
    }

    // --- Expanded Connectivity Overlay (mirrors Focus Mode / Brightness-Volume Secondary Panel) ---

    private fun resolveMainGridTopMarginPx(
        card: ViewGroup,
        host: ViewGroup,
        hostScreenTop: Int,
        fallbackMinPx: Int,
    ): Int {
        val parentGrid = card.parent as? ViewGroup
        if (parentGrid != null) {
            val childLoc = IntArray(2)
            var minTopOnScreen = Int.MAX_VALUE
            for (i in 0 until parentGrid.childCount) {
                val child = parentGrid.getChildAt(i)
                if (child.visibility == View.VISIBLE && child.height > 0) {
                    child.getLocationOnScreen(childLoc)
                    if (childLoc[1] < minTopOnScreen) {
                        minTopOnScreen = childLoc[1]
                    }
                }
            }
            if (minTopOnScreen != Int.MAX_VALUE) {
                val relativeTop = minTopOnScreen - hostScreenTop
                if (relativeTop in fallbackMinPx..(host.height / 2)) {
                    return relativeTop
                }
            }
            val gridLoc = IntArray(2)
            parentGrid.getLocationOnScreen(gridLoc)
            val gridTop = gridLoc[1] + parentGrid.paddingTop - hostScreenTop
            if (gridTop in fallbackMinPx..(host.height / 2)) {
                return gridTop
            }
        }
        return fallbackMinPx
    }

    private fun resolveOverlayHostAndPanelTarget(card: ViewGroup): Pair<ViewGroup, View?>? {
        val rootView = card.rootView as? ViewGroup ?: return null
        var cursor: View? = card
        var mainPanelContainer: View? = null
        while (cursor != null && cursor !== rootView) {
            val entryName = if (cursor.id != View.NO_ID) {
                runCatching { cursor.resources.getResourceEntryName(cursor.id) }.getOrNull()
            } else {
                null
            }
            if (entryName == "main_panel_container") {
                mainPanelContainer = cursor
                break
            }
            cursor = cursor.parent as? View
        }
        val mainPanelRoot = mainPanelContainer?.parent as? ViewGroup
        val windowContainer = mainPanelRoot?.parent as? ViewGroup
        if (mainPanelRoot != null && windowContainer != null) {
            return windowContainer to mainPanelRoot
        }
        var childOfRoot: View? = card
        while (childOfRoot != null && childOfRoot.parent !== rootView) {
            childOfRoot = childOfRoot.parent as? View
        }
        return rootView to childOfRoot
    }

    private fun showExpandedOverlay(card: ViewGroup, cardState: ConnectivityCardState) {
        dismissExpandedOverlay(immediate = true)
        ensureTileBindings(card, cardState)
        setTileBindingsListening(cardState, true)

        val (host, hiddenPanelTarget) = resolveOverlayHostAndPanelTarget(card) ?: return
        val context = card.context
        val pluginLoader = card.javaClass.classLoader
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).roundToInt()

        val cardLoc = IntArray(2)
        val hostLoc = IntArray(2)
        card.getLocationOnScreen(cardLoc)
        host.getLocationOnScreen(hostLoc)
        val topMarginPx = resolveMainGridTopMarginPx(card, host, hostLoc[1], dp(84))
        val hostCenterX = hostLoc[0] + host.width / 2f
        val hostCenterY = hostLoc[1] + topMarginPx + (host.height - topMarginPx) / 2f
        val cardCenterX = cardLoc[0] + card.width / 2f
        val cardCenterY = cardLoc[1] + card.height / 2f
        val initialDeltaX = ((cardCenterX - hostCenterX) * 0.20f).coerceIn(-84f * d, 84f * d)
        val initialDeltaY = ((cardCenterY - hostCenterY) * 0.22f).coerceIn(-96f * d, 96f * d)

        val overlayRoot = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            clipChildren = false
            clipToPadding = false
            alpha = 0f
            elevation = 24f * d
            setOnClickListener { dismissExpandedOverlay(immediate = false) }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    if (!dismissDetailPopup()) dismissExpandedOverlay(immediate = false)
                    true
                } else {
                    false
                }
            }
        }

        val scrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
            clipChildren = false
            clipToPadding = false
        }

        val totalWidth = minOf(dp(390), (host.width * 0.812f).roundToInt())
        val rowGap = (totalWidth * 0.047f).roundToInt()
        val colGap = rowGap
        val halfWidth = (totalWidth - colGap) / 2
        val squareHeight = halfWidth
        val pillHeight = (totalWidth * 0.214f).roundToInt()
        val useNativeMaterial = glassPreferences?.let(::readControlCenterLiquidGlass) != true &&
            isNativeTileMaterialEnabled(pluginLoader, context)
        val expandedSlots = HashMap<SlotKind, ExpandedSlotViews>()

        val stack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, 0, dp(24))
            clipChildren = false
            clipToPadding = false
        }

        // Row 1: Full-width Airplane Mode pill
        val airplanePill = buildExpandedPillCard(
            card = card,
            cardState = cardState,
            pluginLoader = pluginLoader,
            useNativeMaterial = useNativeMaterial,
            kind = SlotKind.AIRPLANE,
            heightPx = pillHeight,
            expandedSlots = expandedSlots,
        )
        stack.addView(airplanePill, LinearLayout.LayoutParams(totalWidth, pillHeight))

        // Row 2: 2-column square cards — Wi-Fi + Xiaomi Share (replaces AirDrop)
        val row2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        val wifiCard = buildExpandedSquareCard(
            card = card,
            cardState = cardState,
            pluginLoader = pluginLoader,
            useNativeMaterial = useNativeMaterial,
            kind = SlotKind.WIFI,
            cardWidthPx = halfWidth,
            expandedSlots = expandedSlots,
        )
        val mishareCard = buildExpandedSquareCard(
            card = card,
            cardState = cardState,
            pluginLoader = pluginLoader,
            useNativeMaterial = useNativeMaterial,
            kind = SlotKind.MISHARE,
            cardWidthPx = halfWidth,
            expandedSlots = expandedSlots,
        )
        row2.addView(wifiCard, LinearLayout.LayoutParams(halfWidth, squareHeight))
        row2.addView(mishareCard, LinearLayout.LayoutParams(halfWidth, squareHeight).apply { marginStart = colGap })
        stack.addView(row2, LinearLayout.LayoutParams(totalWidth, squareHeight).apply { topMargin = rowGap })

        // Row 3: 2-column square cards — Cellular Data + Bluetooth
        val row3 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        val cellCard = buildExpandedSquareCard(
            card = card,
            cardState = cardState,
            pluginLoader = pluginLoader,
            useNativeMaterial = useNativeMaterial,
            kind = SlotKind.CELL,
            cardWidthPx = halfWidth,
            expandedSlots = expandedSlots,
        )
        val btCard = buildExpandedSquareCard(
            card = card,
            cardState = cardState,
            pluginLoader = pluginLoader,
            useNativeMaterial = useNativeMaterial,
            kind = SlotKind.BLUETOOTH,
            cardWidthPx = halfWidth,
            expandedSlots = expandedSlots,
        )
        row3.addView(cellCard, LinearLayout.LayoutParams(halfWidth, squareHeight))
        row3.addView(btCard, LinearLayout.LayoutParams(halfWidth, squareHeight).apply { marginStart = colGap })
        stack.addView(row3, LinearLayout.LayoutParams(totalWidth, squareHeight).apply { topMargin = rowGap })

        // Row 4: Full-width Personal Hotspot pill
        val hotspotPill = buildExpandedPillCard(
            card = card,
            cardState = cardState,
            pluginLoader = pluginLoader,
            useNativeMaterial = useNativeMaterial,
            kind = SlotKind.HOTSPOT,
            heightPx = pillHeight,
            expandedSlots = expandedSlots,
        )
        stack.addView(hotspotPill, LinearLayout.LayoutParams(totalWidth, pillHeight).apply { topMargin = rowGap })

        // Row 5 (Optional): Full-width pill for the 4th mini-slot (VPN / NFC / Location) if available
        if (cardState.bindings.containsKey(SlotKind.EXTRA)) {
            val extraPill = buildExpandedPillCard(
                card = card,
                cardState = cardState,
                pluginLoader = pluginLoader,
                useNativeMaterial = useNativeMaterial,
                kind = SlotKind.EXTRA,
                heightPx = pillHeight,
                expandedSlots = expandedSlots,
            )
            stack.addView(extraPill, LinearLayout.LayoutParams(totalWidth, pillHeight).apply { topMargin = rowGap })
        }

        scrollView.addView(
            stack,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            ),
        )
        overlayRoot.addView(
            scrollView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                topMargin = topMarginPx
            },
        )

        updateBlurEnhanceClip(pluginLoader, overlayRoot, false)
        updateBlurEnhanceClip(pluginLoader, scrollView, false)
        updateBlurEnhanceClip(pluginLoader, stack, false)
        updateBlurEnhanceClip(pluginLoader, row2, false)
        updateBlurEnhanceClip(pluginLoader, row3, false)

        host.addView(
            overlayRoot,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        overlayRoot.requestFocus()

        val overlayRecord = ActiveConnectivityOverlay(
            cardRef = WeakReference(card),
            host = host,
            overlayRoot = overlayRoot,
            stack = stack,
            hiddenPanelTarget = hiddenPanelTarget,
            collapseDeltaX = initialDeltaX,
            collapseDeltaY = initialDeltaY,
            expandedSlots = expandedSlots,
        )
        activeOverlay = overlayRecord
        val systemContext = resolveSystemUiContext(card, cardState.bindings[SlotKind.WIFI]?.tile)
        connectionReader.execute {
            val snapshot = mapOf(
                SlotKind.WIFI to savedNetworks(systemContext),
                SlotKind.BLUETOOTH to pairedDevices(systemContext),
            )
            mainHandler.post {
                if (activeOverlay === overlayRecord) {
                    overlayRecord.saved = snapshot
                    val pending = overlayRecord.whenReady
                    overlayRecord.whenReady = null
                    pending?.invoke()
                }
            }
        }
        overlayChanged(overlayRoot)
        ControlCenterOverlayBackRouter.setActiveOverlay(
            module = module,
            classLoader = card.javaClass.classLoader,
            token = overlayRecord,
            onBackDismiss = {
                if (!dismissDetailPopup()) dismissExpandedOverlay(immediate = false)
            },
            onForceClose = { dismissExpandedOverlay(immediate = true) },
        )
        refreshAllSlots(card, cardState)

        // Match HyperOS MainPanelAnimController hide animation: alpha -> 0f, scale -> 0.95f.
        hiddenPanelTarget?.let { target ->
            target.animate().cancel()
            target.pivotX = target.width / 2f
            target.pivotY = target.height / 2f
            target.animate()
                .alpha(0f)
                .scaleX(0.95f)
                .scaleY(0.95f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    if (activeOverlay === overlayRecord) {
                        target.visibility = View.INVISIBLE
                    }
                }
                .start()
        }

        stack.scaleX = 0.88f
        stack.scaleY = 0.88f
        stack.translationX = initialDeltaX
        stack.translationY = initialDeltaY
        overlayRoot.animate()
            .alpha(1f)
            .setDuration(200L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        stack.animate()
            .scaleX(1f)
            .scaleY(1f)
            .translationX(0f)
            .translationY(0f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun buildExpandedPillCard(
        card: ViewGroup,
        cardState: ConnectivityCardState,
        pluginLoader: ClassLoader?,
        useNativeMaterial: Boolean,
        kind: SlotKind,
        heightPx: Int,
        expandedSlots: HashMap<SlotKind, ExpandedSlotViews>,
    ): FrameLayout {
        val context = card.context
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).roundToInt()
        val cornerRadiusPx = heightPx / 2f

        val pill = createExpandedGlassContainer(
            context = context,
            pluginLoader = pluginLoader,
            useNativeMaterial = useNativeMaterial,
            cornerRadiusPx = cornerRadiusPx,
            onClick = {
                invokeSlotClick(card, cardState, kind)
            },
            onLongClick = {
                if (invokeSlotLongClick(cardState, kind)) {
                    dismissExpandedOverlay(immediate = false)
                }
            },
        )

        val contentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(20), 0)
        }

        val circleSize = dp(46)
        val circle = FrameLayout(context).apply {
            clipToOutline = true
            outlineProvider = OVAL_OUTLINE_PROVIDER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x33FFFFFF)
            }
        }
        val icon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        circle.addView(icon, FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(0xF5FFFFFF.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val status = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(0xB8FFFFFF.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(0, dp(2), 0, 0)
        }
        textCol.addView(title)
        textCol.addView(status)

        contentRow.addView(circle, LinearLayout.LayoutParams(circleSize, circleSize))
        contentRow.addView(
            textCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(14)
            },
        )

        pill.addView(contentRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        expandedSlots[kind] = ExpandedSlotViews(circle, icon, title, status)
        return pill
    }

    private fun buildExpandedSquareCard(
        card: ViewGroup,
        cardState: ConnectivityCardState,
        pluginLoader: ClassLoader?,
        useNativeMaterial: Boolean,
        kind: SlotKind,
        cardWidthPx: Int,
        expandedSlots: HashMap<SlotKind, ExpandedSlotViews>,
    ): FrameLayout {
        val context = card.context
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).roundToInt()
        val cornerRadiusPx = 28f * d

        val square = createExpandedGlassContainer(
            context = context,
            pluginLoader = pluginLoader,
            useNativeMaterial = useNativeMaterial,
            cornerRadiusPx = cornerRadiusPx,
            onClick = {
                invokeSlotClick(card, cardState, kind)
            },
            onLongClick = {
                if (invokeSlotLongClick(cardState, kind)) {
                    dismissExpandedOverlay(immediate = false)
                }
            },
        )

        val circleSize = dp(52)
        val circle = FrameLayout(context).apply {
            clipToOutline = true
            outlineProvider = OVAL_OUTLINE_PROVIDER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x33FFFFFF)
            }
        }
        val icon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        circle.addView(icon, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
        square.addView(
            circle,
            FrameLayout.LayoutParams(circleSize, circleSize, Gravity.START or Gravity.TOP).apply {
                marginStart = dp(18)
                topMargin = dp(18)
            },
        )

        val bottomCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
        }
        val title = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(0xF5FFFFFF.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val statusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, 0)
        }
        val status = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(0xB8FFFFFF.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            maxWidth = (cardWidthPx - dp(if (kind.showChevronInExpanded) 46 else 32)).coerceAtLeast(dp(48))
        }
        statusRow.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            weight = 0f
        })
        if (kind.showChevronInExpanded) {
            val chevron = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageDrawable(CcFocusIcons.arrowUpDownDrawable(0x9EFFFFFF.toInt()))
            }
            statusRow.isFocusable = true
            statusRow.minimumHeight = dp(36)
            statusRow.setOnClickListener { showDetailPopup(cardState, kind, square) }
            statusRow.addView(
                chevron,
                LinearLayout.LayoutParams(dp(8), dp(12)).apply {
                    marginStart = dp(4)
                },
            )
        }

        bottomCol.addView(title)
        bottomCol.addView(statusRow)
        square.addView(
            bottomCol,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.BOTTOM,
            ).apply {
                marginStart = dp(18)
                marginEnd = dp(16)
                bottomMargin = dp(if (kind.showChevronInExpanded) 8 else 18)
            },
        )

        expandedSlots[kind] = ExpandedSlotViews(circle, icon, title, status)
        return square
    }

    private fun createExpandedGlassContainer(
        context: Context,
        pluginLoader: ClassLoader?,
        useNativeMaterial: Boolean,
        cornerRadiusPx: Float,
        onClick: () -> Unit,
        onLongClick: () -> Unit,
    ): FrameLayout {
        val d = context.resources.displayMetrics.density
        val container = FrameLayout(context).apply {
            isClickable = true
            isFocusable = true
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(85L).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f).setDuration(125L).start()
                }
                false
            }
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
            setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onLongClick()
                true
            }
        }

        container.tag = CC_FOLDER_GLASS_TAG
        val nativeApplied = useNativeMaterial && applyNativeTileMaterial(pluginLoader, container)
        if (!nativeApplied) {
            container.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerRadiusPx
                setColor(0x36FFFFFF)
                setStroke((1f * d).roundToInt().coerceAtLeast(1), 0x42FFFFFF)
            }
        }
        return container
    }

    private fun isNativeTileMaterialEnabled(pluginLoader: ClassLoader?, context: Context): Boolean {
        val loader = pluginLoader ?: return false
        return runCatching {
            val utilsClass = loader.loadClass("miui.systemui.controlcenter.utils.ControlCenterUtils")
            val m = utilsClass.getMethod("getBackgroundMaterialOpenedWithoutSuperPower", Context::class.java)
            (m.invoke(null, context) as? Boolean) == true
        }.getOrDefault(false)
    }

    private fun applyNativeTileMaterial(pluginLoader: ClassLoader?, view: View): Boolean {
        val loader = pluginLoader ?: return false
        return runCatching {
            val blurCompatClass = loader.loadClass("miui.systemui.util.MiBlurCompat")
            val blendTokenClass = loader.loadClass("miui.systemui.util.MiuiColorBlendToken")
            val bgStyleClass = loader.loadClass("miui.systemui.util.MiBackgroundStyle")

            val blendInstance = blendTokenClass.getField("INSTANCE").get(null)
            val bgStyleInstance = bgStyleClass.getField("INSTANCE").get(null)

            val colorToken = blendTokenClass.getMethod("getCC_TILE_DEFAULT_BLEND_COLORS").invoke(blendInstance) ?: return false
            val glassToken = bgStyleClass.getMethod("getDEFAULT_GLASS_TOKEN").invoke(bgStyleInstance) ?: return false

            view.background = null
            val setBlurMode = blurCompatClass.getMethod("setMiViewBlurModeCompat", View::class.java, Int::class.javaPrimitiveType)
            setBlurMode.invoke(null, view, 1)

            val setStyle = bgStyleClass.methods.firstOrNull {
                it.name == "setMiBackgroundStyle" && it.parameterCount == 3
            } ?: return false
            setStyle.invoke(null, view, colorToken, glassToken)
            true
        }.getOrDefault(false)
    }

    private fun updateBlurEnhanceClip(pluginLoader: ClassLoader?, viewGroup: ViewGroup, clip: Boolean) {
        val loader = pluginLoader ?: return
        runCatching {
            val utilsClass = loader.loadClass("miui.systemui.controlcenter.utils.ControlCenterUtils")
            val instance = utilsClass.getField("INSTANCE").get(null)
            val m = utilsClass.methods.firstOrNull {
                it.name == "updateBlurEnhanceClip" && it.parameterCount == 2
            } ?: return
            m.invoke(instance, viewGroup, clip)
        }
    }

    @Suppress("DEPRECATION")
    private fun savedNetworks(context: Context): List<SavedConnection> = runCatching {
        val wifi = context.getSystemService(android.net.wifi.WifiManager::class.java)
        val current = wifi.connectionInfo?.networkId
        wifi.configuredNetworks.orEmpty().filter { network ->
            val selection = call(network, "getNetworkSelectionStatus")
            network.networkId == current || call(selection, "getHasEverConnected") == true
        }.map { network ->
            SavedConnection(network.SSID.orEmpty().removeSurrounding("\""), network.networkId == current) {
                val connect = wifi.javaClass.methods.first { it.name == "connect" &&
                    it.parameterCount == 2 && it.parameterTypes[0] == Int::class.javaPrimitiveType }
                connect.invoke(wifi, network.networkId, null)
                true
            }
        }.sortedByDescending { it.connected }.distinctBy { it.name }
    }.onFailure { HookModuleLogger.log(module, Log.WARN, "HyperChanger", "Cannot read saved networks", it) }.getOrDefault(emptyList())

    private fun pairedDevices(context: Context): List<SavedConnection> = runCatching {
        val adapter = context.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
        adapter?.bondedDevices.orEmpty().map { device ->
            SavedConnection(device.alias ?: device.name ?: device.address, call(device, "isConnected") == true) {
                val result = device.javaClass.getMethod("connect").invoke(device)
                result == null || result == true || result == 0
            }
        }.sortedWith(compareByDescending<SavedConnection> { it.connected }.thenBy { it.name })
    }.onFailure { HookModuleLogger.log(module, Log.WARN, "HyperChanger", "Cannot read paired devices", it) }.getOrDefault(emptyList())

    private fun showDetailPopup(state: ConnectivityCardState, kind: SlotKind, anchor: FrameLayout) {
        val overlay = activeOverlay ?: return
        if (detailPopup != null) return
        overlay.whenReady = null
        val entry = state.bindings[kind] ?: return
        if (kind != SlotKind.MISHARE && overlay.saved == null) {
            overlay.whenReady = { showDetailPopup(state, kind, anchor) }
            return
        }
        val context = anchor.context
        val width = minOf(overlay.overlayRoot.width, (anchor.width * 1.61f).roundToInt())
        if (width <= 0) return
        val rowHeight = (width * .172f).roundToInt().coerceAtLeast(1)
        val pad = rowHeight / 6
        val menu = FrameLayout(context).apply {
            isClickable = true
            setPadding(0, pad, 0, pad)
            setOnLongClickListener {
                if (invokeSlotLongClick(state, kind)) dismissExpandedOverlay(immediate = true)
                true
            }
        }
        val rows = overlay.saved?.get(kind).orEmpty()
        val rowCount = if (kind == SlotKind.MISHARE) {
            addMiShareOptions(menu, entry) ?: return
            3
        } else {
            val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val settings = if (kind == SlotKind.WIFI) tr(context, "cc_wifi_settings_menu", "Wi-Fi 设置…")
                else tr(context, "cc_bt_settings_menu", "蓝牙设置…")
            fun add(label: String, checked: Boolean, action: () -> Unit) {
                val row = TextView(context).apply {
                    text = if (checked) "✓   $label" else label
                    gravity = Gravity.CENTER_VERTICAL
                    setPaddingRelative(if (checked) pad * 3 else pad * 6, 0, pad, 0)
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(Color.WHITE)
                    textSize = 16f
                    setOnClickListener { action() }
                    setOnLongClickListener { menu.performLongClick() }
                }
                column.addView(row, -1, rowHeight)
            }
            for (device in rows) add(device.name, device.connected) {
                if (device.connected || runCatching(device.connect).getOrDefault(false)) dismissDetailPopup()
                else menu.performLongClick()
            }
            add(settings, false) { menu.performLongClick() }
            menu.addView(ScrollView(context).apply { addView(column) }, FrameLayout.LayoutParams(-1, -1))
            (rows.size + 1).coerceAtMost(6)
        }
        val morph = ConnectivityTileMorph(anchor, overlay.overlayRoot, menu, width, rowCount * rowHeight + pad * 2,
            dismiss = { dismissDetailPopup() }, finished = { detailPopup = null })
        detailPopup = morph
        morph.open()
    }

    private fun addMiShareOptions(panel: FrameLayout, entry: BoundTileEntry): (() -> Unit)? {
        val context = panel.context
        val shareResources = runCatching {
            context.packageManager.getResourcesForApplication("com.miui.mishare.connectivity")
        }.getOrNull() ?: return null
        val tile = entry.tile
        val service = method(tile.javaClass, "startMiShareService", 2)?.apply { isAccessible = true }
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val selected = (field(tile, "cachedSwitchStatus") as? Int) ?: 0
        val options = listOf(0 to "switch_mode_close_os3", 1 to "switch_mode_sameaccount", 2 to "switch_mode_all")
        for ((mode, name) in options) {
            val id = shareResources.getIdentifier(name, "string", "com.miui.mishare.connectivity")
            if (id == 0) return null
            val option = TextView(context).apply {
                val label = if (mode == 2) shareResources.getString(id, 10) else shareResources.getText(id)
                text = android.text.SpannableStringBuilder(if (selected == mode) "✓" else "").apply {
                    append("\t").append(label)
                    setSpan(android.text.style.TabStopSpan.Standard((22 * resources.displayMetrics.density).roundToInt()), 0, length, 0)
                }
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(if (selected == mode) Color.WHITE else 0xD9FFFFFF.toInt())
                setTypeface(null, if (selected == mode) Typeface.BOLD else Typeface.NORMAL)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding((14 * resources.displayMetrics.density).roundToInt(), 0, 0, 0)
                isSelected = selected == mode
                isFocusable = true
                setOnClickListener {
                    if (mode == 0 || service == null) {
                        // The tile's service converts 0 back to same-account on this ROM.
                        val intent = runCatching { call(tile, "getLongClickIntent") as? android.content.Intent }.getOrNull()
                        if (intent != null) {
                            openingSettings()
                            dismissExpandedOverlay(immediate = true)
                            runCatching { context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        }
                    } else if (runCatching { service.invoke(tile, mode, true) }.isSuccess) dismissDetailPopup()
                }
            }
            list.addView(option, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        panel.addView(list, FrameLayout.LayoutParams(-1, -1))
        return {}
    }

    private fun dismissDetailPopup(immediate: Boolean = false): Boolean {
        activeOverlay?.whenReady = null
        val morph = detailPopup ?: return false
        morph.close(immediate)
        return true
    }

    private fun dismissExpandedOverlay(immediate: Boolean) {
        val current = activeOverlay ?: return
        dismissDetailPopup(immediate = true)
        activeOverlay = null
        ControlCenterOverlayBackRouter.clearActiveOverlay(current)
        if (immediate) {
            current.overlayRoot.animate().cancel()
            current.stack.animate().cancel()
            current.hiddenPanelTarget?.let {
                it.animate().cancel()
                it.visibility = View.VISIBLE
                it.alpha = 1f
                it.scaleX = 1f
                it.scaleY = 1f
            }
            runCatching { current.host.removeView(current.overlayRoot) }
            overlayChanged(null)
            return
        }
        animateControlCenterOverlayReturn(
            current.hiddenPanelTarget, current.overlayRoot, current.stack,
            current.collapseDeltaX, current.collapseDeltaY,
        ) {
            runCatching { current.host.removeView(current.overlayRoot) }
            if (activeOverlay == null) overlayChanged(null)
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

    private fun call(target: Any?, name: String, vararg args: Any?): Any? {
        target ?: return null
        val m = generateSequence(target.javaClass) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name == name && it.parameterCount == args.size }
            ?: return null
        m.isAccessible = true
        return m.invoke(target, *args)
    }

    internal companion object {
        @Volatile internal var creatingDetailFakeTiles: Boolean = false
        const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        const val PLUGIN_PACKAGE = "miui.systemui.plugin"
        const val QS_CARD_ITEM_VIEW = "miui.systemui.controlcenter.qs.tileview.QSCardItemView"
        const val QS_CONTROLLER = "miui.systemui.controlcenter.qs.QSController"
        const val QS_CARDS_CONTROLLER = "miui.systemui.controlcenter.panel.main.qs.QSCardsController"
        const val DETAIL_PANEL_ANIMATOR = "miui.systemui.controlcenter.panel.secondary.detail.DetailPanelAnimator"
        const val DETAIL_PANEL_TILES_DELEGATE = "miui.systemui.controlcenter.panel.secondary.detail.DetailPanelTilesDelegate"
        val TARGET_CLASSES = setOf(
            QS_CARD_ITEM_VIEW,
            QS_CONTROLLER,
            QS_CARDS_CONTROLLER,
            DETAIL_PANEL_ANIMATOR,
            DETAIL_PANEL_TILES_DELEGATE,
        )
        val OVAL_OUTLINE_PROVIDER = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
    }
}
