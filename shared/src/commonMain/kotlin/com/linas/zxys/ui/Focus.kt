package com.linas.zxys.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.hoverable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.linas.zxys.theme.ZxTheme

const val FOCUS_SCALE = 1.08f
const val PRESS_SCALE = 0.97f

/**
 * TV/桌面焦点效果：获得焦点（遥控器）或鼠标悬停 → 放大 1.08 + 琥珀描边 + 投影；
 * 手机按下 → 0.97 回弹。约 180ms。
 * [onFocus] 回传「是否处于高亮」，给外层做片名变色等。
 */
fun Modifier.zxFocusable(
    shape: Shape,
    onClick: () -> Unit,
    focusScale: Float = FOCUS_SCALE,
    onHighlight: ((Boolean) -> Unit)? = null,
): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val lit = focused || hovered
    androidx.compose.runtime.LaunchedEffect(lit) { onHighlight?.invoke(lit) }
    val scale by animateFloatAsState(
        targetValue = when {
            pressed -> PRESS_SCALE
            lit -> focusScale
            else -> 1f
        },
        animationSpec = tween(180),
        label = "zxFocusScale",
    )
    val accent = ZxTheme.colors.accent
    this
        .zIndex(if (lit) 1f else 0f)
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .then(if (lit) Modifier.shadow(18.dp, shape, clip = false) else Modifier)
        .then(if (lit) Modifier.border(3.dp, accent, shape) else Modifier)
        .hoverable(source)
        .clickable(interactionSource = source, indication = null, onClick = onClick)
}

@Composable
fun rememberHighlight() = remember { androidx.compose.runtime.mutableStateOf(false) }
