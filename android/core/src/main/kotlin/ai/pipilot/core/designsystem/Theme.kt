package ai.pipilot.core.designsystem

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * PiPilot design tokens (dark-first infrastructure console). Every colour in the app comes from here;
 * screens must not declare their own. Names mirror the design spec:
 * background=bg-primary, sidebar=bg-sidebar, surface=bg-panel, surfaceRaised=bg-panel-hover.
 */
@Immutable
data class PiColors(
    val background: Color = Color(0xFF000000),
    val backgroundAlt: Color = Color(0xFF07080A),
    val sidebar: Color = Color(0xFF000000),
    val surface: Color = Color(0xFF0C0E11),
    val surfaceRaised: Color = Color(0xFF15181D),
    val outline: Color = Color(0xFF2A2F37),
    val outlineSubtle: Color = Color(0xFF1C2026),
    val textPrimary: Color = Color(0xFFF0F3F7),
    val textSecondary: Color = Color(0xFFA4ADBA),
    val textMuted: Color = Color(0xFF717D8D),
    /** Cyan: active / selected elements, live data. */
    val accent: Color = Color(0xFF36B9D8),
    /** Blue: primary actions. */
    val accentBlue: Color = Color(0xFF2478D4),
    val accentBlueHover: Color = Color(0xFF318DE9),
    val healthy: Color = Color(0xFF35B879),
    val warning: Color = Color(0xFFE7A63B),
    val critical: Color = Color(0xFFE45B63),
    val info: Color = Color(0xFF4A9DE0),
    /** Terminal / log canvas, darker than the page. */
    val console: Color = Color(0xFF000000),
)

/** Shape and layout tokens. Minimal rounding per the console design language. */
object PiDims {
    val radiusSm = 4.dp
    val radiusMd = 6.dp
    val gap = 8.dp
    val gapLg = 12.dp
    val panelPadding = 12.dp
    val pagePadding = 16.dp
    val sidebarWidth = 250.dp
    val sidebarCollapsed = 56.dp
    val headerHeight = 58.dp
    val statusBarHeight = 28.dp
    /** Width at which the sidebar becomes permanent instead of a drawer. */
    val sidebarBreakpoint = 840.dp
}

val LocalPiColors = staticCompositionLocalOf { PiColors() }

object PiTheme {
    val colors: PiColors @Composable get() = LocalPiColors.current
}

private val Mono = FontFamily.Monospace

private val PiTypography = Typography(
    headlineSmall = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 22.sp, letterSpacing = 0.sp),
    titleLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 20.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
    titleSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 13.sp, letterSpacing = 0.2.sp),
    bodyLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodyMedium = TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.Medium, fontSize = 13.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 11.sp, letterSpacing = 0.6.sp),
    labelSmall = TextStyle(fontSize = 11.sp, letterSpacing = 0.4.sp),
)

private val PiShapes = androidx.compose.material3.Shapes(
    extraSmall = androidx.compose.foundation.shape.RoundedCornerShape(PiDims.radiusSm),
    small = androidx.compose.foundation.shape.RoundedCornerShape(PiDims.radiusSm),
    medium = androidx.compose.foundation.shape.RoundedCornerShape(PiDims.radiusMd),
    large = androidx.compose.foundation.shape.RoundedCornerShape(PiDims.radiusMd),
    extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(PiDims.radiusMd),
)

/** Monospace style for metrics, IDs, logs and terminal output. */
val MonoStyle = TextStyle(fontFamily = Mono, fontSize = 12.sp, lineHeight = 16.sp)
val MetricStyle = TextStyle(fontFamily = Mono, fontWeight = FontWeight.SemiBold, fontSize = 26.sp)

@Composable
fun PiPilotTheme(content: @Composable () -> Unit) {
    val c = PiColors()
    val scheme = darkColorScheme(
        primary = c.accentBlue,
        onPrimary = Color.White,
        secondary = c.accent,
        onSecondary = Color(0xFF00222A),
        background = c.background,
        onBackground = c.textPrimary,
        surface = c.surface,
        onSurface = c.textPrimary,
        surfaceVariant = c.surfaceRaised,
        onSurfaceVariant = c.textSecondary,
        surfaceContainer = c.surface,
        surfaceContainerHighest = c.surfaceRaised,
        primaryContainer = c.accentBlue,
        onPrimaryContainer = Color.White,
        surfaceContainerHigh = c.surfaceRaised,
        surfaceContainerLow = c.backgroundAlt,
        outline = c.outline,
        outlineVariant = c.outlineSubtle,
        error = c.critical,
        onError = Color.White,
    )
    androidx.compose.runtime.CompositionLocalProvider(LocalPiColors provides c) {
        MaterialTheme(colorScheme = scheme, typography = PiTypography, shapes = PiShapes, content = content)
    }
}
