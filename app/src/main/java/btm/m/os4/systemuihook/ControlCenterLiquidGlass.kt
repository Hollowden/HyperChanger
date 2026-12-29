// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

import android.app.KeyguardManager
import android.content.SharedPreferences
import io.github.libxposed.api.XposedInterface.ExceptionMode
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.BlendModeColorFilter
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.SurfaceControl
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.TextView
import btm.m.os4.systemuihook.hypermusiccover.Main
import btm.m.os4.systemuihook.hypermusiccover.ShadeLayer
import btm.m.os4.systemuihook.hypermusiccover.Xp
import btm.m.os4.systemuihook.hypermusiccover.next.island.MediaCardMorphState
import btm.m.os4.systemuihook.newnotificationcenter.AuroraBackdropCapture
import java.util.Collections
import java.util.WeakHashMap
import java.util.function.UnaryOperator
import kotlin.math.roundToInt

internal fun glassTrackRadius(width: Float, height: Float) = minOf(width, height).coerceAtLeast(0f) * .5f

internal data class ControlCenterSharedBackdrop(
    val bitmap: Bitmap,
    val fillBitmap: Bitmap?,
    val rawBitmap: Bitmap?,
    val crop: Rect,
    val scaleX: Float,
    val scaleY: Float,
    val style: FixedGlassStyle,
    val sceneBrightness: Float,
    val diffusion: Float,
)

internal fun currentControlCenterBackdrop(): ControlCenterSharedBackdrop? =
    latestControlCenterLiquidGlass?.currentSharedBackdrop()

internal fun setActiveControlCenterFolderOverlay(view: ViewGroup?) {
    latestControlCenterLiquidGlass?.setFolderOverlay(view)
}

internal fun notifyControlCenterOverlayMutated() {
    latestControlCenterLiquidGlass?.notifyOverlayMutated()
}

/**
 * Register a view created by a SystemUI adapter with the same captured frame used by the
 * control-center surfaces.  HyperOS creates the connectivity widget outside the OEM card
 * classes, so class-name discovery cannot see its background until the adapter has already
 * drawn the first frame.
 */
internal fun registerControlCenterGlassView(view: View, button: Boolean = false) {
    latestControlCenterLiquidGlass?.registerExternalGlassView(view, button)
}

@Volatile
private var latestControlCenterLiquidGlass: ControlCenterLiquidGlass? = null

/** One cropped GPU frame for all visible surfaces in the main Control Center. */
internal class ControlCenterLiquidGlass(private val module: HyperSystemUiModule) {
    init {
        latestControlCenterLiquidGlass = this
    }
    private val neutralFrame by lazy {
        // 使用低透明度玻璃态占位底，避免首帧抓屏未就绪时露出不透明死灰背景，同时自然透出底层高斯模糊
        Backdrop(Rect(0, 0, 1, 1), Bitmap.createBitmap(intArrayOf(0x26E8EEF6), 1, 1, Bitmap.Config.ARGB_8888))
    }
    private val handler = Handler(Looper.getMainLooper())
    private val backgrounds = ControlCenterGlassBackgrounds(module)
    private var preferences: SharedPreferences? = null
    private val pendingExternalSurfaces = WeakHashMap<View, Surface>()
    private var expanded = false
    private var closing = false
    private var suspendCaptureUntil = 0L

    fun onOpeningSettings() {
        suspendCaptureUntil = SystemClock.uptimeMillis() + 180L
    }
    private var session: PanelSession? = null
    private val notificationSessions = Collections.newSetFromMap(WeakHashMap<PanelSession, Boolean>())
    private val volumeSessions = Collections.newSetFromMap(WeakHashMap<PanelSession, Boolean>())
    private var notificationInstalled = false

    private fun collectActiveBitmaps(): java.util.IdentityHashMap<Bitmap, Boolean> {
        val active = java.util.IdentityHashMap<Bitmap, Boolean>()
        fun record(bitmap: Bitmap?) {
            if (bitmap != null) active[bitmap] = java.lang.Boolean.TRUE
        }
        record(neutralFrame.bitmap)
        session?.collectActiveBitmaps(::record)
        notificationSessions.forEach { it.collectActiveBitmaps(::record) }
        volumeSessions.forEach { it.collectActiveBitmaps(::record) }
        return active
    }

