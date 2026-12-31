package com.linas.zxys.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 0.2.8：全局统一的「液态玻璃」（风格 A 夜幕琥珀）。所有卡片 / 导航栏 / 弹窗 / 播放器控制条 / 设置项都走这里，
 * 改一处全 App 生效。
 *
 * 做法（每层都是纯渐变 + 描边，不读背景、不离屏渲染）：
 *  1. 底：深墨蓝玻璃，上略透下略实（[GlassLevel] 控制厚度）；
 *  2. 高光：上半部一层白色柔光，像玻璃顶面的反光；
 *  3. 琥珀回光：右下角一抹暖金，呼应主色；
 *  4. 边：左上亮、右下带金的渐变细边（「液态」边缘的折光感）。
 *
 * 为什么不做真模糊：Compose 多平台没有现成的背景模糊（backdrop blur），安卓 12 以下（含 API 25 的老盒子）
 * 也没有 RenderEffect；离屏模糊在低端盒子上很吃 GPU。所以统一用「半透明 + 高光 + 渐变描边」这一档，
 * 四端一致、API 23 起都安全。以后要上真模糊，只改这个文件。
 */
enum class GlassLevel(val fill: Float) {
    /** 轻：角标、未选胶囊、选集格子等小元素 */
    Clear(0.48f),
    /** 常规：卡片、设置项、按钮 */
    Regular(0.68f),
    /** 厚：导航栏、弹窗、侧面板、提示胶囊（压在画面上，要读得清字） */
    Thick(0.88f),
}

private val GlassTop = Color(0xFF2A303B)
private val GlassBottom = Color(0xFF171C26)
private val Amber = Color(0xFF7A7CF0) // 0.4.20：玻璃回光改紫蓝（原琥珀）

/** 底色 + 高光 + 琥珀回光（不含描边）。 */
fun Modifier.glassFill(level: GlassLevel = GlassLevel.Regular, alpha: Float = level.fill): Modifier {
    val a = alpha.coerceIn(0f, 1f)
    if (!PerfFlags.glass) return this.background(GlassBottom.copy(alpha = (a + 0.04f).coerceAtMost(1f)))
    return this
        .background(Brush.verticalGradient(listOf(GlassTop.copy(alpha = a * 0.9f), GlassBottom.copy(alpha = (a + 0.08f).coerceAtMost(1f)))))
        .background(Brush.verticalGradient(0f to Color.White.copy(alpha = 0.07f), 0.42f to Color.White.copy(alpha = 0.018f), 0.55f to Color.Transparent))
        .background(Brush.linearGradient(0.55f to Color.Transparent, 1f to Amber.copy(alpha = 0.05f)))
}

/** 玻璃边：左上亮白、中段淡、右下琥珀。[strong] 用在需要更清楚轮廓的地方（弹窗、导航栏）。 */
/**
 * 12-31：卡片 / 玻璃描边统一档位（以前各处 alpha 不一、光晕偏重）。所有玻璃边只走这里：
 * 普通卡片 RIM，弹窗 / 导航等厚玻璃 RIM_STRONG，线宽一律 1dp。
 */
object GlassSpec {
    const val RIM = 0.22f
    const val RIM_STRONG = 0.32f
    const val RIM_MID = 0.05f
    const val RIM_TAIL = 0.16f
    const val RIM_TAIL_STRONG = 0.24f
    val rimWidth: Dp = 1.dp
    val cardRadius: Dp = 22.dp
}

/** 统一卡片面：液态玻璃 + 统一描边（新代码用它，别再手拼 background + border）。 */
fun Modifier.zxCard(shape: Shape = RoundedCornerShape(GlassSpec.cardRadius), level: GlassLevel = GlassLevel.Regular): Modifier =
    liquidGlass(shape, level)

fun Modifier.glassRim(shape: Shape, width: Dp = GlassSpec.rimWidth, strong: Boolean = false): Modifier =
    this.border(
        width,
        Brush.linearGradient(
            0f to Color.White.copy(alpha = if (strong) GlassSpec.RIM_STRONG else GlassSpec.RIM),
            0.45f to Color.White.copy(alpha = GlassSpec.RIM_MID),
            1f to Amber.copy(alpha = if (strong) GlassSpec.RIM_TAIL_STRONG else GlassSpec.RIM_TAIL),
        ),
        shape
    )

/** 液态玻璃面：裁形 + 底 + 高光 + 渐变边。 */
fun Modifier.liquidGlass(
    shape: Shape = RoundedCornerShape(22.dp),
    level: GlassLevel = GlassLevel.Regular,
    alpha: Float = level.fill,
    rim: Boolean = true,
): Modifier = this.clip(shape).glassFill(level, alpha).then(if (rim) Modifier.glassRim(shape, strong = level == GlassLevel.Thick) else Modifier)

/** 旧接口（2b 起各处在用）：等同 [liquidGlass]，alpha 按原值。 */
fun Modifier.glass(shape: Shape = RoundedCornerShape(22.dp), alpha: Float = 0.72f): Modifier =
    liquidGlass(shape, if (alpha >= 0.8f) GlassLevel.Thick else GlassLevel.Regular, alpha)

/** 选中态的玻璃：暖白实底（字用深色），和未选的玻璃区分开。 */
fun Modifier.glassSelected(shape: Shape, color: Color): Modifier =
    this.clip(shape).background(Brush.verticalGradient(listOf(color, color.copy(alpha = 0.88f)))).glassRim(shape)
