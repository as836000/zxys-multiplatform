package com.linas.zxys.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 风格 A「夜幕琥珀」—— 取自 work/mock/base.css 的 :root 变量。 */
@Immutable
data class ZxColors(
    val bg: Color = Color(0xFF0A0B0F),
    val bg2: Color = Color(0xFF12141B),
    val surface: Color = Color.White.copy(alpha = 0.06f),
    val surface2: Color = Color.White.copy(alpha = 0.10f),
    val line: Color = Color.White.copy(alpha = 0.10f),
    val text: Color = Color(0xFFF4F1EA),
    val text2: Color = Color(0xFFF4F1EA).copy(alpha = 0.66f),
    val text3: Color = Color(0xFFF4F1EA).copy(alpha = 0.50f), // 0.2.8：0.42 → 0.50，小字对比度不够
    val accent: Color = Color(0xFFE9B872),
    val accent2: Color = Color(0xFFF3D3A1),
    val accentInk: Color = Color(0xFF1A1206),
    val focus: Color = Color.White,
    val glass: Color = Color(0xFF14161E).copy(alpha = 0.55f),
) {
    /** .btn.primary 的香槟金渐变（上浅下深） */
    val accentGradient: Brush get() = Brush.verticalGradient(listOf(accent2, accent))
}

@Immutable
data class ZxShapes(
    val radius: Dp = 14.dp,
    val radiusL: Dp = 22.dp,
)

val LocalZxColors = staticCompositionLocalOf { ZxColors() }
val LocalZxShapes = staticCompositionLocalOf { ZxShapes() }

object ZxTheme {
    val colors: ZxColors @Composable get() = LocalZxColors.current
    val shapes: ZxShapes @Composable get() = LocalZxShapes.current
    val prefs: ZxUiPrefs @Composable get() = LocalZxUiPrefs.current
}

/** 界面偏好（设置页）：焦点细白描边开关（关掉就是 fix12 的纯放大+柔光）。 */
@Immutable
data class ZxUiPrefs(val focusOutline: Boolean = true)

val LocalZxUiPrefs = staticCompositionLocalOf { ZxUiPrefs() }

@Composable
fun ZxysTheme(prefs: ZxUiPrefs = ZxUiPrefs(), content: @Composable () -> Unit) {
    val c = ZxColors()
    val scheme = darkColorScheme(
        primary = c.accent,
        onPrimary = c.accentInk,
        secondary = c.accent2,
        onSecondary = c.accentInk,
        background = c.bg,
        onBackground = c.text,
        surface = c.bg2,
        onSurface = c.text,
        surfaceVariant = Color(0xFF1A1C24),
        onSurfaceVariant = c.text2,
        outline = c.line,
    )
    androidx.compose.runtime.CompositionLocalProvider(
        LocalZxColors provides c,
        LocalZxShapes provides ZxShapes(),
        LocalZxUiPrefs provides prefs,
    ) {
        val family = zxFontFamily()
        MaterialTheme(colorScheme = scheme, typography = zxTypography(family)) {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.material3.LocalTextStyle provides androidx.compose.ui.text.TextStyle(fontFamily = family, color = c.text),
                content = content
            )
        }
    }
}
