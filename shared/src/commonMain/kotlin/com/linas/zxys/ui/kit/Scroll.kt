package com.linas.zxys.ui.kit

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

/*
 * 0.2.8：滚动手感统一。
 *  - 手机甩动（fling）：初速打 7 折并封顶，长列表不再“一甩飞出去好几屏”；
 *  - 鼠标滚轮 / 触控板（蓝叠、桌面）：每格固定步长 + 短动画；纵向滚轮由外层列表接住，横向行不再抢纵向滚轮；
 *  - TV 焦点滚动（bringIntoView）：安卓 TV 上 Compose 默认是「焦点钉在 30% 处、125ms 快速跳」，横向行每按一下都整行猛跳。
 *    改成「看得见就不动、要动就留边距、300ms 缓动」；首页纵向行改成「整行对齐到顶」，一次一行、位置固定。
 */

/** 温和的甩动：初速 ×0.7，封顶 [maxDpPerSec]。 */
@Composable
fun rememberZxFling(maxDpPerSec: Dp = 2600.dp): FlingBehavior {
    val base = ScrollableDefaults.flingBehavior()
    val cap = with(LocalDensity.current) { maxDpPerSec.toPx() }
    return remember(base, cap) {
        object : FlingBehavior {
            override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
                val v = (initialVelocity * 0.7f).let { if (abs(it) > cap) cap * sign(it) else it }
                val scope = this
                return with(base) { scope.performFling(v) }
            }
        }
    }
}

/**
 * 滚轮 / 触控板：在 Initial 阶段接住纵向滚轮事件（子级横向行拿不到），按 [step] 一格平滑滚动。
 * 触控板的小数增量直接按比例滚（不做动画，跟手）。
 */
fun Modifier.gentleWheel(state: ScrollableState, step: Dp = 56.dp): Modifier = composed {
    val px = with(LocalDensity.current) { step.toPx() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    this.pointerInput(state) {
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                if (e.type != PointerEventType.Scroll) continue
                var d = Offset.Zero
                e.changes.forEach { d += it.scrollDelta }
                if (d.y == 0f || abs(d.y) < abs(d.x)) continue
                e.changes.forEach { it.consume() }
                val dy = d.y.coerceIn(-3f, 3f) * px
                scope.launch {
                    try {
                        if (abs(d.y) >= 1f) state.animateScrollBy(dy, tween(170, easing = FastOutSlowInEasing))
                        else state.scrollBy(dy)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }
}

/**
 * TV / 桌面焦点滚动。
 * [pinTop]=false：焦点项已经完整可见（含 [marginDp] 边距）就不滚，否则只滚到刚好露出边距（横向行、网格、设置页）。
 * [pinTop]=true：把焦点项顶端对齐到 [marginDp]（首页纵向行：一次一行，位置固定，不忽上忽下）。
 */
@OptIn(ExperimentalFoundationApi::class)
class ZxBringIntoViewSpec(private val marginPx: Float, private val pinTop: Boolean) : BringIntoViewSpec {
    @Suppress("OVERRIDE_DEPRECATION")
    override val scrollAnimationSpec: AnimationSpec<Float> = tween(300, easing = FastOutSlowInEasing)

    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        if (pinTop) return offset - marginPx
        val m = marginPx.coerceAtMost(((containerSize - size) / 2f).coerceAtLeast(0f))
        val leading = offset - m
        val trailing = offset + size + m - containerSize
        return when {
            leading >= 0f && trailing <= 0f -> 0f
            size + 2 * m > containerSize -> leading
            leading < 0f -> leading
            else -> trailing
        }
    }
}

@Composable
fun rememberZxBringIntoView(margin: Dp, pinTop: Boolean = false): ZxBringIntoViewSpec {
    val px = with(LocalDensity.current) { margin.toPx() }
    return remember(px, pinTop) { ZxBringIntoViewSpec(px, pinTop) }
}
