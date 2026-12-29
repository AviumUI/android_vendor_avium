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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import java.util.function.Consumer
import kotlin.math.abs
import kotlinx.coroutines.flow.first

@Stable
class AviumAsyncBlurState(
    val radiusPx: FloatState,
    val scrimAlpha: FloatState,
    val isChasing: State<Boolean>,
)

/**
 * Observes Android's cross-window blur availability ("Reduce blur effects" accessibility toggle).
 */
@Composable
fun rememberCrossWindowBlurEnabled(): State<Boolean> {
    val context = LocalContext.current
    val enabled = remember(context) { mutableStateOf(AviumBlurPolicy.isCrossWindowBlurEnabled(context)) }
    DisposableEffect(context) {
        val listener = Consumer<Boolean> { isEnabled -> enabled.value = isEnabled }
        val registered = AviumBlurPolicy.addCrossWindowBlurListener(context, listener)
        onDispose {
            if (registered) {
                AviumBlurPolicy.removeCrossWindowBlurListener(context, listener)
            }
        }
    }
    return enabled
}

/**
 * Runs AviumUI's 120Hz critically-damped async chase spring in Compose to drive synchronized
 * background blur radius and scrim alpha with active peak refresh-rate voting and 0% idle CPU.
 */
private fun mapRadius(linear: Float, maxR: Float): Float =
    if (maxR > 1f) AviumBlurFocusCurve.mapWindowBlurRadius(linear, maxR) else linear

@Composable
fun rememberAviumAsyncBlurState(
    targetRadiusPx: () -> Float,
    targetScrimAlpha: () -> Float,
    instantClear: () -> Boolean = { false },
    maxRadiusPx: () -> Float = { 0f },
    blurInSpec: AviumChaseSpringSpec = AviumBlurPresets.BLUR_IN,
    blurOutSpec: AviumChaseSpringSpec = AviumBlurPresets.BLUR_OUT,
    scrimInSpec: AviumChaseSpringSpec = AviumBlurPresets.SCRIM_IN,
    scrimOutSpec: AviumChaseSpringSpec = AviumBlurPresets.SCRIM_OUT,
): AviumAsyncBlurState {
    val hostView = LocalView.current
    val radiusState =
        remember {
            mutableFloatStateOf(mapRadius(targetRadiusPx().coerceAtLeast(0f), maxRadiusPx()))
        }
    val scrimState = remember { mutableFloatStateOf(targetScrimAlpha().coerceIn(0f, 1f)) }
    val chasingState = remember { mutableStateOf(false) }

    LaunchedEffect(hostView, blurInSpec, blurOutSpec, scrimInSpec, scrimOutSpec) {
        val radiusSpring =
            AviumChaseSpring1D(
                position = targetRadiusPx().coerceAtLeast(0f),
                positionEpsilon = AviumBlurFocusCurve.RADIUS_POSITION_EPSILON_PX,
                velocityEpsilon = AviumBlurFocusCurve.RADIUS_VELOCITY_EPSILON_PX,
            )
        val scrimSpring =
            AviumChaseSpring1D(
                position = scrimState.floatValue,
                positionEpsilon = AviumBlurFocusCurve.SCRIM_POSITION_EPSILON,
                velocityEpsilon = AviumBlurFocusCurve.SCRIM_VELOCITY_EPSILON,
            )
        var lastNanos = 0L
        var frameRateAcquired = false

        fun setFrameRateActive(active: Boolean) {
            if (active == frameRateAcquired) return
            frameRateAcquired = active
            if (active) {
                AviumFrameTiming.acquireActiveFrameRate(hostView)
            } else {
                AviumFrameTiming.releaseActiveFrameRate(hostView)
            }
        }

        try {
            while (true) {
                if (instantClear()) {
                    setFrameRateActive(false)
                    chasingState.value = false
                    radiusSpring.snapTo(0f)
                    scrimSpring.snapTo(0f)
                    radiusState.floatValue = 0f
                    scrimState.floatValue = 0f
                    lastNanos = 0L
                    snapshotFlow {
                        Triple(
                            instantClear(),
                            targetRadiusPx().coerceAtLeast(0f),
                            targetScrimAlpha().coerceIn(0f, 1f),
                        )
                    }.first { (clear, r, s) -> !clear && (r > 0.25f || s > 0.002f) }
                    continue
                }

                val tRadius = targetRadiusPx().coerceAtLeast(0f)
                val tScrim = targetScrimAlpha().coerceIn(0f, 1f)
                if (radiusSpring.isSettled(tRadius) && scrimSpring.isSettled(tScrim)) {
                    setFrameRateActive(false)
                    chasingState.value = false
                    radiusSpring.snapTo(tRadius)
                    scrimSpring.snapTo(tScrim)
                    radiusState.floatValue = mapRadius(tRadius, maxRadiusPx())
                    scrimState.floatValue = tScrim
                    lastNanos = 0L
                    snapshotFlow {
                        Triple(
                            instantClear(),
                            targetRadiusPx().coerceAtLeast(0f),
                            targetScrimAlpha().coerceIn(0f, 1f),
                        )
                    }.first { (clear, r, s) ->
                        clear ||
                            abs(r - radiusSpring.position) > 0.25f ||
                            abs(s - scrimSpring.position) > 0.002f
                    }
                    continue
                }

                setFrameRateActive(true)
                chasingState.value = true
                withFrameNanos { frameNanos ->
                    if (instantClear()) {
                        radiusSpring.snapTo(0f)
                        scrimSpring.snapTo(0f)
                        radiusState.floatValue = 0f
                        scrimState.floatValue = 0f
                        lastNanos = 0L
                        return@withFrameNanos
                    }
                    val dt = AviumFrameTiming.frameDeltaSeconds(frameNanos, lastNanos, hostView)
                    lastNanos = frameNanos
                    val liveRadius = targetRadiusPx().coerceAtLeast(0f)
                    val liveScrim = targetScrimAlpha().coerceIn(0f, 1f)
                    val subSteps = AviumFrameTiming.subSteps(dt)
                    val subDt = dt / subSteps
                    val rSpec = if (liveRadius < radiusSpring.position) blurOutSpec else blurInSpec
                    val sSpec = if (liveScrim < scrimSpring.position) scrimOutSpec else scrimInSpec
                    repeat(subSteps) {
                        radiusSpring.stepSub(liveRadius, subDt, rSpec)
                        scrimSpring.stepSub(liveScrim, subDt, sSpec)
                    }
                    val linearR = radiusSpring.position.coerceAtLeast(0f)
                    radiusState.floatValue = mapRadius(linearR, maxRadiusPx())
                    scrimState.floatValue = scrimSpring.position.coerceIn(0f, 1f)
                }
            }
        } finally {
            setFrameRateActive(false)
        }
    }

    return remember(radiusState, scrimState, chasingState) {
        AviumAsyncBlurState(radiusState, scrimState, chasingState)
    }
}

