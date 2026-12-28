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

import android.view.SurfaceControl
import android.view.View
import android.view.Window
import android.view.WindowManager
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import kotlin.math.roundToInt

/**
 * Reusable 120Hz critically-damped blur-in / blur-out controller for [BackgroundBlurDrawable]
 * surfaces (e.g., Volume sliders, BottomSheets, Power Menu panels, Dialogs), pairing
 * [AviumChoreographerBlurDriver] with [AviumBlurFocusCurve] and [AviumBlurMaterialPresets].
 */
class AviumBackgroundBlurDrawableController @JvmOverloads constructor(
    private val hostView: View,
    private val drawable: BackgroundBlurDrawable,
    private val maxRadiusPx: Int,
    private val style: AviumBlurMaterialPresets.Style = AviumBlurMaterialPresets.Style.PANEL,
    blurInSpec: AviumChaseSpringSpec = AviumBlurPresets.BLUR_IN,
    blurOutSpec: AviumChaseSpringSpec = AviumBlurPresets.BLUR_OUT,
) {
    private var lastAppliedRadius = -1
    private var lastNightMode: Boolean? = null

    private val driver =
        AviumChoreographerBlurDriver(
            blurInSpec = blurInSpec,
            blurOutSpec = blurOutSpec,
            onUpdate = { linearRadiusPx, _, _ ->
                applyRadius(linearRadiusPx)
            },
        )

    fun animateTo(fraction: Float) {
        val enabled = AviumBlurPolicy.isCrossWindowBlurEnabled(hostView.context)
        val clamped = if (enabled) fraction.coerceIn(0f, 1f) else 0f
        driver.attachHostView(hostView)
        driver.setTargets(clamped * maxRadiusPx.toFloat(), clamped)
    }

    fun snapTo(fraction: Float) {
        val enabled = AviumBlurPolicy.isCrossWindowBlurEnabled(hostView.context)
        val clamped = if (enabled) fraction.coerceIn(0f, 1f) else 0f
        val r = clamped * maxRadiusPx.toFloat()
        driver.snapSilently(r, clamped)
        applyRadius(r)
    }

    fun release() {
        driver.release()
    }

    private fun applyRadius(linearRadiusPx: Float) {
        val shaped =
            AviumBlurFocusCurve.mapWindowBlurRadius(
                linearRadiusPx = linearRadiusPx,
                maxRadiusPx = maxRadiusPx.toFloat(),
            )
        val radiusInt = shaped.roundToInt().coerceIn(0, maxRadiusPx)
        val isNight = AviumBlurMaterialPresets.isNightMode(hostView.resources)
        if (radiusInt == lastAppliedRadius && isNight == lastNightMode) {
            return
        }
        lastAppliedRadius = radiusInt
        lastNightMode = isNight
        drawable.setBlurRadius(radiusInt)
        val progress =
            AviumBlurMaterialPresets.normalizedProgress(radiusInt.toFloat(), maxRadiusPx.toFloat())
        AviumBlurMaterialPresets.applyToDrawable(drawable, isNight, progress, style)
    }
}

/**
 * Reusable 120Hz critically-damped blur-in / blur-out controller for full-window [Window]
 * backdrops (e.g., Power Menu, Modal Dialogs, PopUpView dimmer), applying both
 * `window.setBackgroundBlurRadius` and [AviumBlurMaterialPresets] via the window's
 * [SurfaceControl] when available.
 */
