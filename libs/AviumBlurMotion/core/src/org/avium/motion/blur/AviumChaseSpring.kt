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

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Critically-damped (or near-critically-damped) spring parameters used to decouple window blur
 * and scrim easing from raw gesture progress with zero visual overshoot.
 */
data class AviumChaseSpringSpec(
    val stiffness: Float,
    val dampingRatio: Float,
) {
    val damping: Float = 2f * dampingRatio * sqrt(stiffness)
}

/**
 * Shared AviumUI async blur & scrim spring presets originating from Control Center / Shade.
 */
object AviumBlurPresets {
    // Responsive async chase right behind foreground pop-in (~240-270ms bloom into full frost).
    @JvmField val BLUR_IN = AviumChaseSpringSpec(stiffness = 145f, dampingRatio = 0.93f)
    // Near-critical creamy clarify (~395-415ms lush perceptual window unblur) paired with
    // AviumBlurFocusCurve so unblur breathes smoothly without a sub-pixel fuzz crawl.
    @JvmField val BLUR_OUT = AviumChaseSpringSpec(stiffness = 92f, dampingRatio = 0.95f)
    @JvmField val SCRIM_IN = AviumChaseSpringSpec(stiffness = 138f, dampingRatio = 0.94f)
    // Glides out smoothly in lockstep slightly after BLUR_OUT as the veil lifts.
    @JvmField val SCRIM_OUT = AviumChaseSpringSpec(stiffness = 88f, dampingRatio = 0.96f)
    @JvmField val STATUS_BAR = AviumChaseSpringSpec(stiffness = 240f, dampingRatio = 0.98f)
    @JvmField val LEGACY_BLUR = AviumChaseSpringSpec(stiffness = 102f, dampingRatio = 0.95f)
    @JvmField val PULL_BLUR_IN = AviumChaseSpringSpec(stiffness = 165f, dampingRatio = 0.94f)
    @JvmField val PULL_BLUR_OUT = AviumChaseSpringSpec(stiffness = 82f, dampingRatio = 0.95f)
}

/**
 * Lightweight, allocation-free 1D chase spring integrator designed for VSync sub-stepped loops.
 */
class AviumChaseSpring1D(
    var position: Float = 0f,
    var velocity: Float = 0f,
    val positionEpsilon: Float = 0.25f,
    val velocityEpsilon: Float = 0.5f,
) {
    fun isSettled(target: Float): Boolean =
        abs(target - position) <= positionEpsilon && abs(velocity) <= velocityEpsilon

    fun stepSub(target: Float, subDt: Float, spec: AviumChaseSpringSpec) {
        val acc = (target - position) * spec.stiffness - velocity * spec.damping
        velocity += acc * subDt
        position += velocity * subDt
        if (target <= 0f && position <= 0f) {
            position = 0f
            velocity = 0f
        }
    }

    fun stepSubAsymmetric(
        target: Float,
        subDt: Float,
        specIn: AviumChaseSpringSpec,
        specOut: AviumChaseSpringSpec,
    ) {
        val spec = if (target < position) specOut else specIn
        stepSub(target, subDt, spec)
    }

    fun advance(
        target: Float,
        dtSeconds: Float,
        specIn: AviumChaseSpringSpec,
        specOut: AviumChaseSpringSpec = specIn,
    ) {
        val steps = AviumFrameTiming.subSteps(dtSeconds)
        val subDt = dtSeconds / steps
        val spec = if (target < position) specOut else specIn
        for (i in 0 until steps) {
            stepSub(target, subDt, spec)
        }
    }

    fun snapTo(value: Float) {
        position = value
        velocity = 0f
    }
}
