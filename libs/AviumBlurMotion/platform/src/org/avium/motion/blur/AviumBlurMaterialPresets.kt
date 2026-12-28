/*
 * Copyright (C) 2026 The AviumUI Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.avium.motion.blur

import android.content.res.Configuration
import android.content.res.Resources
import android.view.BlurRegion
import android.view.SurfaceControl
import android.view.SyncRtSurfaceTransactionApplier
import com.android.internal.graphics.drawable.BackgroundBlurDrawable

/**
 * Calibrated single-pass RenderEngine optical glass material presets shared across SystemUI,
 * Launcher3, AviumPopUpView, AviumSystemUIEX, and platform dialogs.
 *
 * All parameters scale smoothly with normalized blur [progress] in `[0, 1]` so interactive drags
 * and spring animations never exhibit abrupt brightness or color jumps.
 */
object AviumBlurMaterialPresets {
    enum class Style {
        /** Full-screen Control Center / Notification Shade / Lockscreen / Bouncer backdrop. */
        SHADE,
        /** Launcher depth blur (All Apps, Recents, Overview, Workspace edit). */
        LAUNCHER,
        /** Translucent floating panels (Power Menu, Volume sliders, App Selector). */
        PANEL,
        /** Modal dialogs and bottom sheets (SystemUIDialog, BiometricPrompt, PopUpView dimmer). */
        DIALOG,
    }

    data class MaterialParams(
        val vibrance: Float,
        val luminanceCurve: Float,
        val mixColor1: Int,
        val mixMode1: Int,
        val mixColor2: Int,
        val mixMode2: Int,
    )

    /** Canonical AviumUI full-surface glass blur depth (Shade, QS, Launcher, Dialogs, Panels). */
    const val STANDARD_BLUR_RADIUS_DP = 34f
    /** Compact floating pill/capsule blur depth (lockscreen notification capsule). */
    const val COMPACT_BLUR_RADIUS_DP = 28f
    /** Canonical progressive edge blur depths for system chrome and scrollable app bars. */
    const val PROGRESSIVE_TOP_BLUR_DP = 32f
    const val PROGRESSIVE_BOTTOM_BLUR_DP = 24f
    const val PROGRESSIVE_BAR_BLUR_DP = 22f

    @JvmStatic
    fun standardBlurRadiusPx(resources: Resources): Int =
        (STANDARD_BLUR_RADIUS_DP * resources.displayMetrics.density).toInt()

    private const val STEADY_THROTTLE_FPS = 24
    private const val STEADY_PROGRESS_THRESHOLD = 0.98f

    @JvmStatic
    fun isNightMode(resources: Resources): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    /**
     * Computes normalized `[0, 1]` blur progress from current [radiusPx] and [maxRadiusPx].
     */
    @JvmStatic
    fun normalizedProgress(radiusPx: Float, maxRadiusPx: Float): Float =
        when {
            radiusPx <= 0f -> 0f
            maxRadiusPx > 1f -> (radiusPx / maxRadiusPx).coerceIn(0f, 1f)
            else -> 1f
        }

    /**
     * ColorOS-inspired multi-tier frame-rate cap: runs at full display refresh rate during motion
     * and drops to 24fps once settled at full blur (RenderEngine dirty-skip drops further to 0fps
     * whenever underlying layers are static).
     */
    @JvmStatic
    fun recommendedThrottleFps(radiusPx: Int, maxRadiusPx: Float): Int {
        if (radiusPx <= 0) return 0
        val progress = normalizedProgress(radiusPx.toFloat(), maxRadiusPx)
        return if (progress >= STEADY_PROGRESS_THRESHOLD) STEADY_THROTTLE_FPS else 0
    }

