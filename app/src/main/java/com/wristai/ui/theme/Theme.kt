package com.wristai.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme

@Immutable
data class Palette(
    val name: String,
    val accent: Color,
    val gradient: List<Color>,
    /** 用户气泡底色 */
    val userBubble: Color,
    /** 卡片 / 列表项底色 */
    val surface: Color,
    val background: Color = Color.Black,
)

val Palettes = listOf(
    Palette("星空蓝", Color(0xFF8AB4F8), listOf(Color(0xFF4F7CFF), Color(0xFF9B5CFF)), Color(0xFF1E3A6E), Color(0xFF181B22)),
    Palette("薄荷绿", Color(0xFF7FE0C4), listOf(Color(0xFF13B98A), Color(0xFF2FC4D4)), Color(0xFF14463C), Color(0xFF151D1B)),
    Palette("暖阳橙", Color(0xFFFFB27A), listOf(Color(0xFFFF7A45), Color(0xFFFFC145)), Color(0xFF5A3016), Color(0xFF1E1914)),
    Palette("樱花粉", Color(0xFFF7A1C4), listOf(Color(0xFFE94E8B), Color(0xFFB45CE6)), Color(0xFF5A1F3D), Color(0xFF1F161B)),
    Palette("极简灰", Color(0xFFE0E0E0), listOf(Color(0xFF9E9E9E), Color(0xFFE0E0E0)), Color(0xFF333333), Color(0xFF1A1A1A)),
    Palette("高对比", Color(0xFFFFEB3B), listOf(Color(0xFFFFEB3B), Color(0xFFFFFFFF)), Color(0xFF3D3A00), Color(0xFF121212)),
)

val LocalPalette = staticCompositionLocalOf { Palettes[0] }
val LocalAccentBrush = staticCompositionLocalOf<Brush> { Brush.linearGradient(Palettes[0].gradient) }

object WColors {
    val textDim = Color(0xFF9AA0A6)
    val textFaint = Color(0xFF6B7075)
    val error = Color(0xFFF28B82)
    val divider = Color(0x22FFFFFF)
}

@Composable
fun WristTheme(paletteIndex: Int, fontScale: Float, content: @Composable () -> Unit) {
    val p = Palettes[paletteIndex.coerceIn(0, Palettes.size - 1)]
    // 主题对象记忆化：每次重组都新建会让整棵树判定主题变化而全部重组
    val colors = remember(p) {
        Colors(
            primary = p.accent,
            primaryVariant = p.accent,
            secondary = p.accent,
            secondaryVariant = p.accent,
            background = p.background,
            surface = p.surface,
            error = WColors.error,
            onPrimary = Color.Black,
            onSecondary = Color.Black,
            onBackground = Color.White,
            onSurface = Color.White,
            onSurfaceVariant = WColors.textDim,
            onError = Color.Black,
        )
    }
    val brush = remember(p) { Brush.linearGradient(p.gradient) }
    val base = LocalDensity.current
    val density = remember(base, fontScale) { Density(base.density, base.fontScale * fontScale) }
    MaterialTheme(colors = colors) {
        CompositionLocalProvider(
            LocalPalette provides p,
            LocalAccentBrush provides brush,
            LocalDensity provides density,
            content = content,
        )
    }
}
