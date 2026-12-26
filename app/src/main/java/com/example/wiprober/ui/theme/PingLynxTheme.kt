package com.example.wiprober.ui.theme

import android.graphics.Color as AndroidColor
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.mapper.engine.HeatmapPalette
import com.example.wiprober.mapper.engine.UiThemeMode
import kotlin.math.abs
import kotlin.math.roundToInt

/** Extended semantic tokens for PingLynx industrial RF instruments, maps, and HUD overlays. */
@Immutable
data class PingLynxColors(
    val statusOk: Color,
    val statusWarn: Color,
    val statusError: Color,
    val canvasBg: Color,
    val canvasGrid: Color,
    val canvasGridMajor: Color,
    val hudScrim: Color,
    val hudBorder: Color,
    val walkPath: Color,
    val apPin: Color,
    val deadzoneStroke: Color,
    val anchorPin: Color,
    val diffGain: Color,
    val diffLoss: Color,
    val accentCyan: Color,
    val accentEmerald: Color,
    val isDark: Boolean,
    val heatmapPalette: HeatmapPalette
) {
    companion object {
        val BackgroundDark = Color(0xFF0B0F14)
        val SurfaceDark = Color(0xFF141B24)
        val CyanPrimary = Color(0xFF00E5FF)
        val EmeraldSecondary = Color(0xFF00E676)
        val AmberTertiary = Color(0xFFFFB300)
        val RedError = Color(0xFFFF5252)
    }
}

private val DarkIndustrialColorScheme = darkColorScheme(
    background = PingLynxColors.BackgroundDark,
    surface = PingLynxColors.BackgroundDark,
    surfaceContainerLow = Color(0xFF10161E),
    surfaceContainer = PingLynxColors.SurfaceDark,
    surfaceContainerHigh = Color(0xFF1B2430),
    surfaceVariant = Color(0xFF1A222E),
    onBackground = Color(0xFFE6EDF6),
    onSurface = Color(0xFFE6EDF6),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF283546),
    outlineVariant = Color(0xFF1E293B),
    primary = PingLynxColors.CyanPrimary,
    onPrimary = Color(0xFF041319),
    primaryContainer = Color(0xFF063844),
    onPrimaryContainer = Color(0xFFB2F5FF),
    secondary = PingLynxColors.EmeraldSecondary,
    onSecondary = Color(0xFF041A10),
    tertiary = PingLynxColors.AmberTertiary,
    onTertiary = Color(0xFF1C1302),
    error = PingLynxColors.RedError,
    onError = Color(0xFF240606)
)

private val LightHighContrastColorScheme = lightColorScheme(
    background = Color(0xFFF8FAFC),
    surface = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF1F5F9),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFE2E8F0),
    surfaceVariant = Color(0xFFE2E8F0),
    onBackground = Color(0xFF0A0F14),
    onSurface = Color(0xFF0A0F14),
    onSurfaceVariant = Color(0xFF334155),
    outline = Color(0xFF475569),
    outlineVariant = Color(0xFF94A3B8),
    primary = Color(0xFF007791),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE0F7FC),
    onPrimaryContainer = Color(0xFF003642),
    secondary = Color(0xFF007A3D),
    onSecondary = Color(0xFFFFFFFF),
    tertiary = Color(0xFFB45309),
    onTertiary = Color(0xFFFFFFFF),
    error = Color(0xFFB91C1C),
    onError = Color(0xFFFFFFFF)
)

private fun darkExtended(palette: HeatmapPalette) = PingLynxColors(
    statusOk = PingLynxColors.EmeraldSecondary,
    statusWarn = PingLynxColors.AmberTertiary,
    statusError = PingLynxColors.RedError,
    canvasBg = Color(0xFF090D12),
    canvasGrid = Color(0xFF16202C),
    canvasGridMajor = Color(0xFF243447),
    hudScrim = Color(0xD90B0F14),
    hudBorder = Color(0xFF283546),
    walkPath = PingLynxColors.CyanPrimary,
    apPin = Color(0xFFF8FAFC),
    deadzoneStroke = PingLynxColors.RedError,
    anchorPin = Color(0xFFA78BFA),
    diffGain = PingLynxColors.EmeraldSecondary,
    diffLoss = PingLynxColors.RedError,
    accentCyan = PingLynxColors.CyanPrimary,
    accentEmerald = PingLynxColors.EmeraldSecondary,
    isDark = true,
    heatmapPalette = palette
)

