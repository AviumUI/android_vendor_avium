// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

val ExpressiveShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

object StatusPalette {
    @Composable
    fun healthyContainer(): Color = MaterialTheme.colorScheme.primaryContainer

    @Composable
    fun healthyContent(): Color = MaterialTheme.colorScheme.onPrimaryContainer

    @Composable
    fun warningContainer(): Color = MaterialTheme.colorScheme.tertiaryContainer

    @Composable
    fun warningContent(): Color = MaterialTheme.colorScheme.onTertiaryContainer

    @Composable
    fun dangerContainer(): Color = MaterialTheme.colorScheme.errorContainer

    @Composable
    fun dangerContent(): Color = MaterialTheme.colorScheme.onErrorContainer

    @Composable
    fun neutralContainer(): Color = MaterialTheme.colorScheme.surfaceContainerHighest

    @Composable
    fun neutralContent(): Color = MaterialTheme.colorScheme.onSurfaceVariant
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MountManagerTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> darkColorScheme()
        else -> lightColorScheme()
    }

    MaterialExpressiveTheme(
        colorScheme = colorScheme,
        shapes = ExpressiveShapes,
        motionScheme = MotionScheme.expressive(),
    ) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
            content()
        }
    }
}
