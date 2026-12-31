package com.linas.zxys.ui.kit

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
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
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.runtime.withFrameNanos
import kotlin.math.exp
import kotlin.math.abs
import kotlin.math.sign

// 0.2.8：滚动手感统一。
//  - 手机甩动（fling）：初速打 7 折并封顶，长列表不再“一甩飞出去好几屏”；
//  - 鼠标滚轮 / 触控板（蓝叠、桌面）：每格固定步长 + 短动画；纵向滚轮由外层列表接住，横向行不再抢纵向滚轮；
//  - TV 焦点滚动（bringIntoView）：安卓 TV 上 Compose 默认是「焦点钉在 30% 处、125ms 快速跳」，横向行每按一下都整行猛跳。
//    改成「看得见就不动、要动就留边距、300ms 缓动」；首页纵向行改成「整行对齐到顶」，一次一行、位置固定。

/**
 * 0.4.4：滚动调参（各端启动时可改）。用户：滑动速度有点慢。
 * - [wheelStepDp]：鼠标滚轮每格滚多少（设计稿 dp）。0.2.8 起是 56，Windows 上嫌慢 → 桌面 Windows / Linux 120（ZxysDesktop.init 设）；其他端 72。
 * - 甩动：初速 ×[flingFactor]、封顶 [flingMaxDpPerSec]（0.2.8 是 ×0.7 / 2600，手机上偏慢 → ×0.9 / 5000）。
 */
object ScrollTuning {
    var wheelStepDp: Float = 72f
    var flingFactor: Float = 0.9f
    var flingMaxDpPerSec: Float = 5000f
    /** 0.4.8：横向行用 [rowWheel]（false = 0.4.7 的默认处理，只给帧时测试对照用）。 */
    var rowWheelEnabled: Boolean = true
    /** 0.4.8：焦点 / 悬停换首页大图前的停留时间（0 = 0.4.7 的立即换，只给测试对照用）。 */
    var heroDelayMs: Long = 220L
    /** 测试计数：首页大图实际换了几次。 */
    var heroSwaps: Int = 0
}

/** 温和的甩动：初速 ×[ScrollTuning.flingFactor]，封顶 [maxDpPerSec]。 */
@Composable
fun rememberZxFling(maxDpPerSec: Dp = ScrollTuning.flingMaxDpPerSec.dp): FlingBehavior {
    val base = ScrollableDefaults.flingBehavior()
    val cap = with(LocalDensity.current) { maxDpPerSec.toPx() }
    val factor = ScrollTuning.flingFactor
    return remember(base, cap, factor) {
        object : FlingBehavior {
            override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
                val v = (initialVelocity * factor).let { if (abs(it) > cap) cap * sign(it) else it }
                val scope = this
                return with(base) { scope.performFling(v) }
            }
        }
    }
}

/**
 * 0.4.4：滚轮平滑累加。以前每一格各自 launch 一个 170ms 的 animateScrollBy，新一格会把上一格没滚完的动画取消掉
 * （ScrollableState 的互斥），连续快拨滚轮时大半距离被吃掉——这是「滚得慢」的主要原因。
 * 现在：每格只往「待滚距离」里累加，由一个滚动会话按帧指数追赶（时间常数约 60ms，约 180ms 滚完），快拨多少格就滚多少。
 * 反向拨时清掉旧的待滚距离；滚到头（滚不动）就停。
 * 0.4.8：触控板（小数增量，系统自带惯性）也走这里，时间常数 [fastTauMs]（约 1～2 帧）——以前每个触控板事件各 launch 一次
 * scrollBy，互相抢滚动锁、前一个被取消（距离丢了）且不按帧对齐，横向行一卡一卡的。现在所有增量都按帧合并、一帧滚一次。
 */
private class SmoothWheel(private val state: ScrollableState) {
    private var pending = 0f
    private var tau = 60f
    private var job: Job? = null

    fun add(delta: Float, scope: CoroutineScope, fast: Boolean = false) {
        if (pending != 0f && sign(pending) != sign(delta)) pending = 0f
        pending += delta
        tau = if (fast) FAST_TAU_MS else WHEEL_TAU_MS
        if (job?.isActive == true) return
        job = scope.launch {
            try {
                state.scroll {
                    var last = withFrameNanos { it }
                    while (abs(pending) > 0.5f) {
                        val now = withFrameNanos { it }
                        val dt = ((now - last) / 1_000_000f).coerceIn(1f, 50f)
                        last = now
                        val k = 1f - exp(-dt / tau)
                        var step = pending * k
                        if (abs(step) < 1f) step = pending
                        val used = scrollBy(step)
                        pending -= step
                        if (abs(used) < abs(step) * 0.5f) pending = 0f
                    }
                }
            } catch (_: Throwable) {
            } finally {
                pending = 0f
            }
        }
    }

    companion object {
        const val WHEEL_TAU_MS = 60f
        const val FAST_TAU_MS = 22f
    }
}

/** 0.4.8：滚动事件的增量（触控板 / 滚轮），区分「是不是小数增量的触控板」。 */
private fun isPrecise(d: Float) = abs(d) < 1f || abs(d - kotlin.math.round(d)) > 0.01f

