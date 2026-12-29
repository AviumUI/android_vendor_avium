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

import android.view.Choreographer
import android.view.View

/**
 * View / SurfaceControl driver for AviumUI's 120Hz critically-damped async blur and scrim easing.
 *
 * Call [setTargets] whenever gesture progress or UI state changes; the driver runs a sub-stepped
 * Choreographer loop with active peak refresh-rate voting and automatically halts with 0% CPU
 * usage once both blur radius and scrim alpha settle.
 */
class AviumChoreographerBlurDriver @JvmOverloads constructor(
    private val blurInSpec: AviumChaseSpringSpec = AviumBlurPresets.BLUR_IN,
    private val blurOutSpec: AviumChaseSpringSpec = AviumBlurPresets.BLUR_OUT,
    private val scrimInSpec: AviumChaseSpringSpec = AviumBlurPresets.SCRIM_IN,
    private val scrimOutSpec: AviumChaseSpringSpec = AviumBlurPresets.SCRIM_OUT,
    private val onUpdate: Listener,
) {
    fun interface Listener {
        fun onBlurFrame(radiusPx: Float, scrimAlpha: Float, isChasing: Boolean)
    }

    private val radiusSpring =
        AviumChaseSpring1D(
            positionEpsilon = AviumBlurFocusCurve.RADIUS_POSITION_EPSILON_PX,
            velocityEpsilon = AviumBlurFocusCurve.RADIUS_VELOCITY_EPSILON_PX,
        )
    private val scrimSpring =
        AviumChaseSpring1D(
            positionEpsilon = AviumBlurFocusCurve.SCRIM_POSITION_EPSILON,
            velocityEpsilon = AviumBlurFocusCurve.SCRIM_VELOCITY_EPSILON,
        )

    private var targetRadiusPx = 0f
    private var targetScrimAlpha = 0f
    private var hostView: View? = null
    private var lastFrameNanos = 0L
    private var running = false
    private var callbackScheduled = false
    private var frameRateAcquired = false

    val currentRadiusPx: Float
        get() = radiusSpring.position.coerceAtLeast(0f)

    val currentScrimAlpha: Float
        get() = scrimSpring.position.coerceIn(0f, 1f)

    val isChasing: Boolean
        get() = running

    private val frameCallback =
        object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                callbackScheduled = false
                if (!running) return
                val dt = AviumFrameTiming.frameDeltaSeconds(frameTimeNanos, lastFrameNanos, hostView)
                lastFrameNanos = frameTimeNanos

                val subSteps = AviumFrameTiming.subSteps(dt)
                val subDt = dt / subSteps
                val rSpec = if (targetRadiusPx < radiusSpring.position) blurOutSpec else blurInSpec
                val sSpec = if (targetScrimAlpha < scrimSpring.position) scrimOutSpec else scrimInSpec
                for (i in 0 until subSteps) {
                    radiusSpring.stepSub(targetRadiusPx, subDt, rSpec)
                    scrimSpring.stepSub(targetScrimAlpha, subDt, sSpec)
                }

                if (radiusSpring.position < 0f) {
                    radiusSpring.snapTo(0f)
                }
                if (scrimSpring.position < 0f) {
                    scrimSpring.snapTo(0f)
                } else if (scrimSpring.position > 1f) {
                    scrimSpring.snapTo(1f)
                }

                val settled =
                    radiusSpring.isSettled(targetRadiusPx) && scrimSpring.isSettled(targetScrimAlpha)
                if (settled) {
                    radiusSpring.snapTo(targetRadiusPx)
                    scrimSpring.snapTo(targetScrimAlpha)
                    stopLoop()
                    onUpdate.onBlurFrame(currentRadiusPx, currentScrimAlpha, false)
                } else {
                    onUpdate.onBlurFrame(currentRadiusPx, currentScrimAlpha, true)
                    if (running && !callbackScheduled) {
                        callbackScheduled = true
                        Choreographer.getInstance().postFrameCallback(this)
                    }
                }
            }
        }

    fun attachHostView(view: View?) {
        if (hostView === view) return
        if (frameRateAcquired) {
            AviumFrameTiming.releaseActiveFrameRate(hostView)
            frameRateAcquired = false
        }
        hostView = view
        if (running && view != null) {
            AviumFrameTiming.acquireActiveFrameRate(view)
            frameRateAcquired = true
        }
    }

    fun setTargets(radiusPx: Float, scrimAlpha: Float) {
        targetRadiusPx = radiusPx.coerceAtLeast(0f)
        targetScrimAlpha = scrimAlpha.coerceIn(0f, 1f)
        if (radiusSpring.isSettled(targetRadiusPx) && scrimSpring.isSettled(targetScrimAlpha)) {
            val changed =
                radiusSpring.position != targetRadiusPx || scrimSpring.position != targetScrimAlpha
            radiusSpring.snapTo(targetRadiusPx)
            scrimSpring.snapTo(targetScrimAlpha)
            if (running) {
                stopLoop()
                onUpdate.onBlurFrame(currentRadiusPx, currentScrimAlpha, false)
            } else if (changed) {
                onUpdate.onBlurFrame(currentRadiusPx, currentScrimAlpha, false)
            }
            return
        }
        startLoopIfNeeded()
    }

    fun instantClear() {
        targetRadiusPx = 0f
        targetScrimAlpha = 0f
        radiusSpring.snapTo(0f)
        scrimSpring.snapTo(0f)
        stopLoop()
        onUpdate.onBlurFrame(0f, 0f, false)
    }

    /**
     * Stops any running chase loop and snaps internal spring state without invoking [onUpdate].
     * Useful when the caller is synchronously applying a surface transaction on the same frame.
     */
    @JvmOverloads
    fun snapSilently(radiusPx: Float, scrimAlpha: Float = 0f) {
        val clampedRadius = radiusPx.coerceAtLeast(0f)
        val clampedScrim = scrimAlpha.coerceIn(0f, 1f)
        targetRadiusPx = clampedRadius
        targetScrimAlpha = clampedScrim
        radiusSpring.snapTo(clampedRadius)
        scrimSpring.snapTo(clampedScrim)
        stopLoop()
    }

    fun release() {
        stopLoop()
        hostView = null
    }

    private fun startLoopIfNeeded() {
        if (running) return
        running = true
        lastFrameNanos = 0L
        if (!frameRateAcquired && hostView != null) {
            AviumFrameTiming.acquireActiveFrameRate(hostView)
            frameRateAcquired = true
        }
        if (!callbackScheduled) {
            callbackScheduled = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    private fun stopLoop() {
        if (running || callbackScheduled) {
            running = false
            callbackScheduled = false
            Choreographer.getInstance().removeFrameCallback(frameCallback)
        }
        lastFrameNanos = 0L
        if (frameRateAcquired) {
            AviumFrameTiming.releaseActiveFrameRate(hostView)
            frameRateAcquired = false
        }
    }
}
