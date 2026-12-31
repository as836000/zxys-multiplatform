package com.linas.zxys.ui.kit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 版式：tv=true 用 TV/大屏版式（顶部导航、焦点放大、1920 设计稿坐标）；false 用手机版式（底部导航、按下回弹）。
 * isTvDevice=真的是电视（遥控器），桌面大窗口是 tv 版式但用鼠标。
 */
data class ZxLayout(val tv: Boolean, val isTvDevice: Boolean)

val LocalZxLayout = staticCompositionLocalOf { ZxLayout(tv = false, isTvDevice = false) }

/** 0.4.6：AppRoot 的整屏缩放系数（宽屏按 1600 设计宽缩，手机横屏常是 0.62）。触摸目标要按真实尺寸算时除以它。 */
val LocalUiScale = staticCompositionLocalOf { 1f }

/** 截图测试用：按地址直接给画（不走网络）。正式运行为 null。 */
val LocalImageOverride = staticCompositionLocalOf<((String) -> Painter?)?> { null }

// ---------------- 返回键（四端一套：安卓返回键 / 遥控返回 / 桌面 Esc） ----------------

@Stable
class BackEntry(enabled: Boolean, var onBack: () -> Unit) {
    var enabled by mutableStateOf(enabled)
}

/** 后登记的优先（页面内的浮层比页面根先处理返回）。 */
class BackDispatcher {
    private val entries = mutableStateListOf<BackEntry>()
    val active: Boolean get() = entries.any { it.enabled }
    fun add(e: BackEntry) { entries.add(e) }
    fun remove(e: BackEntry) { entries.remove(e) }
    fun dispatch(): Boolean {
        val e = entries.lastOrNull { it.enabled } ?: return false
        e.onBack()
        return true
    }
}

val LocalBack = staticCompositionLocalOf { BackDispatcher() }

@Composable
fun ZxBackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    val d = LocalBack.current
    val cb by rememberUpdatedState(onBack)
    val entry = remember { BackEntry(enabled) { } }
    entry.enabled = enabled
    entry.onBack = { cb() }
    DisposableEffect(d, entry) {
        d.add(entry)
        onDispose { d.remove(entry) }
    }
}

// ---------------- 顶部提示胶囊（全局 toast） ----------------

class Toaster(private val scope: CoroutineScope) {
    var message by mutableStateOf<String?>(null)
        private set
    private var job: Job? = null
    fun show(text: String, ms: Long = 2600) {
        job?.cancel()
        message = text
        job = scope.launch {
            delay(ms)
            message = null
        }
    }
}

val LocalToaster = staticCompositionLocalOf<Toaster?> { null }

// ---------------- 小工具 ----------------

fun formatTime(ms: Long): String {
    if (ms <= 0) return "00:00"
    val s = ms / 1000
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    fun p(n: Long) = n.toString().padStart(2, '0')
    return if (h > 0) "${p(h)}:${p(m)}:${p(sec)}" else "${p(m)}:${p(sec)}"
}

/** “剩 18 分钟” / “剩 1 小时 2 分”。 */
fun remainText(pos: Long, dur: Long): String {
    if (dur <= 0) return ""
    val left = ((dur - pos).coerceAtLeast(0)) / 60_000
    return if (left >= 60) "剩 ${left / 60} 小时 ${left % 60} 分" else "剩 ${left.coerceAtLeast(1)} 分钟"
}

fun formatSpeed(v: Float): String {
    val s = if (v == v.toInt().toFloat()) "${v.toInt()}.0" else v.toString().trimEnd('0')
    return "${s}×"
}

// ---------------- 输入法统一收起（12-31：键盘总不收起来，各页共用这一套，别再各写各的） ----------------

/**
 * 输入法控制器：[hide] 收键盘。
 * 触屏端收键盘的同时清焦点（不然输入框还拿着焦点，键盘会被系统又拉起来）；
 * 真电视（遥控器）只收键盘不清焦点——清了遥控就没落点了。
 */
class ZxIme internal constructor(
    private val hideKeyboard: () -> Unit,
    private val clearFocus: () -> Unit,
    private val keepFocus: Boolean,
) {
    fun hide() {
        hideKeyboard()
        if (!keepFocus) clearFocus()
    }
}

@Composable
fun rememberZxIme(): ZxIme {
    val kb = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val keepFocus = LocalZxLayout.current.isTvDevice
    return remember(kb, focus, keepFocus) {
        ZxIme(hideKeyboard = { kb?.hide() }, clearFocus = { focus.clearFocus() }, keepFocus = keepFocus)
    }
}

/** 当前输入法是否开着（键盘占了底部高度）。 */
@Composable
fun zxImeOpen(): Boolean {
    val density = LocalDensity.current
    return WindowInsets.ime.getBottom(density) > 0
}

/**
 * 点空白收键盘：挂在页面根容器上。子控件（按钮 / 输入框）的点击先被它们消费，
 * 只有点到没人消费的空白处才触发收键盘，不抢正常点击。
 */
fun Modifier.zxDismissImeOnBlankTap(ime: ZxIme): Modifier =
    this.pointerInput(ime) { detectTapGestures { ime.hide() } }

/**
 * 返回先收键盘：键盘开着时按返回只收键盘、不退页；键盘关着时不拦，照常走页面返回。
 * 调用顺序：在页面自己的 [ZxBackHandler] 之后调用（后登记优先），这样收键盘先于退页。
 * App 根部已全局接了这一层（返回键 / Esc），页面内一般不用再加；弹窗里想先收键盘再关弹窗时用它。
 */
@Composable
fun ZxImeBackHandler(ime: ZxIme = rememberZxIme()) {
    ZxBackHandler(enabled = zxImeOpen()) { ime.hide() }
}

/** 切页 / 切标签收键盘：[key] 一变（路由、标签、分组）就收。App 根部已按路由接好，页内切标签时用它。 */
@Composable
fun ZxHideImeOnChange(key: Any?, ime: ZxIme = rememberZxIme()) {
    val first = remember { booleanArrayOf(true) }
    LaunchedEffect(key) {
        if (first[0]) first[0] = false else ime.hide()
    }
}

/** 内容垫到键盘上方（imePadding 基础件）：挂在页面根 / 弹窗卡上，键盘开时内容整体上移不被盖。 */
@Composable
fun Modifier.zxImePadding(): Modifier = this.imePadding()

/** 键盘与导航栏取大者垫底（底部按钮行用，避免键盘开时和导航栏叠两份高度）。 */
@Composable
fun Modifier.zxImeOrNavPadding(): Modifier =
    this.windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
