package com.linas.zxys.ui.kit

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.linas.zxys.theme.ZxTheme

const val CARD_FOCUS_SCALE = 1.12f
const val BUTTON_FOCUS_SCALE = 1.10f
const val PRESS_SCALE = 0.97f

/** 0.4.32：焦点框琥珀色（风格 A 夜幕琥珀）。和「选中」的紫蓝底分开：紫蓝 = 选中了哪个，琥珀框 = 遥控光标在哪。 */
val ZxFocusAmber = Color(0xFFFFB627)

/**
 * 0.4.32：遥控 / 键盘焦点记录（弹窗关掉后把焦点送回弹窗前那一项）。
 * 每个 [zxFocusable] 获得焦点时登记自己的 FocusRequester，离开组合时注销。
 */
object FocusMemory {
    var last: FocusRequester? = null
        internal set
}

/**
 * 焦点框几何（纯数，单测锁住）：框画在控件外面，深色衬边贴着控件，琥珀框在衬边外。
 * 返回（内衬起点, 内衬宽, 琥珀起点, 琥珀宽），单位 dp。
 */
object FocusRingSpec {
    const val DARK_GAP = 0f
    const val DARK_WIDTH = 2.5f
    const val AMBER_GAP = 2.5f
    const val AMBER_WIDTH = 4f
    /** 框最外沿离控件边的距离（dp）：滚动留边、行内上下边距至少要这么多。 */
    const val OUTER = AMBER_GAP + AMBER_WIDTH
    /** 焦点时盖在控件上的提亮（白色透明度）。 */
    const val BRIGHTEN = 0.10f
    /** 遥控焦点框一直画（不受「焦点描边」开关影响）；鼠标悬停才看开关。 */
    fun showRing(focused: Boolean, hovered: Boolean, hoverOutlinePref: Boolean): Boolean = focused || (hovered && hoverOutlinePref)
}

/**
 * 0.4.32：列表稳定 key。以前 key 带下标（"$i:id"），流式出结果 / 先到先显示时前面插进一条，后面每条 key 都变，
 * 遥控正停着的那张卡被当成删了，焦点直接丢。改成「内容 key + 同名序号」：重复的（同一条出现两次，12.19 撞 key 闪退）
 * 追加 #2、#3，其余不随位置变。
 */
object FocusKeys {
    fun dedup(bases: List<String>): List<String> {
        val seen = HashMap<String, Int>()
        return bases.map { b ->
            val n = (seen[b] ?: 0) + 1
            seen[b] = n
            if (n == 1) b else "$b#$n"
        }
    }
}

/** 在控件外面画一圈 [shape] 同形的描边（gap = 离控件边的距离，width = 线宽，px）。 */
private fun DrawScope.ringOutside(shape: Shape, gap: Float, width: Float, color: Color) {
    val inset = gap + width / 2f
    val outline = shape.createOutline(Size(size.width + inset * 2f, size.height + inset * 2f), layoutDirection, this)
    translate(-inset, -inset) { drawOutline(outline, color, style = Stroke(width)) }
}

/**
 * 0.4.32：统一焦点框（轻提亮 + 深色衬边 + 琥珀粗框，画在控件外面）。[zxFocusable] 自己会画；
 * 不走真焦点的「虚拟光标」（播放页胶囊行 pillSel）直接用这个，样子一样。
 */
fun Modifier.zxFocusRing(shape: Shape, show: Boolean): Modifier =
    if (!show) this else this.drawWithContent {
        drawContent()
        // 轻提亮 + 外圈：深色衬边（亮海报上也分得出）+ 琥珀粗框（暗背景上一眼看到）
        drawOutline(shape.createOutline(size, layoutDirection, this), Color.White.copy(alpha = FocusRingSpec.BRIGHTEN))
        ringOutside(shape, FocusRingSpec.DARK_GAP.dp.toPx(), FocusRingSpec.DARK_WIDTH.dp.toPx(), Color.Black.copy(alpha = 0.62f))
        ringOutside(shape, FocusRingSpec.AMBER_GAP.dp.toPx(), FocusRingSpec.AMBER_WIDTH.dp.toPx(), ZxFocusAmber)
    }

/**
 * 方案六·TV 焦点：卡片 1.12 / 按钮 1.10，弹簧约 180ms；投影柔光。
 * 0.4.32（用户：电视光标总不知道在哪）：遥控焦点统一画「深色衬边 + 琥珀粗框」在控件外面 + 轻提亮——
 * 暗背景上看琥珀，亮海报上看深色衬边，所有走 zxFocusable 的控件都一样；以前是 2.5dp 白边（亮海报上看不出、设置可关）。
 * 手机按下 0.97 回弹；电脑鼠标悬停 = 放大 + 框（悬停框跟「焦点描边」开关）。
 * [onHighlight] 回传“是否高亮”（片名变琥珀、背景大图换成焦点影片）。
 */
@OptIn(ExperimentalComposeUiApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
fun Modifier.zxFocusable(
    shape: Shape,
    onClick: () -> Unit,
    focusScale: Float = BUTTON_FOCUS_SCALE,
    focusRequester: FocusRequester? = null,
    glow: Boolean = true,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onHighlight: ((Boolean) -> Unit)? = null,
): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val lit = focused || hovered
    val hl by rememberUpdatedState(onHighlight)
    LaunchedEffect(lit) { hl?.invoke(lit) }
    // 0.4.32：每个可聚焦项都带一个 FocusRequester（调用方给了就用它），获得焦点时登记，弹窗关掉能送回来
    val fr = focusRequester ?: remember { FocusRequester() }
    LaunchedEffect(focused) { if (focused) FocusMemory.last = fr }
    DisposableEffect(fr) { onDispose { if (FocusMemory.last === fr) FocusMemory.last = null } }
    val scale by animateFloatAsState(
        targetValue = when {
            pressed -> PRESS_SCALE
            lit -> focusScale
            else -> 1f
        },
        // 约 180ms 落定、轻微回弹
        animationSpec = if (PerfFlags.animations) spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow * 2.4f) else snap(),
        label = "zxFocusScale",
    )
    val ring = FocusRingSpec.showRing(focused, hovered, ZxTheme.prefs.focusOutline)
    this
        .zIndex(if (lit) 2f else 0f)
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .then(
            if (lit && glow && PerfFlags.shadows) Modifier
                .shadow(30.dp, shape, clip = false, ambientColor = Color.Black, spotColor = Color.Black)
                .shadow(22.dp, shape, clip = false, ambientColor = Color.White.copy(alpha = 0.55f), spotColor = Color.White.copy(alpha = 0.55f))
            else Modifier
        )
        .zxFocusRing(shape, ring)
        .focusRequester(fr)
        .hoverable(source)
        .then(
            if (onLongClick != null) Modifier.combinedClickable(
                interactionSource = source, indication = null, enabled = enabled,
                onLongClick = onLongClick, onClick = onClick
            ) else Modifier.clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
        )
}