/**
 * 滚轮 / 触控板：在 Initial 阶段接住纵向滚轮事件（子级横向行拿不到），按 [step] 一格平滑滚动（多格累加，见 [SmoothWheel]）。
 * 触控板的小数增量也按帧合并（时间常数很短，跟手）。0.4.8：按住 Shift 的滚轮留给横向行（[rowWheel]）。
 */
fun Modifier.gentleWheel(state: ScrollableState, step: Dp = ScrollTuning.wheelStepDp.dp): Modifier = composed {
    val px = with(LocalDensity.current) { step.toPx() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val wheel = remember(state) { SmoothWheel(state) }
    this.pointerInput(state, px) {
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                if (e.type != PointerEventType.Scroll) continue
                if (e.keyboardModifiers.isShiftPressed) continue
                var d = Offset.Zero
                e.changes.forEach { d += it.scrollDelta }
                if (d.y == 0f || abs(d.y) < abs(d.x)) continue
                e.changes.forEach { it.consume() }
                val dy = d.y.coerceIn(-4f, 4f) * px
                wheel.add(dy, scope, fast = isPrecise(d.y))
            }
        }
    }
}

/**
 * 0.4.8：横向行（LazyRow）的滚轮 / 触控板：横向为主的增量（触控板左右滑、Mac 上 Shift+滚轮被系统转成的横向）
 * 或 Shift+纵向滚轮 → 平滑滚这一行（同 [gentleWheel] 的按帧追赶，不再是默认的一次一跳）。
 * 纵向为主且没按 Shift 的滚轮不管，留给外层纵向列表。触摸屏不产生 Scroll 事件，手机甩动照旧走 fling。
 */
fun Modifier.rowWheel(state: ScrollableState, step: Dp = ScrollTuning.wheelStepDp.dp): Modifier = composed {
    val px = with(LocalDensity.current) { step.toPx() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val wheel = remember(state) { SmoothWheel(state) }
    this.pointerInput(state, px) {
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                if (e.type != PointerEventType.Scroll) continue
                var d = Offset.Zero
                e.changes.forEach { d += it.scrollDelta }
                val shift = e.keyboardModifiers.isShiftPressed
                val dx = when {
                    d.x != 0f && abs(d.x) >= abs(d.y) -> d.x
                    shift && d.y != 0f -> d.y
                    else -> continue
                }
                e.changes.forEach { it.consume() }
                wheel.add(dx.coerceIn(-4f, 4f) * px, scope, fast = isPrecise(dx))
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
    // 0.4.8：弹簧（无回弹）代替 300ms 缓动。遥控按住方向键连跳时，新目标会接着当前速度滚过去；
    // 以前 tween 每次从零速重新起步（慢-快-慢），连按时一顿一顿的。
    @Suppress("OVERRIDE_DEPRECATION")
    override val scrollAnimationSpec: AnimationSpec<Float> = spring(dampingRatio = 1f, stiffness = 260f)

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

/**
 * 0.4.8：所有横向行统一用它：带 [rowWheel]（桌面触控板左右滑 / Shift+滚轮平滑滚）+ [rememberZxFling]（手机甩动）。
 * 参数同 LazyRow 常用的那几个。
 */
@Composable
fun ZxLazyRow(
    modifier: Modifier = Modifier,
    state: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState(),
    contentPadding: androidx.compose.foundation.layout.PaddingValues = androidx.compose.foundation.layout.PaddingValues(0.dp),
    horizontalArrangement: androidx.compose.foundation.layout.Arrangement.Horizontal = androidx.compose.foundation.layout.Arrangement.Start,
    verticalAlignment: androidx.compose.ui.Alignment.Vertical = androidx.compose.ui.Alignment.Top,
    flingBehavior: FlingBehavior = rememberZxFling(),
    content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit,
) {
    // 12-31：横向行四边至少留出焦点框外沿（琥珀框在控件外约 6.5dp，放大后更多），
    // 不然首尾项和上下边的焦点框被 LazyRow 裁掉一半。调用方给了更大的边距就按调用方的。
    val dir = LocalLayoutDirection.current
    val padded = PaddingValues(
        start = maxOf(contentPadding.calculateLeftPadding(dir), FocusRingSpec.OUTER.dp + 2.dp),
        top = maxOf(contentPadding.calculateTopPadding(), FocusRingSpec.OUTER.dp + 4.dp),
        end = maxOf(contentPadding.calculateRightPadding(dir), FocusRingSpec.OUTER.dp + 2.dp),
        bottom = maxOf(contentPadding.calculateBottomPadding(), FocusRingSpec.OUTER.dp + 4.dp),
    )
    androidx.compose.foundation.lazy.LazyRow(
        modifier = if (ScrollTuning.rowWheelEnabled) modifier.rowWheel(state) else modifier,
        state = state,
        contentPadding = padded,
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = verticalAlignment,
        flingBehavior = flingBehavior,
        content = content,
    )
}

/**
 * 非 Lazy 的横向滚动行（播放页胶囊行等）焦点框留边：滚动容器会裁掉画在控件外的焦点框，
 * 行内先垫出外沿再滚动。挂在 Row 上、horizontalScroll 之前。
 */
fun Modifier.zxRowFocusPadding(): Modifier =
    this.padding(horizontal = FocusRingSpec.OUTER.dp + 2.dp, vertical = FocusRingSpec.OUTER.dp + 4.dp)
