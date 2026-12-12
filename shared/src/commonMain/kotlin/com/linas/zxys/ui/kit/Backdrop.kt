package com.linas.zxys.ui.kit

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import com.linas.zxys.platform.backdropUseHiRes
import com.linas.zxys.platform.decodeBackdrop
import com.linas.zxys.res.Res
import com.linas.zxys.theme.ZxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.ExperimentalResourceApi

/** 0.3.1：解码后的背景图跨页面复用（换页不重解）。 */
private object BackdropCache {
    var key: String? = null
    var bitmap: ImageBitmap? = null
}

/**
 * 0.3.1：全局背景——原创科幻背景图（夜幕琥珀：深蓝紫 + 琥珀光，生成图，见 files/bg/README）+ 渐变暗罩。
 * level 0 = 关（纯色，同 0.3.0 之前）；1 暗 / 2 标准 / 3 亮。0.4.4：按窗口比例整张铺满 / 整张缩进，不放大裁切。
 */
@OptIn(ExperimentalResourceApi::class)
@Composable
fun AppBackdrop(level: Int, modifier: Modifier = Modifier) {
    val c = ZxTheme.colors
    Box(modifier.fillMaxSize().background(c.bg)) {
        if (level <= 0) return@Box
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // 按 256px 取整当缓存键，窗口拖动 / 转屏小抖动不重解
            val wPx = ((constraints.maxWidth.coerceAtLeast(1) + 255) / 256) * 256
            val hPx = ((constraints.maxHeight.coerceAtLeast(1) + 255) / 256) * 256
            val hi = remember(wPx, hPx) { backdropUseHiRes(wPx, hPx) }
            val file = if (hi) "files/bg/scifi_4k.webp" else "files/bg/scifi_1080.webp"
            val key = "$file@${wPx}x$hPx"
            val bmp by produceState(if (BackdropCache.key == key) BackdropCache.bitmap else null, key) {
                if (BackdropCache.key == key && BackdropCache.bitmap != null) { value = BackdropCache.bitmap; return@produceState }
                val b = withContext(Dispatchers.Default) {
                    try { decodeBackdrop(Res.readBytes(file), wPx, hPx) } catch (_: Throwable) { null }
                }
                if (b != null) { BackdropCache.key = key; BackdropCache.bitmap = b }
                value = b
            }
            bmp?.let { img ->
                // 0.4.4：不再 Crop 放大裁切（用户：背景被放大了）。窗口比例和图（16:9）接近（差 ≤12%）时整张铺满（轻微拉伸看不出）；
                // 差得多（竖屏手机、很窄 / 很扁的窗口）时整张按比例缩进窗口（Fit，不放大裁切），露出的部分是纯底色，图的边缘淡出不留硬边。
                // 高质量采样（4K 图缩到窗口时不发虚、不锯齿）；窗口缩放 / 转屏按新尺寸重排。
                val painter = remember(img) { BitmapPainter(img, filterQuality = FilterQuality.High) }
                val boxW = constraints.maxWidth.coerceAtLeast(1).toFloat()
                val boxH = constraints.maxHeight.coerceAtLeast(1).toFloat()
                val imgAr = img.width.toFloat() / img.height.coerceAtLeast(1)
                val boxAr = boxW / boxH
                val ratio = boxAr / imgAr
                if (ratio in 0.88f..1.12f) {
                    Image(painter, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                } else {
                    val s = kotlin.math.min(boxW / img.width, boxH / img.height)
                    val d = LocalDensity.current
                    val wDp = with(d) { (img.width * s).toDp() }
                    val hDp = with(d) { (img.height * s).toDp() }
                    val tall = ratio < 1f // 窗口比图“高”：上下留底色
                    Image(
                        painter, null,
                        Modifier.align(if (tall) BiasAlignment(0f, -0.35f) else Alignment.Center).size(wDp, hDp)
                            .fadeEdges(true, left = if (tall) 0f else 0.12f, right = if (tall) 0f else 0.12f, top = if (tall) 0.18f else 0f, bottom = if (tall) 0.22f else 0f),
                        contentScale = ContentScale.FillBounds
                    )
                }
            }
            val s = when (level) { 1 -> 0.66f; 3 -> 0.30f; else -> 0.46f }
            // 上下：顶部导航、底部行文字处略深；中间透出图
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                0f to c.bg.copy(alpha = (s + 0.18f).coerceAtMost(0.92f)),
                0.35f to c.bg.copy(alpha = s),
                0.7f to c.bg.copy(alpha = s + 0.06f),
                1f to c.bg.copy(alpha = (s + 0.26f).coerceAtMost(0.95f)),
            )))
            // 左侧是片名 / 简介 / 设置文字区，再压一层
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(
                0f to c.bg.copy(alpha = 0.30f), 0.55f to Color.Transparent,
            )))
        }
    }
}

/**
 * 0.3.1：剧照自身边缘淡出（左 / 下），叠在背景图上不留硬边。只在开背景图时用（一个离屏层）。
 * @param left 左侧从透明到不透明的宽度占比；@param bottom 底部淡出高度占比；0.4.4 加 [top] / [right]
 */
fun Modifier.fadeEdges(enabled: Boolean, left: Float = 0.35f, bottom: Float = 0.3f, top: Float = 0f, right: Float = 0f): Modifier =
    if (!enabled || (left <= 0f && bottom <= 0f && top <= 0f && right <= 0f)) this else this
        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        .drawWithContent {
            drawContent()
            if (left > 0f) drawRect(Brush.horizontalGradient(0f to Color.Transparent, left to Color.Black), blendMode = BlendMode.DstIn)
            if (right > 0f) drawRect(Brush.horizontalGradient((1f - right) to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
            if (top > 0f) drawRect(Brush.verticalGradient(0f to Color.Transparent, top to Color.Black), blendMode = BlendMode.DstIn)
            if (bottom > 0f) drawRect(Brush.verticalGradient((1f - bottom) to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
        }
