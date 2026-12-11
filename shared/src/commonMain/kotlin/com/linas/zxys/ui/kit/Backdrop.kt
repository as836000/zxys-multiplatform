package com.linas.zxys.ui.kit

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.BiasAlignment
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
 * level 0 = 关（纯色，同 0.3.0 之前）；1 暗 / 2 标准 / 3 亮。图按屏幕像素按需下采样后 Crop 铺满。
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
                val painter = remember(img) { BitmapPainter(img) }
                // 行星地平线在图的右下，竖屏时往右偏一点，留住琥珀光
                Image(painter, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = BiasAlignment(0.45f, 0.2f))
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
 * @param left 左侧从透明到不透明的宽度占比；@param bottom 底部淡出高度占比
 */
fun Modifier.fadeEdges(enabled: Boolean, left: Float = 0.35f, bottom: Float = 0.3f): Modifier =
    if (!enabled) this else this
        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        .drawWithContent {
            drawContent()
            if (left > 0f) drawRect(Brush.horizontalGradient(0f to Color.Transparent, left to Color.Black), blendMode = BlendMode.DstIn)
            if (bottom > 0f) drawRect(Brush.verticalGradient((1f - bottom) to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
        }
