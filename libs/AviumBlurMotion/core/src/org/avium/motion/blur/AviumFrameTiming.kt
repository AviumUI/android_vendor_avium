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

import android.os.Build
import android.view.Display
import android.view.View
import java.lang.reflect.Method
import java.util.WeakHashMap
import kotlin.math.ceil

/**
 * Display-refresh-rate-aware VSync frame timing, adaptive physics sub-stepping, and
 * ref-counted DVRR frame-rate voting helpers shared across AviumUI components.
 *
 * While active blur or spring animations run, the host View requests the display's active peak
 * refresh rate so touch-boost expiry never drops mid-animation to 60/90Hz; when all active
 * animations settle, the vote resets immediately to REQUESTED_FRAME_RATE_CATEGORY_DEFAULT so
 * LTPO/VRR panels can ramp down to save power.
 */
object AviumFrameTiming {
    private const val MIN_HZ = 30f
    private const val MAX_HZ = 240f
    private const val FALLBACK_HZ = 60f
    private const val TARGET_SUBSTEP_SEC = 1f / 240f
    private const val MAX_DT_SEC = 0.050f

    private val activeFrameRateVotes = WeakHashMap<View, Int>()

    private val isRefreshRateAllowedMethod: Method? by lazy {
        runCatching {
            Display::class.java.getMethod("isRefreshRateAllowedByPolicy", Float::class.javaPrimitiveType)
        }.getOrNull()
    }

    @JvmStatic
    fun framePeriodSeconds(view: View?): Float {
        val hz = view?.display?.refreshRate ?: FALLBACK_HZ
        return 1f / hz.coerceIn(MIN_HZ, MAX_HZ)
    }

    @JvmStatic
    fun frameDeltaSeconds(nowNanos: Long, lastNanos: Long, view: View?): Float {
        return if (lastNanos == 0L) {
            framePeriodSeconds(view)
        } else {
            ((nowNanos - lastNanos) * 1e-9f).coerceIn(0.001f, MAX_DT_SEC)
        }
    }

    @JvmStatic
    fun subSteps(dtSeconds: Float): Int =
        ceil(dtSeconds / TARGET_SUBSTEP_SEC).toInt().coerceIn(1, 8)

    @JvmStatic
    fun resolveDisplayActivePeakRefreshRate(view: View?): Float {
        val display = view?.display ?: return FALLBACK_HZ
        var peakHz = display.refreshRate
        val modes = display.supportedModes
        val policyMethod = isRefreshRateAllowedMethod
        if (modes != null) {
            var bestAllowed = 0f
            for (i in modes.indices) {
                val r = modes[i].refreshRate
                val allowed =
                    if (policyMethod != null) {
                        runCatching { policyMethod.invoke(display, r) as? Boolean ?: true }
                            .getOrDefault(true)
                    } else {
                        true
                    }
                if (allowed && r > bestAllowed) {
                    bestAllowed = r
                }
            }
            if (bestAllowed > 0f) {
                peakHz = bestAllowed
            }
        }
        return peakHz.coerceIn(MIN_HZ, MAX_HZ)
    }

    @JvmStatic
    fun acquireActiveFrameRate(view: View?) {
        if (view == null) return
        val prev = activeFrameRateVotes[view] ?: 0
        activeFrameRateVotes[view] = prev + 1
        if (prev == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            view.setRequestedFrameRate(resolveDisplayActivePeakRefreshRate(view))
        }
    }

    @JvmStatic
    fun releaseActiveFrameRate(view: View?) {
        if (view == null) return
        val prev = activeFrameRateVotes[view] ?: 0
        if (prev <= 1) {
            activeFrameRateVotes.remove(view)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                view.setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT)
            }
        } else {
            activeFrameRateVotes[view] = prev - 1
        }
    }
}