    /**
     * Evaluates optical glass [MaterialParams] for the given theme, [progress], and [style].
     */
    @JvmStatic
    @JvmOverloads
    fun evaluate(
        isNightMode: Boolean,
        progress: Float,
        style: Style = Style.SHADE,
    ): MaterialParams {
        val p = progress.coerceIn(0f, 1f)
        if (p <= 0.0005f) {
            return MaterialParams(
                vibrance = 1.0f,
                luminanceCurve = 0.0f,
                mixColor1 = 0,
                mixMode1 = BlurRegion.MIX_MODE_NONE,
                mixColor2 = 0,
                mixMode2 = BlurRegion.MIX_MODE_NONE,
            )
        }
        val tintScale =
            when (style) {
                Style.SHADE -> 1.0f
                Style.LAUNCHER -> 0.85f
                Style.PANEL -> 1.05f
                Style.DIALOG -> 0.90f
            }
        return if (isNightMode) {
            // Dark frosted glass: smooth vibrance + HSV V-cap (tames pure white without
            // darkening normal wallpapers) + Luminosity + Overlay.
            val lumAlpha = ((0x24 * tintScale * p) + 0.5f).toInt().coerceIn(0, 0x38)
            val ovAlpha = ((0x1A * tintScale * p) + 0.5f).toInt().coerceIn(0, 0x2C)
            MaterialParams(
                vibrance = 1.0f + 0.40f * p,
                luminanceCurve = -0.18f * p,
                mixColor1 = (lumAlpha shl 24) or 0x0020242E,
                mixMode1 = if (lumAlpha > 0) BlurRegion.MIX_MODE_LUMINOSITY else BlurRegion.MIX_MODE_NONE,
                mixColor2 = (ovAlpha shl 24) or 0x00141822,
                mixMode2 = if (ovAlpha > 0) BlurRegion.MIX_MODE_OVERLAY else BlurRegion.MIX_MODE_NONE,
            )
        } else {
            // Light frosted glass: smooth vibrance + HSV V-floor (lifts deep blacks while
            // keeping colors vibrant) + Luminosity + premultiplied ColorDodge.
            val lumAlpha = ((0x2E * tintScale * p) + 0.5f).toInt().coerceIn(0, 0x42)
            val dodgeAlpha = ((0x16 * tintScale * p) + 0.5f).toInt().coerceIn(0, 0x26)
            MaterialParams(
                vibrance = 1.0f + 0.36f * p,
                luminanceCurve = 0.20f * p,
                mixColor1 = (lumAlpha shl 24) or 0x00F2F5FA,
                mixMode1 = if (lumAlpha > 0) BlurRegion.MIX_MODE_LUMINOSITY else BlurRegion.MIX_MODE_NONE,
                mixColor2 = (dodgeAlpha shl 24) or 0x00DCE4F2,
                mixMode2 = if (dodgeAlpha > 0) BlurRegion.MIX_MODE_COLOR_DODGE else BlurRegion.MIX_MODE_NONE,
            )
        }
    }

    @JvmStatic
    @JvmOverloads
    fun applyToSurfaceParams(
        builder: SyncRtSurfaceTransactionApplier.SurfaceParams.Builder,
        isNightMode: Boolean,
        progress: Float,
        style: Style = Style.SHADE,
    ) {
        val m = evaluate(isNightMode, progress, style)
        builder.withBackgroundBlurMaterial(
            m.vibrance,
            m.luminanceCurve,
            m.mixColor1,
            m.mixMode1,
            m.mixColor2,
            m.mixMode2,
        )
    }

    @JvmStatic
    @JvmOverloads
    fun applyToTransaction(
        transaction: SurfaceControl.Transaction,
        surfaceControl: SurfaceControl,
        isNightMode: Boolean,
        progress: Float,
        style: Style = Style.SHADE,
    ) {
        val m = evaluate(isNightMode, progress, style)
        transaction.setBackgroundBlurMaterial(
            surfaceControl,
            m.vibrance,
            m.luminanceCurve,
            m.mixColor1,
            m.mixMode1,
            m.mixColor2,
            m.mixMode2,
        )
    }

    @JvmStatic
    @JvmOverloads
    fun applyToDrawable(
        drawable: BackgroundBlurDrawable,
        isNightMode: Boolean,
        progress: Float,
        style: Style = Style.SHADE,
    ) {
        val m = evaluate(isNightMode, progress, style)
        drawable.setBlurMaterial(
            m.vibrance,
            m.luminanceCurve,
            m.mixColor1,
            m.mixMode1,
            m.mixColor2,
            m.mixMode2,
        )
    }

    @JvmStatic
    @JvmOverloads
    fun applyToBlurRegion(
        region: BlurRegion,
        isNightMode: Boolean,
        progress: Float,
        style: Style = Style.SHADE,
    ) {
        val m = evaluate(isNightMode, progress, style)
        region.setMaterial(
            m.vibrance,
            m.luminanceCurve,
            m.mixColor1,
            m.mixMode1,
            m.mixColor2,
            m.mixMode2,
        )
    }
}
