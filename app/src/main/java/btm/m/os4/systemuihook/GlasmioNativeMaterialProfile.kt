// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright 2026 btm_m
package btm.m.os4.systemuihook

/**
 * Shared native-side constants for the Glasmio/iOS 27 AIR adapter.
 *
 * The published Glasmio Compose types stay inside the module application process. SystemUI
 * targets consume these plain values through their existing View, RenderEffect, and RuntimeShader
 * paths, so this file is only a material contract and does not import Compose or Glasmio classes.
 */
internal object GlasmioNativeMaterialProfile {
    /** Regular material's primary blur from Glasmio's recovered navigation recipe. */
    const val REGULAR_MAIN_BLUR_DP = 7f

    /** Regular material's independent fill diffusion layer. */
    const val REGULAR_FILL_BLUR_DP = 12f

    /** Legacy CONTROL recipe's backdrop blur kept for the compatibility style. */
    const val CONTROL_BACKDROP_BLUR_DP = 16f

    /** Settled control-center backdrop refresh cadence. */
    const val SETTLED_CAPTURE_INTERVAL_MS = 550L

    /** Bounded live cadence while the control-center surface is visible and interactive. */
    // 160 ms keeps the live lens responsive while leaving the main thread and RenderThread
    // enough headroom for the shade's own expand/collapse animation and blur work.
    const val INTERACTIVE_CAPTURE_INTERVAL_MS = 160L

    /** Volume uses a slower cadence because its vendor surface owns the animation. */
    const val VOLUME_CAPTURE_INTERVAL_MS = 1200L

    /** Reference press lift used by the native control-lens adapter. */
    const val PRESS_SCALE = 1.035f

    fun shaderMode(style: FixedGlassStyle): Float = when (style) {
        FixedGlassStyle.CONTROL -> 0f
        FixedGlassStyle.CLEAR -> 1f
        FixedGlassStyle.MEILOX -> 2f
    }
}
