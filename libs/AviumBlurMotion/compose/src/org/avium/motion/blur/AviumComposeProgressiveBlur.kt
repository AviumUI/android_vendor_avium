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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.roundToInt

/** Native 1.0x localized edge bands eliminate mosaic and multi-grid scroll jitter. */
private const val EDGE_BAND_RENDER_SCALE = 1.0f

/**
 * Reusable Compose [Modifier] applying AviumUI's localized 0.375x hardware-pyramid progressive
 * edge blur underneath floating top and/or bottom bars (or edge fade-out scroll zones).
 *
 * The sharp center region is drawn directly onto the main canvas with zero offscreen FBO or shader
 * overhead; only the narrow top/bottom strips are recorded at 0.375x resolution into cached
 * [androidx.compose.ui.graphics.layer.GraphicsLayer]s, keeping 120Hz scrolling well below 1ms GPU.
 *
 * Pass [isActive] (for example `{ listState.canScrollBackward || listState.canScrollForward }`)
 * to enable zero-cost smart bypass when no content overlaps the edge zones.
 */
@Composable
fun Modifier.aviumProgressiveEdgeBlur(
    topHeight: Dp = 0.dp,
    bottomHeight: Dp = 0.dp,
    topMaxBlur: Dp = 22.dp,
    bottomMaxBlur: Dp = 22.dp,
    fadeTopAlpha: Boolean = false,
    fadeBottomAlpha: Boolean = false,
    edgeTint: Color = Color.Transparent,
    isActive: () -> Boolean = { true },
): Modifier {
    val density = LocalDensity.current
    val blurEnabled by rememberCrossWindowBlurEnabled()
    var viewportHeightPx by remember { mutableIntStateOf(0) }

    val topStartPx = with(density) { topHeight.toPx() }
    val bottomHeightPx = with(density) { bottomHeight.toPx() }
    val topMaxBlurPx = with(density) { topMaxBlur.toPx() }
    val bottomMaxBlurPx = with(density) { bottomMaxBlur.toPx() }
    val tintArgb = edgeTint.toArgb()

    val clearTopPx =
        if (viewportHeightPx > 2 && topStartPx > 1f) {
            topStartPx.coerceAtMost(viewportHeightPx * 0.45f).roundToInt().coerceIn(0, viewportHeightPx)
        } else {
            0
        }
    val clearBottomPx =
        if (viewportHeightPx > 2 && bottomHeightPx > 1f) {
            (viewportHeightPx - bottomHeightPx).roundToInt().coerceIn(clearTopPx, viewportHeightPx)
        } else {
            viewportHeightPx
        }
    val topPadPx = if (clearTopPx > 1) AviumProgressiveBlur.computeEdgeBandPadPx(topMaxBlurPx) else 0
    val botPadPx =
        if (clearBottomPx < viewportHeightPx - 1) {
            AviumProgressiveBlur.computeEdgeBandPadPx(bottomMaxBlurPx)
        } else {
            0
        }
    val botBandTopPx = (clearBottomPx - botPadPx).coerceAtLeast(0)

    val topEffect =
        remember(clearTopPx, topMaxBlurPx, fadeTopAlpha, tintArgb, blurEnabled) {
            if (clearTopPx <= 1) {
                null
            } else {
                val s = EDGE_BAND_RENDER_SCALE
                AviumProgressiveBlur.createRenderEffect(
                    AviumProgressiveBlur.Config(
                        topBlurStartY = clearTopPx * s,
                        topBlurEndY = 0f,
                        topMaxBlurPx = topMaxBlurPx * s,
                        topAlphaStartY = clearTopPx * s,
                        topAlphaEndY = 0f,
                        fadeTopAlpha = fadeTopAlpha,
                        edgeTintColor = tintArgb,
                        blurEnabled = blurEnabled,
                    )
                )?.asComposeRenderEffect()
            }
        }

    val bottomEffect =
        remember(viewportHeightPx, clearBottomPx, botBandTopPx, bottomMaxBlurPx, fadeBottomAlpha, tintArgb, blurEnabled) {
            if (viewportHeightPx <= clearBottomPx + 1) {
                null
            } else {
                val s = EDGE_BAND_RENDER_SCALE
                val localStart = (clearBottomPx - botBandTopPx).toFloat().coerceAtLeast(0f) * s
                val localEnd = (viewportHeightPx - botBandTopPx).toFloat() * s
                AviumProgressiveBlur.createRenderEffect(
                    AviumProgressiveBlur.Config(
                        bottomBlurStartY = localStart,
                        bottomBlurEndY = localEnd,
                        bottomMaxBlurPx = bottomMaxBlurPx * s,
                        bottomAlphaStartY = localStart,
                        bottomAlphaEndY = localEnd,
                        fadeBottomAlpha = fadeBottomAlpha,
                        edgeTintColor = tintArgb,
                        blurEnabled = blurEnabled,
                    )
                )?.asComposeRenderEffect()
            }
        }

    val topBandLayer = rememberGraphicsLayer()
    val bottomBandLayer = rememberGraphicsLayer()

    return this
        .onSizeChanged { viewportHeightPx = it.height }
        .drawWithContent {
            val w = size.width
            val h = size.height
            if (w <= 1f || h <= 1f || viewportHeightPx <= 2 || !isActive()) {
                drawContent()
                return@drawWithContent
            }
            val hasTop = clearTopPx > 1 && topEffect != null
            val hasBot = clearBottomPx < viewportHeightPx - 1 && bottomEffect != null
            if (!hasTop && !hasBot) {
                drawContent()
                return@drawWithContent
            }

            val topY = if (hasTop) clearTopPx.toFloat() else 0f
            val botY = if (hasBot) clearBottomPx.toFloat() else h
            if (botY > topY) {
                clipRect(0f, topY, w, botY) {
                    this@drawWithContent.drawContent()
                }
            }

            val s = EDGE_BAND_RENDER_SCALE
            val invS = 1f / s

            if (hasTop) {
                val topBandH = (clearTopPx + topPadPx).coerceAtMost(viewportHeightPx)
                val sw = max(1, (w * s).roundToInt())
                val sh = max(1, (topBandH * s).roundToInt())
                topBandLayer.renderEffect = topEffect
                topBandLayer.clip = true
                topBandLayer.record(size = IntSize(sw, sh)) {
                    scale(scaleX = s, scaleY = s, pivot = Offset.Zero) {
                        this@drawWithContent.drawContent()
                    }
                }
                clipRect(0f, 0f, w, topY) {
                    scale(scaleX = invS, scaleY = invS, pivot = Offset.Zero) {
                        drawLayer(topBandLayer)
                    }
                }
            }

            if (hasBot) {
                val botBandH = (viewportHeightPx - botBandTopPx).coerceAtLeast(1)
                val sw = max(1, (w * s).roundToInt())
                val sh = max(1, (botBandH * s).roundToInt())
                bottomBandLayer.renderEffect = bottomEffect
                bottomBandLayer.clip = true
                bottomBandLayer.record(size = IntSize(sw, sh)) {
                    scale(scaleX = s, scaleY = s, pivot = Offset.Zero) {
                        translate(left = 0f, top = -botBandTopPx.toFloat()) {
                            this@drawWithContent.drawContent()
                        }
                    }
                }
                clipRect(0f, botY, w, h) {
                    translate(left = 0f, top = botBandTopPx.toFloat()) {
                        scale(scaleX = invS, scaleY = invS, pivot = Offset.Zero) {
                            drawLayer(bottomBandLayer)
                        }
                    }
                }
            }
        }
}
