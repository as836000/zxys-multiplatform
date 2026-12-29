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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    onKeyFocus: (() -> Unit)? = null,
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
    // 0.4.33：遥控 / 键盘焦点到了（触屏、鼠标不算）→ 回调（横向标签行「焦点到哪切到哪」用）
    val kf by rememberUpdatedState(onKeyFocus)
    val inputMode = LocalInputModeManager.current
    LaunchedEffect(focused) {
        if (focused) {
            FocusMemory.last = fr
            if (inputMode.inputMode == InputMode.Keyboard) kf?.invoke()
        }
    }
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

/* ---------------- 0.4.33：横向标签行「焦点到哪就切到哪」 ---------------- */

/**
 * 0.4.33（用户 2026-12-29：电视顶部导航光标从「首页」移到「影视」，页面不跟过来，要再按 OK 才切）：
 * 顶部导航 / 影视页源·分类·年份 / 直播源这类横向标签行，遥控焦点在行内左右移到哪个标签，停住约 [DEBOUNCE_MS] 就切到那个。
 * - 只在行内左右移动时跟：从页面内容按「上」进这一行（几何落点不一定是当前选中的）不切。
 * - 只认遥控 / 键盘焦点（触屏、鼠标仍是点了才切）。
 * - 快速连续划过只切最后停住的那个（老盒子每切一次都要加载）。
 */
object FocusFollowSpec {
    const val DEBOUNCE_MS = 280L
    fun shouldFollow(keyFocus: Boolean, wasInRow: Boolean, selected: Boolean, hasAction: Boolean): Boolean =
        keyFocus && wasInRow && !selected && hasAction
}

/** 顶部导航（标签行）当前是否拿着遥控焦点：拿着时页面别把焦点抢进内容（切页后焦点留在导航，按「下」才进）。 */
object TopNavFocus {
    var holding: Boolean = false
}

/** 一条横向标签行的防抖切换状态。纯逻辑（协程作用域由外面给），单测可用虚拟时钟。 */
class FocusFollowRow(private val scope: CoroutineScope, private val delayMs: Long = FocusFollowSpec.DEBOUNCE_MS) {
    /** 焦点此刻是否已在这一行里（行失焦清零）。 */
    var inside: Boolean = false
        private set
    private var job: Job? = null
    private var pending: (() -> Unit)? = null
    val hasPending: Boolean get() = pending != null

    /** 行里某个标签拿到遥控焦点。 */
    fun onItemFocused(selected: Boolean, keyFocus: Boolean, action: (() -> Unit)?) {
        val was = inside
        if (keyFocus) inside = true
        cancel()
        if (!FocusFollowSpec.shouldFollow(keyFocus, was, selected, action != null)) return
        pending = action
        job = scope.launch {
            delay(delayMs)
            val a = pending
            pending = null
            job = null
            a?.invoke()
        }
    }

    /** 还没到点的切换马上执行（按「下」进内容前先切好）。有执行返回 true。 */
    fun flush(): Boolean {
        val a = pending ?: return false
        cancel()
        a()
        return true
    }

    /** 取消没到点的切换（按 OK 直接切 / 焦点离开这一行）。 */
    fun cancel() {
        job?.cancel()
        job = null
        pending = null
    }

    fun onRowFocusLost() {
        inside = false
        cancel()
    }
}

@Composable
fun rememberFocusFollowRow(): FocusFollowRow {
    val scope = rememberCoroutineScope()
    return remember(scope) { FocusFollowRow(scope) }
}

/**
 * 挂在标签行容器上：行失焦取消待切；还有待切时按「下」= 先立即切好并吃掉这一下（焦点留在标签上，再按「下」进新页面内容——
 * 不吃掉的话焦点会按旧页面布局落进马上要被换掉的内容里，跟着丢）。[onHolding] 回传行是否拿着焦点。
 */
fun Modifier.focusFollowRow(row: FocusFollowRow, onHolding: ((Boolean) -> Unit)? = null): Modifier = this
    .onFocusChanged {
        if (!it.hasFocus) row.onRowFocusLost()
        onHolding?.invoke(it.hasFocus)
    }
    .onPreviewKeyEvent { e ->
        e.type == KeyEventType.KeyDown && e.key == Key.DirectionDown && row.hasPending && row.flush()
    }

/**
 * 0.4.33：遥控从别处（页面内容、右边图标）进入这一组时，落在 [target] 给的那一项（导航：当前选中的标签），
 * 而不是几何上最近的那个——否则从「影视」页按「上」可能落到「直播」上，光标和页面又对不上。拿不到就按默认几何落点。
 * 只给全部子项都在组合里的普通 Row 用（Lazy 行里的项可能没挂上）。
 */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.navEnterSelected(target: () -> FocusRequester?): Modifier = this
    .focusProperties { enter = { target() ?: FocusRequester.Default } }
    .focusGroup()