/**
 * Damped 1D blur radius (in dp) chase state with optional short peak hold pulse, matching
 * AviumShade's interactive tile pull/snap blur effect.
 */
@Composable
fun rememberAviumDampedBlurDpState(
    targetBlurDp: () -> Float,
    snapPulseCount: () -> Int = { 0 },
    snapPeakDp: Float = 11.5f,
    holdDurationSec: Float = 0.045f,
    specIn: AviumChaseSpringSpec = AviumBlurPresets.PULL_BLUR_IN,
    specOut: AviumChaseSpringSpec = AviumBlurPresets.PULL_BLUR_OUT,
): FloatState {
    val hostView = LocalView.current
    val chasingDp = remember { mutableFloatStateOf(0f) }

    LaunchedEffect(hostView, snapPeakDp, holdDurationSec, specIn, specOut) {
        val spring = AviumChaseSpring1D(positionEpsilon = 0.12f, velocityEpsilon = 0.25f)
        var lastNanos = 0L
        var lastPulse = snapPulseCount()
        var holdRemainingSec = 0f
        var frameRateAcquired = false

        fun setFrameRateActive(active: Boolean) {
            if (active == frameRateAcquired) return
            frameRateAcquired = active
            if (active) {
                AviumFrameTiming.acquireActiveFrameRate(hostView)
            } else {
                AviumFrameTiming.releaseActiveFrameRate(hostView)
            }
        }

        try {
            while (true) {
                val pulseNow = snapPulseCount()
                if (pulseNow != lastPulse) {
                    lastPulse = pulseNow
                    if (spring.position < snapPeakDp * 0.85f) {
                        spring.position = maxOf(spring.position, snapPeakDp * 0.94f)
                    }
                    if (spring.velocity < 0f) spring.velocity = 0f
                    holdRemainingSec = holdDurationSec
                }

                val rawTarget = targetBlurDp().coerceAtLeast(0f)
                val effectiveTarget =
                    if (holdRemainingSec > 0f) maxOf(rawTarget, snapPeakDp) else rawTarget

                if (holdRemainingSec <= 0f && spring.isSettled(effectiveTarget)) {
                    setFrameRateActive(false)
                    spring.snapTo(effectiveTarget)
                    chasingDp.floatValue =
                        AviumBlurFocusCurve.mapContentFocusBlur(
                            linearBlur = effectiveTarget,
                            maxBlur = snapPeakDp,
                            minThreshold = 0.08f,
                        )
                    lastNanos = 0L
                    snapshotFlow { targetBlurDp() to snapPulseCount() }.first { (t, p) ->
                        p != lastPulse || abs(t.coerceAtLeast(0f) - spring.position) > 0.12f
                    }
                    continue
                }

                setFrameRateActive(true)
                withFrameNanos { frameNanos ->
                    val livePulse = snapPulseCount()
                    if (livePulse != lastPulse) {
                        lastPulse = livePulse
                        if (spring.position < snapPeakDp * 0.85f) {
                            spring.position = maxOf(spring.position, snapPeakDp * 0.94f)
                        }
                        if (spring.velocity < 0f) spring.velocity = 0f
                        holdRemainingSec = holdDurationSec
                    }
                    val dt = AviumFrameTiming.frameDeltaSeconds(frameNanos, lastNanos, hostView)
                    lastNanos = frameNanos
                    if (holdRemainingSec > 0f) {
                        holdRemainingSec = (holdRemainingSec - dt).coerceAtLeast(0f)
                    }
                    val liveRaw = targetBlurDp().coerceAtLeast(0f)
                    val liveTarget =
                        if (holdRemainingSec > 0f) maxOf(liveRaw, snapPeakDp) else liveRaw
                    spring.advance(liveTarget, dt, specIn = specIn, specOut = specOut)
                    if (spring.position < 0f) spring.snapTo(0f)
                    chasingDp.floatValue =
                        AviumBlurFocusCurve.mapContentFocusBlur(
                            linearBlur = spring.position,
                            maxBlur = snapPeakDp,
                            minThreshold = 0.08f,
                        )
                }
            }
        } finally {
            setFrameRateActive(false)
        }
    }

    return chasingDp
}