    private fun scheduleBitmapRecycle(candidates: List<Bitmap?>) {
        val distinct = java.util.IdentityHashMap<Bitmap, Boolean>()
        candidates.forEach { bmp ->
            if (bmp != null && !bmp.isRecycled && bmp !== neutralFrame.bitmap) {
                distinct[bmp] = java.lang.Boolean.TRUE
            }
        }
        if (distinct.isEmpty()) return
        val toCheck = distinct.keys.toList()
        // 延迟 650ms 再回收：确保 HWUI RenderThread 渲染完旧帧，并避开淡出交接与二级弹层动画期
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (folderOverlay?.isShown == true) {
                    handler.postDelayed(this, 650L)
                    return
                }
                val active = collectActiveBitmaps()
                toCheck.forEach { bmp ->
                    if (!bmp.isRecycled && !active.containsKey(bmp)) {
                        runCatching { bmp.recycle() }
                    }
                }
            }
        }, 650L)
    }
    @Volatile private var lockscreenWallpaperDim = 0f
    private val lockscreenFaces = WeakHashMap<ImageView, SoftGlassSlot>()

    fun setLockscreenFace(view: ImageView, slot: SoftGlassSlot?): Boolean {
        val liquidActive = preferences?.let(::isLiquidGlassEnabled) == true
        val fixedSlot = slot?.takeIf { notificationInstalled && !rendererFailed && liquidActive }
        val previous = if (fixedSlot == null) lockscreenFaces.remove(view) else lockscreenFaces.put(view, fixedSlot)
        if (previous != fixedSlot) view.requestLayout()
        return fixedSlot != null
    }
    private var styles = SoftGlassSlot.entries.associateWith { it.default }
    @Volatile private var meiloxDiffusion = DEFAULT_MEILOX_GLASS_DIFFUSION
    @Volatile private var meiloxTuning = MeiloxGlassTuning()
    @Volatile private var controlRadiusSettings = ControlCenterRadiusSettings()
    private var rendererFailed = false
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key.startsWith(FIXED_GLASS_PREFIX) ||
            key.startsWith("control_center_radius_") ||
            key == KEY_MEILOX_GLASS_DIFFUSION ||
            key == KEY_MEILOX_REFRACTION_SCALE || key == KEY_MEILOX_BORDER_OPACITY ||
            key == KEY_MEILOX_BOTTOM_SHADE ||
            key == KEY_LIQUID_GLASS_ENABLED || key == KEY_CLEAR_FROST_ENABLED) handler.post {
            preferences?.let { p ->
                styles = SoftGlassSlot.entries.associateWith { it.read(p) }
                meiloxDiffusion = readMeiloxGlassDiffusion(p)
                meiloxTuning = readMeiloxGlassTuning(p)
                controlRadiusSettings = ControlCenterRadiusPreferences.read(p)
            }
            updateSession()
        }
    }

    private fun observe(prefs: SharedPreferences) {
        if (preferences === prefs) return
        preferences?.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        preferences = prefs
        migrateMeiloxGlassProfile(prefs)
        styles = SoftGlassSlot.entries.associateWith { it.read(prefs) }
        meiloxDiffusion = readMeiloxGlassDiffusion(prefs)
        meiloxTuning = readMeiloxGlassTuning(prefs)
        controlRadiusSettings = ControlCenterRadiusPreferences.read(prefs)
        prefs.registerOnSharedPreferenceChangeListener(preferenceListener)
    }

    fun installNotificationPanel(loader: ClassLoader, prefs: SharedPreferences) {
        if (notificationInstalled || !ModuleSafetyRuntime.allows(SafetySection.NOTIFICATIONS) ||
            !ModuleSafetyRuntime.allows(SafetySection.GLASS)) return
        runCatching {
            val stack = loader.loadClass("com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout")
            val background = loader.loadClass(NOTIFICATION_BACKGROUND)
            val constructor = stack.getDeclaredConstructor(android.content.Context::class.java, android.util.AttributeSet::class.java)
            backgrounds.installNotificationDraw(background)
            observe(prefs)
            module.hook(constructor).setExceptionMode(ExceptionMode.PROTECTIVE)
                .setId("fixed-glass:notification-stack").intercept { chain ->
                    val result = chain.proceed()
                    val root = chain.thisObject as ViewGroup
                    // The root owns its listener; detach clears frames and reattach resumes it.
                    root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                        var panel: PanelSession? = null
                        override fun onViewAttachedToWindow(v: View) {
                            val window = root.rootView as? ViewGroup ?: return
                            val liquidActive = !rendererFailed && preferences?.let(::isLiquidGlassEnabled) == true
                            panel = PanelSession(root, window, notifications = true).also {
                                notificationSessions.add(it)
                                it.setActive(liquidActive)
                            }
                        }
                        override fun onViewDetachedFromWindow(v: View) {
                            panel?.let { notificationSessions.remove(it); it.dispose() }
                            panel = null
                        }
                    })
                    result
                }
            notificationInstalled = true
            observeWallpaperDim(loader)
            handler.post { runCatching(backgrounds::prepare).onFailure {
                HookModuleLogger.log(module, Log.DEBUG, TAG, "Glass background preparation unavailable", it)
            } }
        }.onFailure { HookModuleLogger.log(module, Log.WARN, TAG, "Notification glass unavailable", it) }
    }

    fun bindVolumeDialog(view: ViewGroup, prefs: SharedPreferences) {
        if (!volumePanelUsesGlobalGlass(prefs)) return
        observe(prefs)
        val listener = object : View.OnAttachStateChangeListener {
            var panel: PanelSession? = null
            override fun onViewAttachedToWindow(v: View) {
                // Embedded volume columns share the control center's captured scene.
                if (generateSequence(v.parent as? View) { it.parent as? View }
                        .any { it.resourceNamed("secondary_container_parent") }) return
                val liquidActive = !rendererFailed && preferences?.let(::isLiquidGlassEnabled) == true
                panel = PanelSession(view, view, volumeDialog = true).also {
                    volumeSessions.add(it)
                    it.setActive(liquidActive)
                }
            }
            override fun onViewDetachedFromWindow(v: View) {
                panel?.let { volumeSessions.remove(it); it.dispose() }
                panel = null
            }
        }
        view.addOnAttachStateChangeListener(listener)
        if (view.isAttachedToWindow) listener.onViewAttachedToWindow(view)
    }

    private fun observeWallpaperDim(loader: ClassLoader) {
        // HyperOS dimming uses the wallpaper transaction for regular wallpapers and
        // ViewRootImpl for depth wallpapers. Record either without changing its animation.
        listOf(
            "android.view.ViewRootImpl" to "setWallpaperBlack",
            SurfaceControl.Transaction::class.java.name to "setWallPaperAnimProcess",
        ).forEach { (owner, name) ->
            runCatching {
                val method = loader.loadClass(owner).getDeclaredMethod(name, Float::class.javaPrimitiveType)
                module.hookDeoptimized(method).setExceptionMode(ExceptionMode.PROTECTIVE)
                    .setId("fixed-glass:wallpaper-dim-$name").intercept { chain ->
                        val dim = chain.getArg(0) as Float
                        if (dim.isFinite()) lockscreenWallpaperDim = dim.coerceIn(0f, 1f)
                        chain.proceed()
                    }
            }.onFailure {
                HookModuleLogger.log(module, Log.DEBUG, TAG, "Wallpaper dim signal unavailable: $name", it)
            }
        }
    }

    private var folderOverlay: ViewGroup? = null

    fun setFolderOverlay(view: ViewGroup?) {
        folderOverlay = view
        session?.forceReconcileNow()
    }

    fun notifyOverlayMutated() {
        session?.forceReconcileNow()
    }

    fun registerExternalGlassView(view: View, button: Boolean) {
        val surface = if (button) Surface.BUTTON else Surface.FOLDER
        pendingExternalSurfaces[view] = surface
        session?.registerExternalGlassView(view, surface)
    }

    fun currentSharedBackdrop(): ControlCenterSharedBackdrop? =
        session?.currentSharedBackdrop()

    fun onPanelVisibility(controller: Any?, prefs: SharedPreferences, visible: Boolean, animatingOut: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { onPanelVisibility(controller, prefs, visible, animatingOut) }
            return
        }
        if (!visible && session?.let { it.owner !== controller } == true) return
        val samePreferences = preferences === prefs
        if (samePreferences && expanded == visible && closing == animatingOut &&
            (!visible || session?.owner === controller)) return
        observe(prefs)
        expanded = visible
        closing = animatingOut
        if (visible && session?.owner !== controller && controller != null) {
            val root = runCatching { Xp.callMethod(controller, "getView") as? ViewGroup }.getOrNull()
            if (root?.javaClass?.name == PANEL_ROOT) {
                session?.dispose()
                session = PanelSession(controller, root)
            }
        }
        updateSession()
        session?.onPanelVisibilityChanged()
    }

    fun onPanelBlurChanged(controller: Any?) {
        if (closing) session?.takeIf { it.owner === controller }?.invalidatePanel()
    }

    private fun updateSession() {
        val liquidActive = !rendererFailed && preferences?.let(::isLiquidGlassEnabled) == true
        session?.setActive(
            liquidActive && preferences?.let(::readControlCenterLiquidGlass) == true,
        )
        notificationSessions.toList().forEach { it.setActive(liquidActive) }
        volumeSessions.toList().forEach { it.setActive(liquidActive) }
    }

    private fun onRendererFailure(error: Exception) {
        if (rendererFailed) return
        rendererFailed = true
        HookModuleLogger.log(module, Log.WARN, TAG, "Control Center liquid glass renderer unavailable", error)
        // A failure may occur during a View drawing callback.
        handler.post { updateSession() }
    }

    private class Backdrop(val crop: Rect, val bitmap: Bitmap, val generation: Int = -1) {
        val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
        }
        val scaleX = bitmap.width.toFloat() / crop.width()
        val scaleY = bitmap.height.toFloat() / crop.height()
    }

    private enum class Surface(
        val defaultRadiusDp: Float,
        val continuousCorner: Boolean = false,
    ) {
        NOTIFICATION(24f), NOTIFICATION_MEDIA(24f), SHADE_FACE(22f),
        LOCKSCREEN_FACE(Float.POSITIVE_INFINITY),
        VOLUME_TRACK(24f), VOLUME_BUTTON(Float.POSITIVE_INFINITY), SECONDARY(26f), FOLDER(22f),
        CARD(26f, true),
        MEDIA(26f, true),
        SLIDER(24f),
        TILE(Float.POSITIVE_INFINITY),
        BUTTON(Float.POSITIVE_INFINITY),
        DEVICE(22f, true),
    }

    private inner class PanelSession(val owner: Any, private val root: ViewGroup, private val notifications: Boolean = false, private val volumeDialog: Boolean = false) :
        View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener,
        ViewTreeObserver.OnGlobalLayoutListener {
        private val layers = LinkedHashMap<View, GlassSurface>()
        private val externalSurfaces = WeakHashMap<View, Surface>()
        private val visibleBounds = Rect()
        private val screen = IntArray(2)
        private val windowOrigin = IntArray(2)
        private val viewport = Rect()
        private val requestedCrop = Rect()
        private val controlPanel = !notifications && !volumeDialog
        private var panelHost: ViewGroup? = null
        private var secondaryHost: ViewGroup? = null
        private var modeController: Any? = null
        private var observer: ViewTreeObserver? = null
        private var lastDisplay = -1
        private var lastWallpaperGeneration = -1
        private var sourceChanged = true
        private val artworkTransform = Matrix()
        private val requestedTransform = Matrix()
        private val captureFrameBySource get() = locked || artwork != null
        private var active = false
        private var dirty = true
        private val keyguard = root.context.getSystemService(KeyguardManager::class.java)
        private var locked = false
        private var artwork: ImageView? = null
        private var artworkDrawable: Drawable? = null
        private var needsClear = false
        private var needsBlur = false
        private var needsMeilox = false
        private var lastCapture = Long.MIN_VALUE
        private var secondaryShowing = false
        private val closingPanel get() = controlPanel && closing && !secondaryShowing
        private val holdSecondaryFrame get() = !notifications && secondaryShowing &&
            (!needsBlur || backdrop?.crop?.contains(requestedCrop) == true) &&
            (!needsClear || sharpBackdrop?.crop?.contains(requestedCrop) == true) &&
            (!needsMeilox || (meiloxMainBackdrop?.crop?.contains(requestedCrop) == true &&
                meiloxFillBackdrop?.crop?.contains(requestedCrop) == true &&
                meiloxRawBackdrop?.crop?.contains(requestedCrop) == true)) &&
            Xp.tryCallMethod(owner, "getAppearance") == true
        private var warmingFromNotifications = false
        private var preparedFromNotifications = false
        private var switchingShade = false
        private var sharpBackdrop: Backdrop? = null
        private var backdrop: Backdrop? = null
        private var meiloxMainBackdrop: Backdrop? = null
        private var meiloxFillBackdrop: Backdrop? = null
        private var meiloxRawBackdrop: Backdrop? = null
        private var lastRotation = -1
        private var lastReconcileAt = 0L
        private var pending = false
        private var generation = 0
        private var failures = 0
        private var reportedTargets: Map<Surface, Int> = emptyMap()
        private var resourceProbeLogged = false
        private var reconcileEntryLogged = false
        private val captureFrame = Runnable { capture() }
        private val delayedVisibilityClear = Runnable {
            if (active && !expanded && !closingPanel && !secondaryShowing && !switchingShade &&
                !warmingFromNotifications
            ) clear()
        }

        /**
         * Keep a bounded live backdrop while the main panel is settled over an app. The old path
         * treated the first successful frame as permanently reusable, which made the liquid edge
         * stale whenever the content behind the panel changed. The capture still excludes the
         * SystemUI surface and is throttled to a fixed budget, so it cannot self-sample.
         */
        private fun interactiveCaptureNeeded(): Boolean =
            controlPanel && expanded && root.isShown && !closingPanel && !secondaryShowing &&
                !warmingFromNotifications && !btm.m.os4.systemuihook.newnotificationcenter.ImmersiveShadeController.auroraSwitching && !editing() &&
                Xp.tryCallMethod(owner, "getAppearance") == false

        init {
            root.addOnAttachStateChangeListener(this)
        }

        fun setActive(value: Boolean) {
            if (active == value) return
            active = value
            if (value) listen() else stop()
        }

        fun invalidatePanel() {
            if (active) root.postInvalidateOnAnimation()
        }

        fun onPanelVisibilityChanged() {
            if (!active) return
            handler.removeCallbacks(delayedVisibilityClear)
            if (closingPanel) {
                // Keep the current frame drawable through the exit, but retire pending updates.
                generation++
                pending = false
                handler.removeCallbacks(captureFrame)
            } else if (!expanded && secondaryHost?.isShown != true && folderOverlay?.isShown != true && !switchingShade && !warmingFromNotifications) {
                // Keep the last composed frame for one short grace window. HyperOS toggles the
                // panel root through INVISIBLE between the main panel and a secondary surface.
                // Clearing immediately exposes the vendor blur for one frame on the next attach.
                handler.postDelayed(delayedVisibilityClear, 220L)
            } else if (expanded && !pending && !hasReusableFrame() && !handler.hasCallbacks(captureFrame) && canCapture()) {
                handler.post(captureFrame)
            }
            invalidatePanel()
        }

        fun dispose() {
            setActive(false)
            externalSurfaces.clear()
            root.removeOnAttachStateChangeListener(this)
        }

        fun registerExternalGlassView(view: View, surface: Surface) {
            externalSurfaces[view] = surface
            forceReconcileNow()
        }

        private fun listen() {
            if (!root.isAttachedToWindow || observer != null) return
            observer = root.viewTreeObserver.also {
                it.addOnPreDrawListener(this)
                it.addOnGlobalLayoutListener(this)
            }
            dirty = true
            root.invalidate()
        }

        override fun onViewAttachedToWindow(view: View) {
            if (active) listen()
        }

        override fun onViewDetachedFromWindow(view: View) {
            stop()
        }

        fun forceReconcileNow() {
            dirty = true
            lastReconcileAt = 0L
            invalidatePanel()
        }

        fun currentSharedBackdrop(): ControlCenterSharedBackdrop? {
            val style = styles[SoftGlassSlot.CONTROL_CENTER] ?: FixedGlassStyle.CONTROL
            val frame = when (style) {
                FixedGlassStyle.CLEAR -> sharpBackdrop ?: backdrop ?: meiloxMainBackdrop
                FixedGlassStyle.MEILOX -> meiloxMainBackdrop ?: backdrop ?: sharpBackdrop
                FixedGlassStyle.CONTROL -> backdrop ?: meiloxMainBackdrop ?: sharpBackdrop
            }
            if (frame == null || frame.bitmap.isRecycled || frame.crop.isEmpty) return null
            val fillFrame = if (style == FixedGlassStyle.MEILOX) {
                meiloxFillBackdrop?.takeIf { !it.bitmap.isRecycled && it.crop == frame.crop }
            } else null
            val rawFrame = if (style == FixedGlassStyle.MEILOX) {
                meiloxRawBackdrop?.takeIf { !it.bitmap.isRecycled && it.crop == frame.crop }
            } else null
            val effectiveStyle = when {
                style == FixedGlassStyle.CLEAR && frame === sharpBackdrop -> FixedGlassStyle.CLEAR
                style == FixedGlassStyle.MEILOX && frame === meiloxMainBackdrop -> FixedGlassStyle.MEILOX
                else -> FixedGlassStyle.CONTROL
            }
            return ControlCenterSharedBackdrop(
                bitmap = frame.bitmap,
                fillBitmap = fillFrame?.bitmap,
                rawBitmap = rawFrame?.bitmap,
                crop = Rect(frame.crop),
                scaleX = frame.scaleX,
                scaleY = frame.scaleY,
                style = effectiveStyle,
                sceneBrightness = 1f,
                diffusion = meiloxDiffusion,
            )
        }

        override fun onGlobalLayout() { dirty = true }

        override fun onPreDraw(): Boolean {
            refresh()
            val interactive = interactiveCaptureNeeded()
            if (!pending && (!hasReusableFrame() || interactive) &&
                !handler.hasCallbacks(captureFrame) && canCapture()) {
                handler.post(captureFrame)
            }
            return true
        }

        private fun refresh() {
            val display = root.display
            val onLockscreen = keyguard?.isKeyguardLocked == true
            val wallpaperGeneration = if (onLockscreen) ShadeLayer.auroraGeneration() else -1
            val ambient = notifications && onLockscreen &&
                (display?.state == Display.STATE_DOZE || display?.state == Display.STATE_DOZE_SUSPEND)
            // Ambient frames still show the folded capsule. Keep its claim and cached
            // wallpaper instead of briefly returning the face to the native renderer.
            if (!active || rendererFailed || display == null || !root.isHardwareAccelerated) {
                if (hasSceneState()) clear()
                return
            }
            if (root.windowVisibility != View.VISIBLE || (!ambient && display.state != Display.STATE_ON)) {
                // While still locked, the same wallpaper can serve the first visible frame on wake.
                // Other sources belong to a specific panel opening and are retired when hidden.
                if (notifications && locked && onLockscreen && lastDisplay == display.displayId &&
                    lastRotation == display.rotation && lastWallpaperGeneration == wallpaperGeneration &&
                    (sharpBackdrop != null || backdrop != null || meiloxMainBackdrop != null)) {
                    handler.removeCallbacks(captureFrame)
                } else if (hasSceneState() && controlPanel) scheduleVisibilityClear()
                else if (hasSceneState()) clear()
                return
            }
            val windowRoot = root.rootView
            if (controlPanel && (panelHost == null || panelHost?.rootView !== windowRoot)) {
                panelHost = sequenceOf<ViewGroup>(root)
                    .plus(generateSequence(root.parent as? ViewGroup) { it.parent as? ViewGroup })
                    .firstOrNull { it.resourceNamed("control_center_container") }
                secondaryHost = panelHost?.findNamedGroup("secondary_container_parent")
            }
            val folderVisible = controlPanel && folderOverlay?.let { it.rootView === windowRoot && it.isShown } == true
            val secondaryVisible = controlPanel && secondaryHost?.isShown == true
            if (secondaryShowing != (folderVisible || secondaryVisible)) {
                dirty = true
                lastReconcileAt = 0L
            }
            secondaryShowing = folderVisible || secondaryVisible
            if (display.displayId != lastDisplay || display.rotation != lastRotation ||
                locked != onLockscreen || lastWallpaperGeneration != wallpaperGeneration) {
                clear()
                lastDisplay = display.displayId
                lastRotation = display.rotation
                lastWallpaperGeneration = wallpaperGeneration
                locked = onLockscreen
            }
            val viewportView = if (notifications && (locked || lockscreenFaces.isNotEmpty())) windowRoot
                else if (notifications) root else panelHost ?: root
            val switching = controlPanel && btm.m.os4.systemuihook.newnotificationcenter.ImmersiveShadeController.auroraSwitching
            val warm = controlPanel && !switching && btm.m.os4.systemuihook.newnotificationcenter.ImmersiveShadeController.isNotificationPanelEnabled() &&
                btm.m.os4.systemuihook.newnotificationcenter.ImmersiveShadeController.auroraProgress >= .999f && btm.m.os4.systemuihook.newnotificationcenter.ImmersiveShadeController.auroraFraction >= .999f
            if (switchingShade != switching || warmingFromNotifications != warm) {
                // A capture queued for one page must not publish pixels after ownership changes.
                generation++
                pending = false
                handler.removeCallbacks(captureFrame)
                if (warm || !switching) lastCapture = Long.MIN_VALUE
                if (warm) preparedFromNotifications = false
                switchingShade = switching
                warmingFromNotifications = warm
            }
            // The folder is a sibling of the main panel, which becomes INVISIBLE after its fade.
            val panelVisible = secondaryShowing || ((expanded || closingPanel) && root.isShown)
            if ((volumeDialog && !root.isShown) || (controlPanel && (!(panelVisible || switching || warm) || editing()))) {
                if (hasSceneState() && controlPanel && !switching && !warm && !editing()) scheduleVisibilityClear()
                else if (hasSceneState()) clear()
                return
            }
            handler.removeCallbacks(delayedVisibilityClear)
            val image = if (notifications && !locked)
                btm.m.os4.systemuihook.hypermusiccover.ShadeLayer.glassArtwork(windowRoot, expanded) else null
            if (artwork !== image || artworkDrawable !== image?.drawable) {
                // A new image within the same unlocked shade may arrive during the gesture.
                // Keep drawing the last frame until its replacement has been filtered.
                generation++
                pending = false
                failures = 0
                handler.removeCallbacks(captureFrame)
                sourceChanged = true
                artwork = image
                artworkDrawable = image?.drawable
            }
            if (image != null && image.isShown &&
                btm.m.os4.systemuihook.newnotificationcenter.ImmersiveShadeController.auroraFraction >= .999f &&
                btm.m.os4.systemuihook.newnotificationcenter.ImmersiveShadeController.auroraProgress >= .999f) {
                artworkTransform.reset()
                image.transformMatrixToGlobal(artworkTransform)
                artworkTransform.preConcat(image.imageMatrix)
                if (artworkTransform != requestedTransform) sourceChanged = true
            }
            if (dirty) {
                val nowUptime = SystemClock.uptimeMillis()
                // 控制中心下拉手势期间节流 300ms 避免每帧全树遍历；通知/锁屏展开节流 120ms 兼顾跟手与低开销
                val reconcileThrottleMs = if (notifications) 120L else 300L
                if (layers.isEmpty() || (nowUptime - lastReconcileAt) >= reconcileThrottleMs) {
                    reconcileSurfaces()
                    lastReconcileAt = nowUptime
                    dirty = false
                }
            }
            windowRoot.getLocationOnScreen(windowOrigin)
            viewportView.getLocationOnScreen(screen)
            viewport.set(screen[0], screen[1], screen[0] + viewportView.width, screen[1] + viewportView.height)
            requestedCrop.setEmpty()
            needsClear = false
            needsBlur = false
            needsMeilox = false
            // Warm the notification wallpaper while the adjacent page is showing. Geometry and
            // ownership stay registered across the swipe, even at a transient zero parent alpha.
            if (notifications && expanded && image != null) {
                requestedCrop.set(viewport)
                needsBlur = needsBlur || SHADE_SLOTS.any { styles[it] == FixedGlassStyle.CONTROL }
                needsClear = needsClear || SHADE_SLOTS.any { styles[it] == FixedGlassStyle.CLEAR }
                needsMeilox = needsMeilox || SHADE_SLOTS.any { styles[it] == FixedGlassStyle.MEILOX }
            }
            val clearBrightness = if (notifications && locked) 1f - lockscreenWallpaperDim else 1f
            val currentDiffusion = meiloxDiffusion
            layers.forEach { (view, layer) ->
                val shown = view.isShown && (!notifications || visibleThroughParents(view))
                val morphCoordinates = shown && locked && layer.resolveMediaMorphBounds(visibleBounds)
                val visible = shown && (morphCoordinates || view.getGlobalVisibleRect(visibleBounds))
                // MIUI reuses the group's child background nodes during collapse, before
                // their rows report visible bounds. Prepare them from the shared lock wallpaper.
                val groupBackground = notifications && locked && layer.isGroupLayer &&
                    view.width > 0 && view.height > 0
                if ((visible || groupBackground) && view.isAttachedToWindow && view.rootView === windowRoot) {
                    val style = styles.getValue(when {
                        volumeDialog -> SoftGlassSlot.VOLUME_PANEL
                        view is FixedGlassFace -> view.slot
                        layer.surface == Surface.LOCKSCREEN_FACE -> {
                            val faceSlot = lockscreenFaces[view] ?: SoftGlassSlot.LOCKSCREEN_SHORTCUT
                            if (faceSlot == SoftGlassSlot.LOCKSCREEN_SHORTCUT && !locked) {
                                SoftGlassSlot.NOTIFICATION_SHORTCUT
                            } else {
                                faceSlot
                            }
                        }
                        notifications && locked -> SoftGlassSlot.LOCKSCREEN_ROWS
                        notifications && layer.isHeadsUp() -> SoftGlassSlot.HEADS_UP
                        notifications -> SoftGlassSlot.NOTIFICATION_CENTER
                        view.tag == PLUS_BACKGROUND_TAG || view.tag == POWER_BACKGROUND_TAG -> SoftGlassSlot.CONTROL_CENTER_TOP_BUTTONS
                        else -> SoftGlassSlot.CONTROL_CENTER
                    })
                    val surfaceDark = if (notifications && (layer.surface == Surface.NOTIFICATION ||
                        layer.surface == Surface.NOTIFICATION_MEDIA || layer.surface == Surface.LOCKSCREEN_FACE)) {
                        (view.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                            android.content.res.Configuration.UI_MODE_NIGHT_YES
                    } else true
                    layer.updateGeometry(
                        selected = style,
                        morphCoordinates = morphCoordinates,
                        brightness = if (style == FixedGlassStyle.CLEAR || style == FixedGlassStyle.MEILOX) clearBrightness else 1f,
                        diffusionValue = currentDiffusion,
                        tuningValue = meiloxTuning,
                        darkSurface = surfaceDark,
                    )
                    // Layout bounds are window-relative; the morph already supplies screen bounds.
                    if (visible && !morphCoordinates) visibleBounds.offset(windowOrigin[0], windowOrigin[1])
                    val inViewport = visible && visibleBounds.intersect(viewport)
                    if (groupBackground || inViewport) {
                        if (layer.usesScene) {
                            if (inViewport) requestedCrop.union(visibleBounds)
                            if (groupBackground && requestedCrop.isEmpty) requestedCrop.set(viewport)
                            when (style) {
                                FixedGlassStyle.CLEAR -> needsClear = true
                                FixedGlassStyle.MEILOX -> needsMeilox = true
                                FixedGlassStyle.CONTROL -> needsBlur = true
                            }
                        }
                        val frame = when (style) {
                            FixedGlassStyle.CLEAR -> sharpBackdrop
                            FixedGlassStyle.MEILOX -> meiloxMainBackdrop
                            FixedGlassStyle.CONTROL -> backdrop
                        }
                        val fillFrame = if (style == FixedGlassStyle.MEILOX) meiloxFillBackdrop else null
                        val rawFrame = if (style == FixedGlassStyle.MEILOX) meiloxRawBackdrop else null
                        if (layer.usesScene) {
                            // 首帧抓屏未就绪时，编辑按钮、媒体卡片和大卡片先使用统一的
                            // 中性玻璃帧，并在真实场景到达后做短暂交接，避免先显示 OEM 颜色
                            // 再整体突变成液态玻璃。
                            if (frame != null && (style != FixedGlassStyle.MEILOX || (fillFrame != null && rawFrame != null))) {
                                layer.setBackdrop(frame, fillFrame, rawFrame)
                            } else if (!ambient && layer.surface in INITIAL_GLASS_HANDOFF_SURFACES) {
                                layer.setBackdrop(neutralFrame, null, null)
                            }
                        } else if (!ambient) {
                            layer.setBackdrop(neutralFrame, null, null)
                        }
                    }
                }
            }

            if (folderVisible && viewport.width() > 0 && viewport.height() > 0) {
                // 快捷中心/专注模式大面板动画会跨全屏位移，确保共享背景覆盖全视口不裁切
                requestedCrop.set(viewport)
                when (styles[SoftGlassSlot.CONTROL_CENTER] ?: FixedGlassStyle.CONTROL) {
                    FixedGlassStyle.CLEAR -> needsClear = true
                    FixedGlassStyle.MEILOX -> needsMeilox = true
                    FixedGlassStyle.CONTROL -> needsBlur = true
                }
            }
            if (warmingFromNotifications && viewport.width() > 0 && viewport.height() > 0) {
                // Prepare the incoming page from the live scene before its first visible pixel.
                requestedCrop.set(viewport)
                needsBlur = needsBlur || CONTROL_SLOTS.any { styles[it] == FixedGlassStyle.CONTROL }
                needsClear = needsClear || CONTROL_SLOTS.any { styles[it] == FixedGlassStyle.CLEAR }
                needsMeilox = needsMeilox || CONTROL_SLOTS.any { styles[it] == FixedGlassStyle.MEILOX }
            }

            if (!requestedCrop.isEmpty) {
                val padding = (36 * root.resources.displayMetrics.density).roundToInt()
                requestedCrop.inset(-padding, -padding)
                requestedCrop.intersect(viewport)
                // A static source is filtered only once and remains valid as rows move or expand.
                if (captureFrameBySource) requestedCrop.set(viewport)
            } else if (notifications && !expanded && image == null && !locked) {
                // No visible row or adjacent panel. Never carry an app frame to the next opening.
                backdrop = null
                sharpBackdrop = null
                meiloxMainBackdrop = null
                meiloxFillBackdrop = null
                meiloxRawBackdrop = null
                layers.values.forEach { it.setBackdrop(null, null, null) }
            }
        }

        private fun visibleThroughParents(view: View): Boolean {
            var v: View? = view
            while (v != null && v !== root) {
                if (v.alpha <= 0f) return false
                v = v.parent as? View
            }
            return true
        }

        private fun ViewGroup.findNamedGroup(name: String): ViewGroup? {
            val id = resources.getIdentifier(name, "id", "com.android.systemui")
            return if (id != 0) findViewById(id) else null
        }

        private fun editing(): Boolean {
            if (modeController == null) {
                val window = Xp.tryCallMethod(root, "getWindowViewController")
                modeController = Xp.tryCallMethod(Xp.tryCallMethod(window, "getMainPanelController"), "getModeController")
            }
            return (Xp.tryCallMethod(modeController, "getMode") as? Enum<*>)?.name == "EDIT"
        }

        private fun reconcileSurfaces() {
            val targets = LinkedHashMap<View, Surface>()
            val resourceProbe = ArrayList<String>(64)
            if (!reconcileEntryLogged) {
                reconcileEntryLogged = true
                HookModuleLogger.log(
                    module,
                    Log.INFO,
                    TAG,
                    "cc reconcile enter root=${root.javaClass.name} children=${root.childCount} " +
                        "control=$controlPanel notifications=$notifications volume=$volumeDialog",
                )
            }
            fun visit(view: View) {
                if (view.visibility == View.GONE && (!notifications || !locked)) return
                if (!resourceProbeLogged && resourceProbe.size < 64 && view.id != View.NO_ID && view.id > 0) {
                    val name = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
                    if (name.isNotEmpty()) resourceProbe += "${view.javaClass.name}:$name:${view.width}x${view.height}"
                }
                val surface = if (controlPanel && view.resourceNamed("blur_frame") &&
                    view.javaClass.name == "com.android.systemui.miui.volume.widget.ExpandBlurFrameLayout") {
                    Surface.SECONDARY
                } else if (!notifications && view.resourceNamed("volume_column_view") &&
                    view.javaClass.name == "com.android.systemui.miui.volume.RoundRectFrameLayout") {
                    Surface.VOLUME_TRACK
                } else if (volumeDialog) {
                    if (view.resourceNamed("bg_blur") &&
                        view.javaClass.name == "com.android.systemui.miui.volume.widget.VolumeBlurFrameLayout") {
                        Surface.VOLUME_BUTTON
                    } else null
                } else if (notifications) {
                    when {
                        view is FixedGlassFace && view.fixedGlassEnabled -> Surface.SHADE_FACE
                        view.javaClass.name == NOTIFICATION_BACKGROUND -> Surface.NOTIFICATION
                        view is ImageView && view.resourceNamed("media_bg") &&
                            generateSequence(view.parent as? View) { it.parent as? View }.any { it.javaClass.name == MEDIA_HEADER } ->
                            Surface.NOTIFICATION_MEDIA
                        else -> null
                    }
                } else when (view.javaClass.name) {
                    CARD_VIEW -> Surface.CARD
                    MEDIA_VIEW -> Surface.MEDIA
                    DEVICE_ENTRY_VIEW -> Surface.DEVICE
                    TILE_VIEW, TILE_ICON_VIEW -> {
                        // The icon carries the material but uses a SystemUI context, so
                        // the plugin's resource ID may resolve to a different name.
                        val accessor = if (view.javaClass.name == TILE_VIEW) "getBlendTarget" else "getIcon"
                        (runCatching { Xp.callMethod(view, accessor) }.getOrNull() as? ImageView)
                            ?.let { targets[it] = Surface.TILE }
                        // A build without getBlendTarget can still reach the icon owner.
                        if (view.javaClass.name == TILE_ICON_VIEW) return
                        null
                    }
                    else -> when {
                        // HyperOS 4.0.4 exposes the stock main-panel surfaces as generic
                        // View/FrameLayout subclasses.  Their stable resource IDs are the
                        // only reliable adapter boundary on this build.  Keep these checks
                        // after the class-name paths so vendor-specific implementations still
                        // get their more precise surface type.
                        view.resourceNamed("big_tile") -> Surface.CARD
                        view.resourceNamed("media_player") -> Surface.MEDIA
                        view.resourceNamed("qs_tile") -> Surface.TILE
                        view.tag == CC_FOLDER_GLASS_TAG -> Surface.FOLDER
                        (view.resourceNamed("media_panel_bg") || view.resourceNamed("brightness_panel_bg")) &&
                            (view.parent as? View)?.javaClass?.name?.startsWith("miui.systemui.controlcenter.widget.") == true ->
                            Surface.SECONDARY
                        view.tag == PLUS_BACKGROUND_TAG || view.tag == POWER_BACKGROUND_TAG -> Surface.BUTTON
                        view.resourceNamed("toggle_slider_inner") && hasSliderParent(view) -> Surface.SLIDER
                        view is TextView && view.resourceNamed("text") &&
                            generateSequence(view.parent as? View) { it.parent as? View }
                                .take(2).any { it.resourceNamed("qs_customize_button") } -> Surface.BUTTON
                        else -> null
                    }
                }
                if (surface != null) {
                    targets[view] = surface
                    return
                }
                if (notifications && locked && view.javaClass.name == NOTIFICATION_CHILDREN) {
                    val injector = Xp.tryGetObjectField(view, "mInjector")
                    val copies = Xp.tryGetObjectField(injector, "groupChildBackgroundViews") as? Map<*, *>
                    copies?.values?.forEach { if (it is View) targets[it] = Surface.NOTIFICATION }
                }
                if (view is ViewGroup) {
                    for (index in 0 until view.childCount) visit(view.getChildAt(index))
                    if (notifications && locked && (view === root || view.javaClass.name == NOTIFICATION_CHILDREN)) {
                        val transientViews = Xp.tryGetObjectField(view, "mTransientViews") as? List<*>
                        transientViews?.forEach { if (it is View) visit(it) }
                    }
                }
            }
            // HyperOS keeps the main-panel cards under control_center_container, a sibling of
            // the controller's window-view wrapper.  Traversing only the wrapper reaches the
            // adapter-owned overlay but misses every native big tile, media card and qs_tile.
            // Start at the resolved panel host and keep the wrapper traversal for vendor builds
            // that still attach their content directly to the controller view.
            val mainTraversalRoot = panelHost?.takeIf { it.rootView === root.rootView } ?: root
            visit(mainTraversalRoot)
            if (mainTraversalRoot !== root) visit(root)
            if (!resourceProbeLogged) {
                resourceProbeLogged = true
                HookModuleLogger.log(module, Log.INFO, TAG, "cc resource probe=${resourceProbe.joinToString("|")}")
            }
            // Adapter-owned glass views are not reachable through the vendor's class-name
            // traversal. Keep them in the same layer map once they are attached to this panel.
            pendingExternalSurfaces.forEach { (view, surface) ->
                if (view.isAttachedToWindow && view.rootView === root.rootView && view.visibility != View.GONE) {
                    targets[view] = surface
                }
            }
            val externalIterator = externalSurfaces.entries.iterator()
            while (externalIterator.hasNext()) {
                val (view, surface) = externalIterator.next()
                if (!view.isAttachedToWindow || view.rootView !== root.rootView || view.visibility == View.GONE) {
                    if (!view.isAttachedToWindow || view.rootView !== root.rootView) externalIterator.remove()
                } else {
                    targets[view] = surface
                }
            }
            if (notifications) {
                val window = root.rootView
                lockscreenFaces.keys.forEach { face ->
                    if (face.isAttachedToWindow && face.isShown && face.rootView === window) targets[face] = Surface.LOCKSCREEN_FACE
                }
            }
            if (!notifications && secondaryHost?.isShown == true) secondaryHost?.let(::visit)
            if (controlPanel) folderOverlay?.takeIf { it.rootView === root.rootView }?.let(::visit)
            val iterator = layers.entries.iterator()
            while (iterator.hasNext()) {
                val (view, layer) = iterator.next()
                if (view !in targets) {
                    layer.setBackdrop(null)
                    iterator.remove()
                }
            }
            val counts = targets.values.groupingBy { it }.eachCount()
            if (counts != reportedTargets) {
                reportedTargets = counts
                HookModuleLogger.log(module, Log.INFO, TAG, "Glass targets=$counts")
            }
            targets.forEach { (view, surface) ->
                if (view !in layers) {
                    layers[view] = GlassSurface(view, surface)
                }
            }
        }

        fun collectActiveBitmaps(record: (Bitmap?) -> Unit) {
            record(backdrop?.bitmap)
            record(sharpBackdrop?.bitmap)
            record(meiloxMainBackdrop?.bitmap)
            record(meiloxFillBackdrop?.bitmap)
            record(meiloxRawBackdrop?.bitmap)
            layers.values.forEach { it.collectActiveBitmaps(record) }
        }

        private fun hasSceneState() = layers.isNotEmpty() || pending || !requestedCrop.isEmpty ||
            sharpBackdrop != null || backdrop != null ||
            meiloxMainBackdrop != null || meiloxFillBackdrop != null || meiloxRawBackdrop != null

        private fun hasReusableFrame() =
            (controlPanel || (captureFrameBySource && !sourceChanged) || (warmingFromNotifications && preparedFromNotifications)) &&
            (!needsBlur || backdrop?.crop?.contains(requestedCrop) == true) &&
            (!needsClear || sharpBackdrop?.crop?.contains(requestedCrop) == true) &&
            (!needsMeilox || (meiloxMainBackdrop?.crop?.contains(requestedCrop) == true &&
                meiloxFillBackdrop?.crop?.contains(requestedCrop) == true &&
                meiloxRawBackdrop?.crop?.contains(requestedCrop) == true))

        private fun canCapture() = active && !rendererFailed && !requestedCrop.isEmpty &&
            root.display?.state == Display.STATE_ON && root.windowVisibility == View.VISIBLE &&
            !closingPanel && !holdSecondaryFrame && (!controlPanel || !btm.m.os4.systemuihook.newnotificationcenter.ImmersiveShadeController.auroraSwitching)

        private fun capture() {
            val interactive = interactiveCaptureNeeded()
            if (!canCapture() || pending || (!interactive && hasReusableFrame())) return
            val now = SystemClock.uptimeMillis()
            val baseInterval = when {
                interactive -> GlasmioNativeMaterialProfile.INTERACTIVE_CAPTURE_INTERVAL_MS
                volumeDialog -> VOLUME_FRAME_INTERVAL_MS
                else -> FRAME_INTERVAL_MS
            }
            val interval = if (lastCapture == Long.MIN_VALUE) 0L else baseInterval
            val notBefore = maxOf(suspendCaptureUntil,
                if (interval == 0L) now else lastCapture + interval)
            if (now < notBefore) {
                handler.postDelayed(captureFrame, maxOf(16L, notBefore - now))
                return
            }
            lastCapture = now
            val surfaceRoot = root.rootView as? ViewGroup ?: return
            val requestGeneration = generation
            val requestedAt = SystemClock.uptimeMillis()
            val crop = Rect(requestedCrop)
            val captureClear = needsClear
            val captureBlur = needsBlur
            val captureMeilox = needsMeilox
            val wasLocked = locked
            val wallpaperGeneration = lastWallpaperGeneration
            val retainStaticVariants = captureFrameBySource && !sourceChanged
            val image = artwork
            if (image != null) {
                requestedTransform.reset()
                image.transformMatrixToGlobal(requestedTransform)
                requestedTransform.preConcat(image.imageMatrix)
            }
            var sharp: Bitmap? = null
            var meiloxMain: Bitmap? = null
            var meiloxFill: Bitmap? = null
            var meiloxRaw: Bitmap? = null
            pending = true
            val complete: (Bitmap?) -> Unit = complete@{ bitmap ->
                if (requestGeneration != generation || !active || rendererFailed ||
                    closingPanel || (controlPanel && btm.m.os4.systemuihook.newnotificationcenter.ImmersiveShadeController.auroraSwitching) ||
                    root.display?.rotation != lastRotation || wasLocked != (keyguard?.isKeyguardLocked == true) ||
                    (wasLocked && wallpaperGeneration != ShadeLayer.auroraGeneration())) {
                    bitmap?.recycle()
                    if (sharp !== bitmap) sharp?.recycle()
                    if (meiloxRaw !== bitmap && meiloxRaw !== sharp) meiloxRaw?.recycle()
                    if (meiloxMain !== bitmap && meiloxMain !== sharp && meiloxMain !== meiloxRaw) meiloxMain?.recycle()
                    if (meiloxFill !== bitmap && meiloxFill !== sharp && meiloxFill !== meiloxRaw && meiloxFill !== meiloxMain) meiloxFill?.recycle()
                    if (requestGeneration == generation) pending = false
                    return@complete
                }
                pending = false
                if (bitmap != null) {
                    failures = 0
                    sourceChanged = false
                    // 记录替换前的旧抓屏位图，在确认无人引用后延迟主动回收 Native/HardwareBuffer 显存
                    val previousBitmaps = listOf(
                        backdrop?.bitmap,
                        sharpBackdrop?.bitmap,
                        meiloxMainBackdrop?.bitmap,
                        meiloxFillBackdrop?.bitmap,
                        meiloxRawBackdrop?.bitmap,
                    )
                    // A different set of surfaces can become visible on the same static image.
                    // Keep the already filtered variant when that image and its crop still match.
                    val blurred = if (captureBlur) Backdrop(crop, bitmap, requestGeneration) else null
                    val clear = sharp?.let { Backdrop(crop, it, requestGeneration) }
                    val mMain = meiloxMain?.let { Backdrop(crop, it, requestGeneration) }
                    val mFill = meiloxFill?.let { Backdrop(crop, it, requestGeneration) }
                    val mRaw = meiloxRaw?.let { Backdrop(crop, it, requestGeneration) }
                    backdrop = blurred ?: backdrop?.takeIf { retainStaticVariants && it.crop == crop }
                    sharpBackdrop = clear ?: sharpBackdrop?.takeIf { retainStaticVariants && it.crop == crop }
                    meiloxMainBackdrop = mMain ?: meiloxMainBackdrop?.takeIf { retainStaticVariants && it.crop == crop }
                    meiloxFillBackdrop = mFill ?: meiloxFillBackdrop?.takeIf { retainStaticVariants && it.crop == crop }
                    meiloxRawBackdrop = mRaw ?: meiloxRawBackdrop?.takeIf { retainStaticVariants && it.crop == crop }
                    preparedFromNotifications = warmingFromNotifications
                    scheduleBitmapRecycle(previousBitmaps)
                    root.invalidate()
                } else {
                    failures = (failures + 1).coerceAtMost(5)
                    // Keep the last matching crop until a replacement is ready.
                }
                val stillInteractive = interactiveCaptureNeeded()
                if (!canCapture() || (!stillInteractive && hasReusableFrame())) return@complete
                val interval = when {
                    failures != 0 -> 100L shl failures
                    stillInteractive -> GlasmioNativeMaterialProfile.INTERACTIVE_CAPTURE_INTERVAL_MS
                    else -> baseInterval
                }
                handler.postDelayed(captureFrame, (interval - (SystemClock.uptimeMillis() - requestedAt)).coerceAtLeast(1))
            }
            val density = root.resources.displayMetrics.density
            val radius = GlasmioNativeMaterialProfile.CONTROL_BACKDROP_BLUR_DP * density
            // 1:1 对齐 MeiloX/Glasmio RegularMedium（主折射 5dp + 8/5x 柔和弥散层 8dp + 原始 0.5x 清透层）
            val meiloxMainRadius = GlasmioNativeMaterialProfile.REGULAR_MAIN_BLUR_DP * density
            val meiloxFillRadius = GlasmioNativeMaterialProfile.REGULAR_FILL_BLUR_DP * density
            val filter = UnaryOperator<Bitmap?> { bitmap ->
                if (captureClear) sharp = bitmap
                if (captureMeilox && bitmap != null) {
                    meiloxRaw = bitmap
                    val scaleRatio = bitmap.width.toFloat() / crop.width().coerceAtLeast(1)
                    meiloxMain = ControlCenterBackdropFilter.blur(bitmap, meiloxMainRadius * scaleRatio)
                    meiloxFill = ControlCenterBackdropFilter.blur(bitmap, meiloxFillRadius * scaleRatio)
                }
                if (captureBlur && bitmap != null) {
                    ControlCenterBackdropFilter.blur(bitmap, radius * bitmap.width / crop.width())
                } else if (captureMeilox && !captureClear && meiloxMain != null) {
                    meiloxMain
                } else bitmap
            }
            when {
                wasLocked -> AuroraBackdropCapture.requestWallpaper(surfaceRoot, crop, filter, complete)
                image != null -> AuroraBackdropCapture.requestArtwork(image, crop, filter, complete)
                else -> AuroraBackdropCapture.request(surfaceRoot, crop, if (captureClear) 1f else .5f, filter, complete)
            }
        }

        private fun stop() {
            observer?.takeIf { it.isAlive }?.let {
                it.removeOnPreDrawListener(this)
                it.removeOnGlobalLayoutListener(this)
            }
            observer = null
            clear()
        }

        private fun clear() {
            handler.removeCallbacks(delayedVisibilityClear)
            val previousBitmaps = listOf(
                backdrop?.bitmap,
                sharpBackdrop?.bitmap,
                meiloxMainBackdrop?.bitmap,
                meiloxFillBackdrop?.bitmap,
                meiloxRawBackdrop?.bitmap,
            )
            artwork = null
            artworkDrawable = null
            sourceChanged = true
            handler.removeCallbacks(captureFrame)
            generation++
            pending = false
            failures = 0
            reportedTargets = emptyMap()
            lastCapture = Long.MIN_VALUE
            warmingFromNotifications = false
            preparedFromNotifications = false
            switchingShade = false
            backdrop = null
            sharpBackdrop = null
            meiloxMainBackdrop = null
            meiloxFillBackdrop = null
            meiloxRawBackdrop = null
            requestedCrop.setEmpty()
            layers.values.forEach { it.setBackdrop(null, null, null) }
            layers.clear()
            lastReconcileAt = 0L
            dirty = true
            scheduleBitmapRecycle(previousBitmaps)
        }

        private fun scheduleVisibilityClear() {
            handler.removeCallbacks(delayedVisibilityClear)
            handler.postDelayed(delayedVisibilityClear, 220L)
        }
    }

    /** Preserve the vendor's latest label state when switching back to its material. */
    private class GlassLabel(val view: TextView, color: Int) {
        private val light = ColorStateList.valueOf(color)
        private val dark = ColorStateList.valueOf(Color.rgb(37, 40, 48))
        private var applied: ColorStateList? = null
        private var stock: ColorStateList? = null

        fun update(visible: Boolean, selected: Boolean = false) {
            val current = view.textColors
            if (visible) {
                if (current !== applied) stock = current
                applied = if (selected) dark else light
                if (current !== applied) view.setTextColor(applied)
            } else {
                if (current === applied) stock?.let(view::setTextColor)
                applied = null
                stock = null
            }
        }
    }

    private inner class GlassSurface(private val view: View, val surface: Surface) {
        private val replaceImage = surface == Surface.NOTIFICATION_MEDIA || surface == Surface.LOCKSCREEN_FACE ||
            view.tag == PLUS_BACKGROUND_TAG || view.tag == POWER_BACKGROUND_TAG
        private val render: (Canvas) -> Boolean = ::draw
        private val stateOwner = when (surface) {
            Surface.CARD -> view
            Surface.TILE -> view.parent as? View
            else -> null
        }
        private var cachedStateField: java.lang.reflect.Field? = null
        private var cachedStateFieldResolved = false
        private var cachedStateCodeField: java.lang.reflect.Field? = null
        private var cachedSpecField: java.lang.reflect.Field? = null
        private var cachedStateClass: Class<*>? = null
        private var cachedOutlineWidth = -1
        private var cachedOutlineHeight = -1
        private var cachedRounded = false
        private var cachedOutlineRadius = 0f

        private fun readTileState(): Pair<Int?, String?> {
            val ownerObj = stateOwner ?: return null to null
            if (!cachedStateFieldResolved) {
                cachedStateField = findFieldCached(ownerObj.javaClass, "state")
                cachedStateFieldResolved = true
            }
            val stateObj = runCatching { cachedStateField?.get(ownerObj) }.getOrNull() ?: return null to null
            val cls = stateObj.javaClass
            if (cachedStateClass !== cls) {
                cachedStateClass = cls
                cachedStateCodeField = findFieldCached(cls, "state")
                cachedSpecField = findFieldCached(cls, "spec")
            }
            val code = runCatching { cachedStateCodeField?.get(stateObj) as? Int }.getOrNull()
            val spec = runCatching { cachedSpecField?.get(stateObj) as? String }.getOrNull()
            return code to spec
        }
        private val labels = if (surface == Surface.CARD) runCatching {
            val binding = Xp.callMethod(view, "getBinding")
            listOf("title" to Color.WHITE, "status" to Color.rgb(224, 226, 234)).mapNotNull { (field, color) ->
                (Xp.tryGetObjectField(binding, field) as? TextView)?.let { GlassLabel(it, color) }
            }
        }.getOrDefault(emptyList()) else emptyList()
        private val foreground: ((Canvas) -> Unit)? = if (surface == Surface.TILE) ::drawTileGlyph else null
        private val cardGlyph = if (surface == Surface.CARD) runCatching {
            (Xp.callMethod(view, "getIcon") as? ViewGroup)?.getChildAt(0) as? ImageView
        }.getOrNull() else null
        private var appliedGlyphTint: BlendModeColorFilter? = null
        private var stockGlyphTint: android.graphics.ColorFilter? = null
        private val glyphPaint = Paint()
        private var accentColor = ccTileAccent(null)
        private var onTint = BlendModeColorFilter(accentColor, BlendMode.SRC_IN)
        private var currentTint: BlendModeColorFilter? = null
        private val offTint = BlendModeColorFilter(Color.WHITE, BlendMode.SRC_IN)
        private val unavailableTint = BlendModeColorFilter(0x80FFFFFF.toInt(), BlendMode.SRC_IN)
        private var solidSelection = 0f
        val usesScene get() = solidSelection == 0f
        private var levelTop = NO_LEVEL
        private val levelView = if (surface == Surface.SLIDER) sliderPart(view, "progress") else null
        private val sliderInput = if (surface == Surface.SLIDER)
            sliderPart(view, "slider") as? android.widget.SeekBar else null
        private val nativeTrackFaces = when (surface) {
            Surface.SLIDER -> listOfNotNull(sliderPart(view, "progress_bg"), sliderPart(view, "bionics_progress_bg"))
            Surface.VOLUME_TRACK -> (view.parent as? ViewGroup)?.let { column ->
                (0 until column.childCount).map(column::getChildAt).filter {
                    it.resourceNamed("volume_column_slider_bg_glass") || it.resourceNamed("volume_column_slider_bg_blend")
                } + column
            }.orEmpty()
            Surface.VOLUME_BUTTON -> (view as? ViewGroup)?.let { button ->
                // 压掉叠在 bg_blur 正上方的 mStandardView (id/miui_standard_btn) 原生磨砂/材质层，
                // 让下层 bg_blur 绘制的液态玻璃圆底与上层 icon 完整透出。
                (0 until button.childCount).map(button::getChildAt).filter {
                    it.resourceNamed("miui_standard_btn")
                }
            }.orEmpty()
            else -> emptyList()
        }
        private val levelScreen = IntArray(2)
        private val levelOutline = Outline()
        private val levelRect = Rect()
        private val volumeClips = if (surface == Surface.VOLUME_TRACK) {
            val column = view.parent as? ViewGroup
            val seekBar = column?.let { parent ->
                (0 until parent.childCount).asSequence().map(parent::getChildAt)
                    .firstOrNull { it.resourceNamed("volume_column_slider") }
            }
            listOfNotNull(view, seekBar).map(::VolumeTrackClip)
        } else emptyList()
        private var levelClaimed = false
        private val matrix = Matrix()
        private val points = FloatArray(6)
        private val screen = IntArray(2)
        private val outline = Outline()
        private val outlineRect = Rect()
        private val shape = RectF()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var radius = 0f
        private var density = 1f
        private val affine = FloatArray(6)
        private var texture: Backdrop? = null
        private var fillTexture: Backdrop? = null
        private var rawTexture: Backdrop? = null
        private var outgoing: Backdrop? = null
        private var handoffStart = 0L
        private var shader: RuntimeShader? = null
        private var uniformsDirty = true

        private val mediaHeader = if (surface == Surface.NOTIFICATION_MEDIA) {
            generateSequence(view.parent as? View) { it.parent as? View }.firstOrNull(MediaCardMorphState::isMediaHeader)
        } else null
        private val rowOwner = if (surface == Surface.NOTIFICATION) generateSequence(view.parent as? View) { it.parent as? View }
            .firstOrNull { it.javaClass.name.endsWith("ExpandableNotificationRow") } else null
        val isGroupLayer = surface == Surface.NOTIFICATION &&
            generateSequence(view.parent as? View) { it.parent as? View }.any { it.javaClass.name == NOTIFICATION_CHILDREN }
        fun isHeadsUp() = rowOwner != null && Xp.tryCallMethod(rowOwner, "isHeadsUpState") == true
        private var style = FixedGlassStyle.CONTROL
        private var sceneBrightness = 1f
        private var diffusion = DEFAULT_MEILOX_GLASS_DIFFUSION
        private var tuning = MeiloxGlassTuning()
        private var darkSurface = true
        private var continuous = surface.continuousCorner
        fun resolveMediaMorphBounds(bounds: Rect): Boolean {
            val header = mediaHeader ?: return false
            if (!MediaCardMorphState.mapGlassToScreen(header, view, matrix)) return false
            contentBounds.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
            matrix.mapRect(contentBounds)
            contentBounds.roundOut(bounds)
            return true
        }

        fun updateGeometry(
            selected: FixedGlassStyle,
            morphCoordinates: Boolean,
            brightness: Float,
            diffusionValue: Float = DEFAULT_MEILOX_GLASS_DIFFUSION,
            tuningValue: MeiloxGlassTuning = MeiloxGlassTuning(),
            darkSurface: Boolean = true,
        ) {
            if (style != selected || sceneBrightness != brightness ||
                diffusion != diffusionValue || tuning != tuningValue || this.darkSurface != darkSurface
            ) {
                style = selected
                sceneBrightness = brightness
                diffusion = diffusionValue
                tuning = tuningValue
                this.darkSurface = darkSurface
                uniformsDirty = true
                view.invalidate()
            }
            if (!morphCoordinates) {
                matrix.reset()
                view.transformMatrixToGlobal(matrix)
                view.getLocationOnScreen(screen)
            }
            points[0] = 0f
            points[1] = 0f
            points[2] = 1f
            points[3] = 0f
            points[4] = 0f
            points[5] = 1f
            matrix.mapPoints(points)

            val width = view.width
            val height = view.height
            val updatedLevelTop = measureLevelTop()
            if (updatedLevelTop != levelTop) {
                levelTop = updatedLevelTop
                uniformsDirty = true
                syncLevel()
                if (texture != null) view.invalidate()
            }
            val density = view.resources.displayMetrics.density
            val rounded: Boolean
            if (surface == Surface.NOTIFICATION) {
                // NotificationBackgroundView 展开/折叠通过 mActualHeight 驱动而非 view.height，
                // 且 MIUI outlineProvider.getOutline() 会修改 RenderNode.setPosition 并可能在折叠态返回极小高度将圆角截断成直角；
                // 通知背景绘制边界由 drawNotification(bounds) 实时提供，此处跳过 outline 缓存直接读取通知圆角资源。
                rounded = false
            } else {
                // Surface.FOLDER（快捷中心 / 专注模式 / 二级液态水滴弹层）会在固定宽高内每帧通过 Outline 动态形变，
                // 必须逐帧读取实时 Outline 让液态玻璃与水滴轮廓丝滑贴合。
                if (surface == Surface.FOLDER || width != cachedOutlineWidth || height != cachedOutlineHeight) {
                    cachedOutlineWidth = width
                    cachedOutlineHeight = height
                    outline.setEmpty()
                    runCatching { view.outlineProvider?.getOutline(view, outline) }
                    cachedRounded = surface != Surface.VOLUME_TRACK && surface != Surface.VOLUME_BUTTON &&
                        outline.getRect(outlineRect) && !outlineRect.isEmpty && outline.radius > 0f
                    cachedOutlineRadius = outline.radius
                }
                rounded = cachedRounded
            }
            var left = (if (rounded) outlineRect.left else 0).toFloat()
            var top = (if (rounded) outlineRect.top else 0).toFloat()
            var right = (if (rounded) outlineRect.right else width).toFloat()
            var bottom = (if (rounded) outlineRect.bottom else height).toFloat()
            val halfShortSide = glassTrackRadius(right - left, bottom - top)
            val (stateCode, spec) = readTileState()
            val dnd = surface == Surface.CARD && view.width > view.height && spec in DND_SPECS
            val nextContinuous = surface.continuousCorner && !dnd
            if (continuous != nextContinuous) { continuous = nextContinuous; uniformsDirty = true; view.invalidate() }
            val radius = if (surface == Surface.TILE) {
                val cx = (left + right) * 0.5f
                val cy = (top + bottom) * 0.5f
                left = cx - halfShortSide
                right = cx + halfShortSide
                top = cy - halfShortSide
                bottom = cy + halfShortSide
                halfShortSide
            } else if (surface == Surface.SLIDER || surface == Surface.VOLUME_TRACK || surface == Surface.VOLUME_BUTTON || dnd) {
                halfShortSide
            } else if (surface == Surface.NOTIFICATION) {
                // 保留完整通知目标圆角（含用户自定义圆角偏移），在 drawShape 中按当帧真实 bounds 动态限幅
                resolveNotificationRadiusPx(view, density)
            } else if (surface == Surface.CARD || surface == Surface.MEDIA) {
                val shortSide = minOf(right - left, bottom - top)
                // The 419 px reference card has a 97 px continuous corner. Scale from the
                // short side so 4x2 / 2x4 wide cards keep the same corner radius as 2x2 cards.
                val defaultContinuous = minOf(shortSide * 0.232f, halfShortSide)
                val mediaOffsetDp = if (surface == Surface.MEDIA && controlRadiusSettings.enabled) {
                    controlRadiusSettings.mediaCard
                } else 0
                val targetRadius = if (surface == Surface.MEDIA && mediaOffsetDp != 0) {
                    val nativeRadius = if (rounded) cachedOutlineRadius else (view.background as? GradientDrawable)?.cornerRadius
                    (nativeRadius?.takeIf { it >= 0f } ?: (defaultContinuous + mediaOffsetDp * density)).coerceIn(0f, halfShortSide)
                } else {
                    defaultContinuous
                }
                // The panel animator already interpolates the media bounds. The previous
                // halfShortSide-to-target formula forced a pill radius at progress 0, so the
                // first frame changed the corner before the card started moving. Let the
                // measured card radius follow the same bounds interpolation instead.
                targetRadius
            } else {
                val nativeRadius = if (rounded) cachedOutlineRadius else (view.background as? GradientDrawable)?.cornerRadius
                (nativeRadius?.takeIf { it > 0f } ?: surface.defaultRadiusDp * density).coerceIn(0f, halfShortSide)
            }

            // Transform the local axes through parent scale/rotation, and use the
            // actual on-screen origin to include the window offset.
            points[2] -= points[0]
            points[3] -= points[1]
            points[4] -= points[0]
            points[5] -= points[1]
            if (!morphCoordinates) {
                points[0] = screen[0].toFloat()
                points[1] = screen[1].toFloat()
            }
            if (stateCode == 2) {
                val accent = ccTileAccent(spec)
                if (accent != accentColor) {
                    accentColor = accent
                    onTint = BlendModeColorFilter(accent, BlendMode.SRC_IN)
                }
            }
            // Focus has its own active disk inside a glass capsule.
            val solidSelection = if (stateCode == 2 &&
                (surface == Surface.TILE || (surface == Surface.CARD && spec !in DND_SPECS))) 1f else 0f
            val tint = when (stateCode) { 2 -> onTint; 0 -> unavailableTint; else -> offTint }
            currentTint = tint
            if (foreground != null && glyphPaint.colorFilter !== tint) {
                glyphPaint.colorFilter = tint
                view.invalidate()
            }
            syncCardForeground(texture != null && !rendererFailed, solidSelection != 0f, tint)
            val pointsChanged =
                kotlin.math.abs(points[0] - affine[0]) > 0.5f ||
                kotlin.math.abs(points[1] - affine[1]) > 0.5f ||
                kotlin.math.abs(points[2] - affine[2]) > 0.002f ||
                kotlin.math.abs(points[3] - affine[3]) > 0.002f ||
                kotlin.math.abs(points[4] - affine[4]) > 0.002f ||
                kotlin.math.abs(points[5] - affine[5]) > 0.002f
            val geometryChanged = left != shape.left || top != shape.top ||
                right != shape.right || bottom != shape.bottom || radius != this.radius ||
                density != this.density || solidSelection != this.solidSelection || pointsChanged
            if (!geometryChanged) return
            points.copyInto(affine)
            shape.set(left, top, right, bottom)
            this.radius = radius
            this.density = density
            this.solidSelection = solidSelection
            uniformsDirty = true
            if (texture != null) view.invalidate()
        }

        private fun syncCardForeground(visible: Boolean, selected: Boolean, tint: BlendModeColorFilter) {
            labels.forEach { it.update(visible, selected) }
            val icon = cardGlyph ?: return
            val current = icon.colorFilter
            if (visible) {
                if (current !== appliedGlyphTint) stockGlyphTint = current
                if (current !== tint) icon.colorFilter = tint
                appliedGlyphTint = tint
            } else {
                if (current === appliedGlyphTint && current != null) icon.colorFilter = stockGlyphTint
                appliedGlyphTint = null
                stockGlyphTint = null
            }
        }

        private fun measureLevelTop(): Float {
            val level = levelView ?: return NO_LEVEL
            fun currentInputTop(): Float {
                val input = sliderInput ?: return NO_LEVEL
                val range = input.max - input.min
                return if (range > 0) view.height * (1f - (input.progress - input.min).toFloat() / range) else NO_LEVEL
            }
            if (!level.isShown || level.height <= 0 || level.alpha <= 0f) return currentInputTop()
            levelOutline.setEmpty()
            runCatching { level.outlineProvider?.getOutline(level, levelOutline) }
            if (!levelOutline.getRect(levelRect) || levelRect.height() <= 0) return currentInputTop()
            level.getLocationOnScreen(levelScreen)
            val scaleY = (points[5] - points[1]).coerceAtLeast(0.25f)
            return (levelScreen[1] - screen[1]) / scaleY + levelRect.top
        }

        private fun syncLevel() {
            val level = levelView ?: return
            val useGlass = texture != null && !rendererFailed && levelTop != NO_LEVEL
            if (useGlass == levelClaimed) return
            if (useGlass) {
                try {
                    backgrounds.claim(level, false) { true }
                    levelClaimed = true
                } catch (error: Exception) {
                    onRendererFailure(error)
                }
            } else {
                backgrounds.release(level)
                levelClaimed = false
            }
        }

        fun collectActiveBitmaps(record: (Bitmap?) -> Unit) {
            record(texture?.bitmap)
            record(fillTexture?.bitmap)
            record(rawTexture?.bitmap)
            record(outgoing?.bitmap)
        }

        fun setBackdrop(value: Backdrop?, fill: Backdrop? = null, raw: Backdrop? = null) {
            if (texture === value && fillTexture === fill && rawTexture === raw) return
            val previous = texture
            if (value == null) outgoing = null
            else if (previous != null && previous.generation != value.generation &&
                (surface in SHADE_SURFACES || surface in INITIAL_GLASS_HANDOFF_SURFACES)) {
                outgoing = previous
                handoffStart = SystemClock.uptimeMillis()
            }
            texture = value
            fillTexture = fill
            rawTexture = raw
            uniformsDirty = true
            if (value == null) {
                volumeClips.forEach { it.release() }
                nativeTrackFaces.forEach(backgrounds::release)
                backgrounds.release(view)
                syncCardForeground(false, false, offTint)
                syncLevel()
                paint.shader = null
                shader = null
            } else if (!shape.isEmpty && !rendererFailed) {
                try {
                    backgrounds.claim(view, replaceImage, foreground, if (surface == Surface.NOTIFICATION) ::drawNotification else null, render)
                    volumeClips.forEach { it.apply() }
                    nativeTrackFaces.forEach { backgrounds.claim(it, false) { true } }
                    syncCardForeground(true, !usesScene, currentTint ?: offTint)
                    syncLevel()
                    view.invalidate()
                } catch (error: Exception) {
                    onRendererFailure(error)
                }
            }
        }

        private fun drawTileGlyph(canvas: Canvas) {
            val image = view as ImageView
            val imageContent = image.drawable ?: return
            // QSTileItemIconView puts the actual icon last, after zero, one or two
            // stock material drawables. The OEM still owns its bounds and animation.
            val glyph = if (imageContent is LayerDrawable && imageContent.numberOfLayers > 0) {
                imageContent.getDrawable(imageContent.numberOfLayers - 1)
            } else imageContent
            val saved = canvas.save()
            try {
                canvas.translate(image.paddingLeft.toFloat(), image.paddingTop.toFloat())
                canvas.concat(image.imageMatrix)
                val b = glyph.bounds
                canvas.saveLayer(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), glyphPaint)
                glyph.draw(canvas)
            } finally {
                canvas.restoreToCount(saved)
            }
        }

        private val contentBounds = RectF()
        private fun drawNotification(canvas: Canvas, bounds: Rect, alpha: Int): Boolean {
            contentBounds.set(bounds)
            if (contentBounds.isEmpty || alpha == 0) return true
            return drawShape(canvas, contentBounds, alpha)
        }

        private fun draw(canvas: Canvas) = drawShape(canvas, shape, 255)

        private fun drawShape(canvas: Canvas, bounds: RectF, alpha: Int): Boolean {
            val backdrop = texture ?: return false
            if (shape.isEmpty || rendererFailed) return false
            return try {
                val effect = shader ?: RuntimeShader(CONTROL_CENTER_GLASS_OPTICS).also { shader = it }
                if (outgoing != null) {
                    val mix = ((SystemClock.uptimeMillis() - handoffStart) / 120f).coerceIn(0f, 1f)
                    effect.setFloatUniform("sceneMix", mix)
                    if (mix < 1f) view.postInvalidateOnAnimation()
                    else { outgoing = null; uniformsDirty = true }
                }
                if (uniformsDirty || surface == Surface.NOTIFICATION) {
                    val old = outgoing ?: backdrop
                    val fill = fillTexture ?: backdrop
                    val raw = rawTexture ?: backdrop
                    effect.setInputShader("scene", backdrop.shader)
                    effect.setInputShader("fillScene", fill.shader)
                    effect.setInputShader("rawScene", raw.shader)
                    effect.setInputShader("outgoing", old.shader)
                    if (outgoing == null) effect.setFloatUniform("sceneMix", 1f)
                    effect.setFloatUniform("oldOffset", (backdrop.crop.left - old.crop.left).toFloat(),
                        (backdrop.crop.top - old.crop.top).toFloat())
                    effect.setFloatUniform("oldScale", old.scaleX, old.scaleY)
                    effect.setFloatUniform("origin", affine[0] - backdrop.crop.left, affine[1] - backdrop.crop.top)
                    effect.setFloatUniform("axes", affine[2], affine[3], affine[4], affine[5])
                    effect.setFloatUniform("frameSize", backdrop.crop.width().toFloat(), backdrop.crop.height().toFloat())
                    effect.setFloatUniform("frameScale", backdrop.scaleX, backdrop.scaleY)
                    effect.setFloatUniform("shape", bounds.left, bounds.top, bounds.width(), bounds.height())
                    effect.setFloatUniform("glassMode", GlasmioNativeMaterialProfile.shaderMode(style))
                    effect.setFloatUniform("meiloxDiffusion", diffusion)
                    effect.setFloatUniform("meiloxIsDark", if (darkSurface) 1f else 0f)
                effect.setFloatUniform("meiloxRefractionScale", when (surface) {
                    Surface.BUTTON -> 0.72f
                    Surface.MEDIA, Surface.NOTIFICATION_MEDIA -> 0.80f
                    Surface.NOTIFICATION -> 0.86f
                    else -> 0.84f
                } * tuning.refractionScale)
                effect.setFloatUniform("meiloxBorderOpacity", when (surface) {
                    Surface.BUTTON -> 1.12f
                    Surface.MEDIA, Surface.NOTIFICATION_MEDIA -> 1.04f
                    else -> 0.92f
                } * tuning.borderOpacity)
                effect.setFloatUniform("meiloxBottomShade", if (surface == Surface.BUTTON || surface == Surface.CARD ||
                    surface == Surface.MEDIA || surface == Surface.FOLDER) tuning.bottomShade else 0f)
                    effect.setFloatUniform("sceneBrightness", sceneBrightness)
                    effect.setFloatUniform("radius", minOf(radius, glassTrackRadius(bounds.width(), bounds.height())))
                    effect.setFloatUniform("density", density)
                    effect.setFloatUniform("solidSelection", solidSelection)
                    effect.setFloatUniform("continuousCorner", if (continuous) 1f else 0f)
                    effect.setFloatUniform("levelTop", levelTop)
                    paint.shader = effect
                    uniformsDirty = false
                }
                paint.alpha = alpha
                canvas.drawRect(bounds, paint)
                true
            } catch (error: Exception) {
                onRendererFailure(error)
                syncLevel()
                false
            }
        }
    }

    private var notificationBgRadiusResId: Int = -1

    private fun resolveNotificationRadiusPx(view: View, density: Float): Float {
        if (notificationBgRadiusResId == -1) {
            notificationBgRadiusResId = runCatching {
                view.resources.getIdentifier("notification_item_bg_radius", "dimen", "com.android.systemui")
            }.getOrDefault(0)
        }
        if (notificationBgRadiusResId != 0) {
            val dim = runCatching { view.resources.getDimension(notificationBgRadiusResId) }.getOrDefault(0f)
            if (dim > 0f) return dim
        }
        return Surface.NOTIFICATION.defaultRadiusDp * density
    }

    private val fieldCache = java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Field>()

    private fun findFieldCached(clazz: Class<*>, name: String): java.lang.reflect.Field? {
        val key = "${clazz.name}#$name"
        fieldCache[key]?.let { return it }
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            val f = runCatching { cur.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                fieldCache[key] = f
                return f
            }
            cur = cur.superclass
        }
        return null
    }

    // Resource IDs are only unique inside a package.  SystemUI and miui.systemui.plugin reuse
    // the same integer range, so an int-only cache can turn `qs_tile` into an unrelated SystemUI
    // name and silently drop every native tile surface.
    private val resourceEntryNameCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun View.resourceNamed(name: String): Boolean {
        val viewId = id
        if (viewId == View.NO_ID || viewId <= 0) return false
        val packageName = runCatching { resources.getResourcePackageName(viewId) }.getOrDefault("")
        // Include the Resources instance as well.  A plugin view can resolve through a
        // SystemUI resource table on this ROM, in which case the package name is empty or
        // misleading even though the integer ID is still shared with another table.
        val cacheKey = "${System.identityHashCode(resources)}:$packageName#$viewId"
        val cached = resourceEntryNameCache[cacheKey]
            ?: runCatching { resources.getResourceEntryName(viewId) }.getOrDefault("")
                .also { resourceEntryNameCache[cacheKey] = it }
        return cached == name
    }

    private fun hasSliderParent(view: View): Boolean =
        generateSequence(view.parent as? View) { it.parent as? View }
            .any { it.javaClass.name == SLIDER_VIEW }

    private fun sliderPart(view: View, name: String): View? {
        val holder = generateSequence(view.parent as? View) { it.parent as? View }
            .firstOrNull { it.javaClass.name == SLIDER_VIEW } ?: return null
        return runCatching {
            val packageName = view.resources.getResourcePackageName(view.id)
            val id = view.resources.getIdentifier(name, "id", packageName)
            if (id == 0) null else holder.findViewById<View>(id)
        }.getOrNull()
    }

    private class VolumeTrackClip(private val view: View) {
        private var previous: ViewOutlineProvider? = null
        private var wasClipped = false

        fun apply() {
            if (view.outlineProvider === volumeTrackOutline) return
            previous = view.outlineProvider
            wasClipped = view.clipToOutline
            view.outlineProvider = volumeTrackOutline
            view.clipToOutline = true
        }

        fun release() {
            if (view.outlineProvider !== volumeTrackOutline) return
            view.outlineProvider = previous
            view.clipToOutline = wasClipped
            previous = null
        }
    }

    private companion object {
        // Clip the vendor's animated progress child at the same capsule as the shader.
        private val volumeTrackOutline = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height,
                    glassTrackRadius(view.width.toFloat(), view.height.toFloat()))
            }
        }
        val SHADE_SURFACES = setOf(Surface.SHADE_FACE, Surface.NOTIFICATION, Surface.NOTIFICATION_MEDIA, Surface.LOCKSCREEN_FACE)
        val INITIAL_GLASS_HANDOFF_SURFACES = setOf(Surface.BUTTON, Surface.MEDIA, Surface.CARD)
        private val CONTROL_SLOTS = arrayOf(SoftGlassSlot.CONTROL_CENTER, SoftGlassSlot.CONTROL_CENTER_TOP_BUTTONS)
        val SHADE_SLOTS = arrayOf(SoftGlassSlot.NOTIFICATION_CENTER, SoftGlassSlot.CLEAR_BUTTON, SoftGlassSlot.NOTIFICATION_SHORTCUT)
        val DND_SPECS = setOf("quietmode", "dnd", "zen")
        const val MEDIA_HEADER = "com.android.systemui.statusbar.notification.mediacontrol.MiuiMediaHeaderView"
        const val NOTIFICATION_CHILDREN = "com.android.systemui.statusbar.notification.stack.NotificationChildrenContainer"
        const val NOTIFICATION_BACKGROUND = "com.android.systemui.statusbar.notification.row.NotificationBackgroundView"
        const val NO_LEVEL = 100000f
        const val TAG = "ControlCenterLiquidGlass"
        const val PANEL_ROOT = "miui.systemui.controlcenter.windowview.ControlCenterWindowViewImpl"
        const val CARD_VIEW = "miui.systemui.controlcenter.qs.tileview.QSCardItemView"
        const val TILE_VIEW = "miui.systemui.controlcenter.qs.tileview.QSTileItemView"
        const val TILE_ICON_VIEW = "miui.systemui.controlcenter.qs.tileview.QSTileItemIconView"
        const val MEDIA_VIEW = "miui.systemui.controlcenter.panel.main.media.MediaPlayerPanel"
        const val SLIDER_VIEW = "miui.systemui.controlcenter.widget.ToggleSliderView"
        const val DEVICE_ENTRY_VIEW = "miui.systemui.controlcenter.panel.main.devicecenter.entry.DeviceCenterEntryFrameLayout"
        const val PLUS_BACKGROUND_TAG = "hyperchanger.control_center.plus.background"
        const val POWER_BACKGROUND_TAG = "hyperchanger.control_center.power.background"
        const val FRAME_INTERVAL_MS = GlasmioNativeMaterialProfile.SETTLED_CAPTURE_INTERVAL_MS
        const val VOLUME_FRAME_INTERVAL_MS = GlasmioNativeMaterialProfile.VOLUME_CAPTURE_INTERVAL_MS
    }
}
