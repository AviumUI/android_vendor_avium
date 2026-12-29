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

import kotlin.math.pow

/**
 * Perceptual optical focus mapping for AviumUI window/wallpaper Kawase blur and foreground
 * Skia [android.graphics.RenderEffect] Gaussian blur.
 *
 * Human vision is disproportionately sensitive to small defocus radii (1..8px) on high-DPI text
 * strokes and icon edges, whereas damped springs spend nearly half their total duration crawling
 * through that final 15% asymptotic tail. Shaping normalized spring progress with a C1-continuous
 * power curve preserves lush, creamy blur easing across the high/mid range while gliding briskly
 * through the low-radius defocus band into crisp native text focus.
 */
object AviumBlurFocusCurve {
    /** Shared perceptual gamma for window / wallpaper background blur (Shade, All Apps, Recents, Island). */
    const val WINDOW_BLUR_GAMMA = 1.22f

    /** Normalized low-end deadband below which window blur reaches exact zero C1-smoothly. */
    const val WINDOW_CLEAR_DEADBAND = 0.020f

    /** Perceptual focus gamma for capsule / tile / folder inner content blur->clarify motion. */
    const val CONTENT_FOCUS_GAMMA = 1.25f
    const val CONTENT_CLEAR_DEADBAND = 0.025f

    /** Sub-pixel threshold below which rounded SurfaceFlinger integer blur is zero. */
    const val WINDOW_MIN_RADIUS_PX = 0.5f

    /** Gentle focus gamma for foreground workspace icons & labels (~45-65ms crisp lead over wallpaper). */
    const val FOREGROUND_CONTENT_GAMMA = 1.34f

    /** Normalized deadband for foreground text/icon RenderEffect detachment. */
    const val FOREGROUND_CLEAR_DEADBAND = 0.032f

    /** Skia Gaussian sigma threshold below which RenderEffect is detached for subpixel sharpness. */
    const val FOREGROUND_MIN_SIGMA_PX = 0.48f

    /**
     * Ratio matching Android RenderEffect.createBlurEffect(radius) (which internally applies
     * Blur::convertRadiusToSigma = 0.57735*r + 0.5) to SurfaceFlinger Kawase background blur radius
     * so foreground workspace icons/widgets match full 34dp wallpaper depth uniformly.
     */
    const val DEFAULT_RADIUS_TO_SIGMA_SCALE = 0.92f

    /** Shared spring convergence thresholds avoiding wasted VSync frames once blur is 0px. */
    const val RADIUS_POSITION_EPSILON_PX = 0.45f
    const val RADIUS_VELOCITY_EPSILON_PX = 1.10f
    const val SCRIM_POSITION_EPSILON = 0.003f
    const val SCRIM_VELOCITY_EPSILON = 0.008f

    /**
     * Maps a linear spring radius [linearRadiusPx] in `[floorRadiusPx, maxRadiusPx]` to a
     * perceptually focused window/wallpaper blur radius with C1-continuous arrival at [floorRadiusPx].
     */
    @JvmStatic
    @JvmOverloads
    fun mapWindowBlurRadius(
        linearRadiusPx: Float,
        maxRadiusPx: Float,
        floorRadiusPx: Float = 0f,
        gamma: Float = WINDOW_BLUR_GAMMA,
        clearDeadband: Float = WINDOW_CLEAR_DEADBAND,
    ): Float {
        val floor = floorRadiusPx.coerceAtLeast(0f)
        val clamped = linearRadiusPx.coerceAtLeast(floor)
        if (maxRadiusPx <= floor + 1f) {
            return if (floor <= 0.01f && clamped < WINDOW_MIN_RADIUS_PX) 0f else clamped
        }
        if (clamped >= maxRadiusPx) return clamped
        val span = maxRadiusPx - floor
        val u = ((clamped - floor) / span).coerceIn(0f, 1f)
        if (u <= clearDeadband) {
            return if (floor <= 0.01f) 0f else floor
        }
        val uEff = (u - clearDeadband) / (1f - clearDeadband)
        val shaped = floor + span * uEff.pow(gamma)
        return if (floor <= 0.01f && shaped < WINDOW_MIN_RADIUS_PX) 0f else shaped
    }

    /**
     * Maps a linear spring radius [linearRadiusPx] to foreground Skia Gaussian `sigma`, returning
     * `0f` once below [minSigmaPx] so callers detach offscreen `RenderEffect` immediately and
     * restore full native subpixel text sharpness ahead of the wallpaper depth-of-field tail.
     */
    @JvmStatic
    @JvmOverloads
    fun mapForegroundBlurSigma(
        linearRadiusPx: Float,
        maxRadiusPx: Float,
        radiusToSigmaScale: Float = DEFAULT_RADIUS_TO_SIGMA_SCALE,
        gamma: Float = FOREGROUND_CONTENT_GAMMA,
        clearDeadband: Float = FOREGROUND_CLEAR_DEADBAND,
        minSigmaPx: Float = FOREGROUND_MIN_SIGMA_PX,
    ): Float {
        if (linearRadiusPx <= 0f || maxRadiusPx <= 1f) return 0f
        val u = (linearRadiusPx / maxRadiusPx).coerceIn(0f, 1f)
        if (u <= clearDeadband) return 0f
        val uEff = (u - clearDeadband) / (1f - clearDeadband)
        val maxSigma = maxRadiusPx * radiusToSigmaScale
        val sigma = maxSigma * uEff.pow(gamma)
        return if (sigma < minSigmaPx) 0f else sigma
    }

    /**
     * Maps a linear content blur amount [linearBlur] in `[0, maxBlur]` (in px or dp) through a
     * C1-continuous perceptual focus curve so small residual defocus clears briskly to `0f`
     * without leaving capsule lyrics, icons, or resized folder/tile content looking slightly fuzzy.
     */
    @JvmStatic
    @JvmOverloads
    fun mapContentFocusBlur(
        linearBlur: Float,
        maxBlur: Float,
        gamma: Float = CONTENT_FOCUS_GAMMA,
        clearDeadband: Float = CONTENT_CLEAR_DEADBAND,
        minThreshold: Float = 0.15f,
    ): Float {
        if (linearBlur <= 0f || maxBlur <= 0.01f) return 0f
        if (linearBlur >= maxBlur) return linearBlur
        val u = (linearBlur / maxBlur).coerceIn(0f, 1f)
        if (u <= clearDeadband) return 0f
        val uEff = (u - clearDeadband) / (1f - clearDeadband)
        val shaped = maxBlur * uEff.pow(gamma)
        return if (shaped < minThreshold) 0f else shaped
    }
}