private fun lightExtended(palette: HeatmapPalette) = PingLynxColors(
    statusOk = Color(0xFF007A3D),
    statusWarn = Color(0xFFB45309),
    statusError = Color(0xFFB91C1C),
    canvasBg = Color(0xFFEEF2F6),
    canvasGrid = Color(0xFFCBD5E1),
    canvasGridMajor = Color(0xFF64748B),
    hudScrim = Color(0xEAFFFFFF),
    hudBorder = Color(0xFF475569),
    walkPath = Color(0xFF007791),
    apPin = Color(0xFF0A0F14),
    deadzoneStroke = Color(0xFFB91C1C),
    anchorPin = Color(0xFF6D28D9),
    diffGain = Color(0xFF007A3D),
    diffLoss = Color(0xFFB91C1C),
    accentCyan = Color(0xFF007791),
    accentEmerald = Color(0xFF007A3D),
    isDark = false,
    heatmapPalette = palette
)

val LocalPingLynxColors = staticCompositionLocalOf { darkExtended(HeatmapPalette.THERMAL) }

/** Tabular monospace numeral style preventing horizontal jitter on live RF telemetry. */
val MonoNumericStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontFeatureSettings = "tnum",
    fontWeight = FontWeight.Medium
)

val PingLynxShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

val PingLynxTypography = Typography(
    headlineSmall = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold, lineHeight = 28.sp, letterSpacing = (-0.2).sp),
    titleLarge = TextStyle(fontSize = 19.sp, fontWeight = FontWeight.SemiBold, lineHeight = 24.sp),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.1.sp),
    bodyLarge = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Normal, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Normal, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Normal, lineHeight = 16.sp),
    labelLarge = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.2.sp),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.2.sp),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.2.sp)
)

/** Unified RF color ramp (`-90..-30 dBm`) supporting daltonism-safe and outdoor high-contrast palettes. */
object RfColorRamp {
    const val MIN_DBM = -90.0
    const val MAX_DBM = -30.0

    private val thermalStops = arrayOf(
        intArrayOf(185, 28, 28),   // -90 dBm
        intArrayOf(234, 88, 12),   // -75 dBm
        intArrayOf(250, 204, 21),  // -60 dBm
        intArrayOf(34, 197, 94),   // -45 dBm
        intArrayOf(0, 229, 255)    // -30 dBm
    )
    // Perceptually uniform Viridis (daltonism-safe)
    private val viridisStops = arrayOf(
        intArrayOf(68, 1, 84),
        intArrayOf(59, 82, 139),
        intArrayOf(33, 145, 140),
        intArrayOf(94, 201, 98),
        intArrayOf(253, 231, 37)
    )
    private val turboStops = arrayOf(
        intArrayOf(48, 18, 59),
        intArrayOf(40, 188, 235),
        intArrayOf(164, 252, 60),
        intArrayOf(251, 126, 33),
        intArrayOf(122, 4, 3)
    )
    // Blue-White-Orange high-contrast ramp (daltonism + outdoor sunlight safe)
    private val highContrastStops = arrayOf(
        intArrayOf(15, 23, 42),
        intArrayOf(29, 78, 216),
        intArrayOf(56, 189, 248),
        intArrayOf(250, 204, 21),
        intArrayOf(234, 88, 12)
    )

    fun normalize(dbm: Double): Float =
        if (!dbm.isFinite()) 0f else ((dbm - MIN_DBM) / (MAX_DBM - MIN_DBM)).toFloat().coerceIn(0f, 1f)

    fun dbmToArgb(dbm: Double, palette: HeatmapPalette = HeatmapPalette.THERMAL, alpha: Int = 185): Int {
        if (!dbm.isFinite()) return AndroidColor.TRANSPARENT
        return normalizedToArgb(normalize(dbm), palette, alpha)
    }

