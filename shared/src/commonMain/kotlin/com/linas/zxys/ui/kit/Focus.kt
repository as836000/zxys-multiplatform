package com.linas.zxys.ui.kit

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.foundation.border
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
import androidx.compose.ui.draw.shadow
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

/**
 * 方案六·TV 焦点：卡片 1.12 / 按钮 1.10，弹簧约 180ms；白色柔光 + 投影；细白描边（设置里可关，
 * 关掉就是 fix12 的纯放大+柔光）。手机按下 0.97 回弹；电脑鼠标悬停 = 焦点效果。
 * [onHighlight] 回传“是否高亮”（片名变金色、背景大图换成焦点影片）。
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
    val outline = ZxTheme.prefs.focusOutline
    this
        .zIndex(if (lit) 2f else 0f)
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .then(
            if (lit && glow && PerfFlags.shadows) Modifier
                .shadow(30.dp, shape, clip = false, ambientColor = Color.Black, spotColor = Color.Black)
                .shadow(22.dp, shape, clip = false, ambientColor = Color.White.copy(alpha = 0.55f), spotColor = Color.White.copy(alpha = 0.55f))
            else Modifier
        )
        .then(if (lit && outline) Modifier.border(2.5.dp, Color.White.copy(alpha = 0.95f), shape) else Modifier)
        .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
        .hoverable(source)
        .then(
            if (onLongClick != null) Modifier.combinedClickable(
                interactionSource = source, indication = null, enabled = enabled,
                onLongClick = onLongClick, onClick = onClick
            ) else Modifier.clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
        )
}
