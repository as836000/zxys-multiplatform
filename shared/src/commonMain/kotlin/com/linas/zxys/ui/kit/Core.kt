package com.linas.zxys.ui.kit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.painter.Painter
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

/* ---------------- 返回键（四端一套：安卓返回键 / 遥控返回 / 桌面 Esc） ---------------- */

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

/* ---------------- 顶部提示胶囊（全局 toast） ---------------- */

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

/* ---------------- 小工具 ---------------- */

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