class AviumWindowBlurController @JvmOverloads constructor(
    private val window: Window,
    private val maxRadiusPx: Int,
    private val style: AviumBlurMaterialPresets.Style = AviumBlurMaterialPresets.Style.DIALOG,
    blurInSpec: AviumChaseSpringSpec = AviumBlurPresets.BLUR_IN,
    blurOutSpec: AviumChaseSpringSpec = AviumBlurPresets.BLUR_OUT,
) {
    private var lastAppliedRadius = -1
    private var lastNightMode: Boolean? = null

    private val driver =
        AviumChoreographerBlurDriver(
            blurInSpec = blurInSpec,
            blurOutSpec = blurOutSpec,
            onUpdate = { linearRadiusPx, _, _ ->
                applyRadius(linearRadiusPx)
            },
        )

    fun animateTo(fraction: Float) {
        val decor = window.peekDecorView() ?: return
        val enabled = AviumBlurPolicy.isCrossWindowBlurEnabled(window.context)
        val clamped = if (enabled) fraction.coerceIn(0f, 1f) else 0f
        driver.attachHostView(decor)
        driver.setTargets(clamped * maxRadiusPx.toFloat(), clamped)
    }

    fun snapTo(fraction: Float) {
        val enabled = AviumBlurPolicy.isCrossWindowBlurEnabled(window.context)
        val clamped = if (enabled) fraction.coerceIn(0f, 1f) else 0f
        val r = clamped * maxRadiusPx.toFloat()
        driver.snapSilently(r, clamped)
        applyRadius(r)
    }

    fun release() {
        driver.release()
    }

    private fun applyRadius(linearRadiusPx: Float) {
        val shaped =
            AviumBlurFocusCurve.mapWindowBlurRadius(
                linearRadiusPx = linearRadiusPx,
                maxRadiusPx = maxRadiusPx.toFloat(),
            )
        val radiusInt = shaped.roundToInt().coerceIn(0, maxRadiusPx)
        val isNight = AviumBlurMaterialPresets.isNightMode(window.context.resources)
        if (radiusInt == lastAppliedRadius && isNight == lastNightMode) {
            return
        }
        lastAppliedRadius = radiusInt
        lastNightMode = isNight
        window.setBackgroundBlurRadius(radiusInt)
        val sc = window.peekDecorView()?.viewRootImpl?.surfaceControl
        if (sc != null && sc.isValid) {
            val progress =
                AviumBlurMaterialPresets.normalizedProgress(radiusInt.toFloat(), maxRadiusPx.toFloat())
            SurfaceControl.Transaction().use { tx ->
                AviumBlurMaterialPresets.applyToTransaction(tx, sc, isNight, progress, style)
                tx.apply()
            }
        }
    }
}

/**
 * Utility for translucent/floating Activity & Dialog windows (e.g., AppSelector, Permission
 * approval sheets, System Share Sheet) to apply AviumUI's canonical unified blur-behind depth
 * (`34dp`) paired with [AviumBlurMaterialPresets] optical grading.
 */
object AviumWindowBlurBehindHelper {
    @JvmStatic
    @JvmOverloads
    fun apply(
        window: Window,
        blurEnabled: Boolean,
        radiusDp: Float = AviumBlurMaterialPresets.STANDARD_BLUR_RADIUS_DP,
        style: AviumBlurMaterialPresets.Style = AviumBlurMaterialPresets.Style.DIALOG,
    ) {
        val resources = window.context.resources
        val density = resources.displayMetrics.density
        val radiusPx = if (blurEnabled) (radiusDp * density).roundToInt().coerceAtLeast(1) else 0
        val lp = window.attributes
        lp.blurBehindRadius = radiusPx
        lp.flags =
            if (blurEnabled) {
                lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            } else {
                lp.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
            }
        window.attributes = lp

        val applyMaterial = {
            val sc = window.peekDecorView()?.viewRootImpl?.surfaceControl
            if (sc != null && sc.isValid) {
                val isNight = AviumBlurMaterialPresets.isNightMode(resources)
                SurfaceControl.Transaction().use { tx ->
                    AviumBlurMaterialPresets.applyToTransaction(
                        tx,
                        sc,
                        isNight,
                        if (blurEnabled) 1f else 0f,
                        style,
                    )
                    tx.apply()
                }
            }
        }
        val decor = window.peekDecorView()
        if (decor != null && decor.isAttachedToWindow) {
            applyMaterial()
        } else {
            decor?.post { applyMaterial() }
        }
    }
}