    fun normalizedToArgb(t: Float, palette: HeatmapPalette = HeatmapPalette.THERMAL, alpha: Int = 185): Int {
        if (!t.isFinite()) return AndroidColor.TRANSPARENT
        val stops = stopsFor(palette)
        val clamped = t.coerceIn(0f, 1f)
        val scaled = clamped * (stops.size - 1)
        val idx = scaled.toInt().coerceIn(0, stops.size - 2)
        val frac = scaled - idx
        val a = stops[idx]
        val b = stops[idx + 1]
        return AndroidColor.argb(
            alpha.coerceIn(0, 255),
            lerp(a[0], b[0], frac),
            lerp(a[1], b[1], frac),
            lerp(a[2], b[2], frac)
        )
    }

    fun dbmToColor(dbm: Double, palette: HeatmapPalette = HeatmapPalette.THERMAL, alpha: Float = 1f): Color {
        if (!dbm.isFinite()) return Color.Transparent
        return Color(dbmToArgb(dbm, palette, (alpha.coerceIn(0f, 1f) * 255f).roundToInt()))
    }

    /** Diverging delta ramp for side-by-side survey diffs (`-15 dB` red, `0 dB` faint slate, `+15 dB` emerald). */
    fun deltaDbmToArgb(deltaDbm: Float, alpha: Int = 185): Int {
        if (!deltaDbm.isFinite()) return AndroidColor.TRANSPARENT
        val norm = (deltaDbm / 15f).coerceIn(-1f, 1f)
        val mag = abs(norm)
        val outA = (alpha.coerceIn(0, 255) * (0.2f + 0.8f * mag)).roundToInt().coerceIn(0, 255)
        return if (norm >= 0f) {
            AndroidColor.argb(outA, lerp(148, 0, norm), lerp(163, 230, norm), lerp(184, 118, norm))
        } else {
            val k = -norm
            AndroidColor.argb(outA, lerp(148, 255, k), lerp(163, 82, k), lerp(184, 82, k))
        }
    }

    fun gradientStops(palette: HeatmapPalette): List<Color> =
        stopsFor(palette).map { rgb -> Color(rgb[0], rgb[1], rgb[2]) }

    fun qualityLabel(dbm: Int): String = when {
        dbm >= -55 -> "Excellent"
        dbm >= -67 -> "Bon"
        dbm >= -75 -> "Moyen"
        dbm >= -85 -> "Faible"
        else -> "Zone morte"
    }

    private fun stopsFor(palette: HeatmapPalette): Array<IntArray> = when (palette) {
        HeatmapPalette.THERMAL -> thermalStops
        HeatmapPalette.VIRIDIS -> viridisStops
        HeatmapPalette.TURBO -> turboStops
        HeatmapPalette.HIGH_CONTRAST -> highContrastStops
    }

    private fun lerp(s: Int, e: Int, t: Float): Int =
        (s + (e - s) * t).roundToInt().coerceIn(0, 255)
}

object PingLynxThemeTokens {
    val colors: PingLynxColors
        @Composable
        @ReadOnlyComposable
        get() = LocalPingLynxColors.current

    val shapes: Shapes
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.shapes

    val typography: Typography
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.typography
}

/** Root Compose Material 3 theme switching between Dark Industrial and Light High Contrast. */
@Composable
fun PingLynxTheme(
    themeMode: UiThemeMode = UiThemeMode.DARK,
    heatmapPalette: HeatmapPalette = HeatmapPalette.THERMAL,
    content: @Composable () -> Unit
) {
    val useDark = when (themeMode) {
        UiThemeMode.DARK -> true
        UiThemeMode.LIGHT -> false
        UiThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val scheme = if (useDark) DarkIndustrialColorScheme else LightHighContrastColorScheme
    val extended = if (useDark) darkExtended(heatmapPalette) else lightExtended(heatmapPalette)
    CompositionLocalProvider(LocalPingLynxColors provides extended) {
        MaterialTheme(
            colorScheme = scheme,
            shapes = PingLynxShapes,
            typography = PingLynxTypography,
            content = content
        )
    }
}
