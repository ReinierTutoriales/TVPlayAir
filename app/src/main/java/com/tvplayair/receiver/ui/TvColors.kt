package com.tvplayair.receiver.ui

import androidx.compose.ui.graphics.Color
import androidx.tv.material3.darkColorScheme

/** Neutral grays without a tint, so that the content sets the color. White marks the focus. */
internal val TvColors = darkColorScheme(
    primary = Color(0xFF5BD690),
    onPrimary = Color(0xFF00391C),
    surface = Color(0xFF17181B),
    onSurface = Color(0xFFF5F5F7),
    surfaceVariant = Color(0xFF2A2B30),
    onSurfaceVariant = Color(0xFFABADB5),
    inverseSurface = Color(0xFFF5F5F7),
    inverseOnSurface = Color(0xFF17181B),
    border = Color(0xFF6E7078)
)
