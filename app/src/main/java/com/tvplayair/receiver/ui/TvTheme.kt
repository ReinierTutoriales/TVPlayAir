package com.tvplayair.receiver.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme
import com.tvplayair.receiver.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** The dark baseline colors of Material 3 on neutral surfaces. The primary color marks the focus. */
private val TvColors = darkColorScheme(
    primary = Color(0xFFA8C7FA),
    onPrimary = Color(0xFF062E6F),
    primaryContainer = Color(0xFF0842A0),
    onPrimaryContainer = Color(0xFFD3E3FD),
    secondaryContainer = Color(0xFF004A77),
    onSecondaryContainer = Color(0xFFC2E7FF),
    tertiary = Color(0xFF6DD58C),
    onTertiary = Color(0xFF0A3818),
    tertiaryContainer = Color(0xFF0F5223),
    onTertiaryContainer = Color(0xFFC4EED0),
    error = Color(0xFFFFB074),
    errorContainer = Color(0xFF5C3310),
    onErrorContainer = Color(0xFFFFDCC2),
    background = Color(0xFF0B0C0E),
    onBackground = Color(0xFFE3E3E3),
    surface = Color(0xFF131416),
    onSurface = Color(0xFFE3E3E3),
    surfaceVariant = Color(0xFF26282B),
    onSurfaceVariant = Color(0xFFC4C7C5),
    border = Color(0xFF8E918F)
)

/** Letters that this font lacks come from the fonts of the TV. */
private val GoogleSansFlex = FontFamily(
    Font(R.font.google_sans_flex_regular, FontWeight.Normal),
    Font(R.font.google_sans_flex_medium, FontWeight.Medium),
    Font(R.font.google_sans_flex_bold, FontWeight.Bold)
)

private val TvTypography = Typography().run {
    fun TextStyle.google() = copy(fontFamily = GoogleSansFlex)
    copy(
        displayLarge = displayLarge.google(),
        displayMedium = displayMedium.google(),
        displaySmall = displaySmall.google(),
        headlineLarge = headlineLarge.google(),
        headlineMedium = headlineMedium.google(),
        headlineSmall = headlineSmall.google(),
        titleLarge = titleLarge.google(),
        titleMedium = titleMedium.google(),
        titleSmall = titleSmall.google(),
        bodyLarge = bodyLarge.google(),
        bodyMedium = bodyMedium.google(),
        bodySmall = bodySmall.google(),
        labelLarge = labelLarge.google(),
        labelMedium = labelMedium.google(),
        labelSmall = labelSmall.google()
    )
}

@Composable
internal fun TvTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = TvColors, typography = TvTypography, content = content)
}

/** Color of the focused control and of the progress line. On the music screen it comes from the cover. */
internal val LocalAccent = compositionLocalOf { TvColors.primary }
internal val OnAccent = Color(0xFF17181B)

/** The round shape with soft waves of Material 3 Expressive. */
internal object CookieShape : Shape {
    private const val WAVES = 9
    private const val DEPTH = 0.045f
    private const val STEPS = 180

    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val radius = min(size.width, size.height) / 2 / (1 + DEPTH)
        val path = Path()
        for (step in 0 until STEPS) {
            val angle = 2 * PI * step / STEPS
            val distance = radius * (1 + DEPTH * cos(WAVES * angle)).toFloat()
            val x = size.width / 2 + distance * sin(angle).toFloat()
            val y = size.height / 2 - distance * cos(angle).toFloat()
            if (step == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        return Outline.Generic(path)
    }
}
