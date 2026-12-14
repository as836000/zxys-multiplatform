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
import com.linas.zxys.platform.decodeBackdrop
import com.linas.zxys.res.Res
import com.linas.zxys.theme.ZxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.ExperimentalResourceApi

/** 0.3.1：解码后的背景图跨页面复用（换页不重解）。0.4.8：横 / 竖两张各留一份，转屏来回切不重解。 */
private object BackdropCache {
    val map = LinkedHashMap<String, ImageBitmap>()
    fun get(k: String) = map[k]
    fun put(k: String, b: ImageBitmap) {
        map[k] = b
        while (map.size > 2) map.remove(map.keys.first())
    }
}

/**
 * 0.4.13：背景自动压暗。按文件量一次平均亮度（缓存），图偏亮时加厚暗罩，保证上面文字清楚。
 * 现在内置的两张图平均亮度约 0.07–0.09（< 0.25），加量为 0，样子和用户的可读性补丁完全一样。
 */
internal object BackdropLuma {
    private val map = HashMap<String, Float>()
    fun get(file: String): Float? = map[file]
    fun put(file: String, v: Float) { map[file] = v }
}

/** 亮度 lum（0–1）→ 暗罩额外不透明度：clamp((lum − 0.25) × 0.8, 0, 0.35)；量不到（null）不加。 */
internal fun backdropAutoDimExtra(lum: Float?): Float =
    if (lum == null || lum.isNaN()) 0f else ((lum - 0.25f) * 0.8f).coerceIn(0f, 0.35f)

/** ARGB 像素的平均亮度（Rec.709 系数，按 sRGB 值直接算），0–1；空数组 null。 */
internal fun averageLuma(argb: IntArray, count: Int = argb.size): Float? {
    if (count <= 0) return null
    var sum = 0.0
    for (i in 0 until count) {
        val p = argb[i]
        val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
        sum += (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
    }
    return (sum / count).toFloat()
}

/** 在图上均匀取 24×24 个点量平均亮度（一行一行读，省内存）；读不了像素返回 null。 */
internal fun measureLuma(img: ImageBitmap): Float? = try {
    val n = 24
    val row = IntArray(img.width)
    val samples = IntArray(n * n)
    var k = 0
    for (j in 0 until n) {
        val y = ((j + 0.5f) * img.height / n).toInt().coerceIn(0, img.height - 1)
        img.readPixels(row, startX = 0, startY = y, width = img.width, height = 1)
        for (i in 0 until n) samples[k++] = row[((i + 0.5f) * img.width / n).toInt().coerceIn(0, img.width - 1)]
    }
    averageLuma(samples, k)
} catch (_: Throwable) { null }

/** 取 / 量这张图的亮度（同一文件只量一次）。 */
internal fun lumaFor(file: String, img: ImageBitmap): Float? =
    BackdropLuma.get(file) ?: measureLuma(img)?.also { BackdropLuma.put(file, it) }

/**
 * 全局背景。0.4.8：换成胶片 + 极光两张图（用户提供）：窗口竖（高 > 宽，手机竖屏 / 竖窗口）用竖图 720x1280，
 * 其余（电脑、电视、平板横放、手机横屏）用横图 1280x720；等比铺满（Crop，不拉伸不变形），转屏 / 拖窗口实时切换。
 * 两张图中间本来就暗，再叠一层渐变暗罩保证中间文字清楚。
 * level 0 = 关（纯色）；1 暗 / 2 标准 / 3 亮。
 */
@OptIn(ExperimentalResourceApi::class)
@Composable
fun AppBackdrop(level: Int, modifier: Modifier = Modifier) {
    val c = ZxTheme.colors
    Box(modifier.fillMaxSize().background(c.bg)) {
        if (level <= 0 || !PerfFlags.backdrop) return@Box
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val w = constraints.maxWidth.coerceAtLeast(1)
            val h = constraints.maxHeight.coerceAtLeast(1)
            val portrait = h > w
            val file = if (portrait) "files/bg/film_portrait.webp" else "files/bg/film_landscape.webp"
            val s0 = when (level) { 1 -> 0.44f; 3 -> 0.14f; else -> 0.26f }
            if (PerfFlags.bakeBackdrop) {
                BakedBackdrop(file, w, h, portrait, s0, c.bg)
                return@BoxWithConstraints
            }
            // 按 256px 取整当缓存键（安卓按目标尺寸解码），窗口拖动的小抖动不重解
            val wPx = ((w + 255) / 256) * 256
            val hPx = ((h + 255) / 256) * 256
            val key = "$file@${wPx}x$hPx"
            val bmp by produceState(BackdropCache.get(key), key) {
                BackdropCache.get(key)?.let { value = it; return@produceState }
                val b = withContext(Dispatchers.Default) {
                    try { decodeBackdrop(Res.readBytes(file), wPx, hPx) } catch (_: Throwable) { null }
                }
                if (b != null) {
                    BackdropCache.put(key, b)
                    withContext(Dispatchers.Default) { lumaFor(file, b) }
                }
                value = b
            }
            bmp?.let { img ->
                val painter = remember(img) { BitmapPainter(img, filterQuality = PerfFlags.imageQuality) }
                Image(painter, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.Center)
            }
            // 0.4.13：图偏亮时自动加厚暗罩（内置暗图加量为 0）
            val s = s0 + if (bmp != null) backdropAutoDimExtra(BackdropLuma.get(file)) else 0f
            // 上下：顶部导航、底部行文字处略深；中间透出图
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                0f to c.bg.copy(alpha = (s + 0.12f).coerceAtMost(0.92f)),
                0.35f to c.bg.copy(alpha = s),
                0.7f to c.bg.copy(alpha = s + 0.04f),
                1f to c.bg.copy(alpha = (s + 0.16f).coerceAtMost(0.95f)),
            )))
            // 左侧是片名 / 简介 / 设置文字区，再压一层（竖屏不压）
            if (!portrait) Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(
                0f to c.bg.copy(alpha = 0.18f), 0.55f to Color.Transparent,
            )))
        }
    }
}

/**
 * 0.3.1：剧照自身边缘淡出（左 / 下），叠在背景图上不留硬边。只在开背景图时用（一个离屏层）。
 * @param left 左侧从透明到不透明的宽度占比；@param bottom 底部淡出高度占比；0.4.4 加 [top] / [right]
 */
fun Modifier.fadeEdges(enabled: Boolean, left: Float = 0.35f, bottom: Float = 0.3f, top: Float = 0f, right: Float = 0f): Modifier =
    if (!enabled || !PerfFlags.fade || (left <= 0f && bottom <= 0f && top <= 0f && right <= 0f)) this
    else if (!PerfFlags.fadeOffscreen) this.drawWithContent {
        // 0.4.9：CPU（软件）渲染时不开整块离屏层（CI 实测一帧 ~20ms），改成往页面底色压渐变，样子接近
        drawContent()
        val bg = PerfFlags.scrim
        if (left > 0f) drawRect(Brush.horizontalGradient(0f to bg, left to Color.Transparent))
        if (right > 0f) drawRect(Brush.horizontalGradient((1f - right) to Color.Transparent, 1f to bg))
        if (top > 0f) drawRect(Brush.verticalGradient(0f to bg, top to Color.Transparent))
        if (bottom > 0f) drawRect(Brush.verticalGradient((1f - bottom) to Color.Transparent, 1f to bg))
    }
    else this
        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        .drawWithContent {
            drawContent()
            if (left > 0f) drawRect(Brush.horizontalGradient(0f to Color.Transparent, left to Color.Black), blendMode = BlendMode.DstIn)
            if (right > 0f) drawRect(Brush.horizontalGradient((1f - right) to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
            if (top > 0f) drawRect(Brush.verticalGradient(0f to Color.Transparent, top to Color.Black), blendMode = BlendMode.DstIn)
            if (bottom > 0f) drawRect(Brush.verticalGradient((1f - bottom) to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
        }

/**
 * 0.4.9（桌面）：背景图「烤」成一张正好窗口像素大小的位图（Crop 缩放 + 两层暗罩一次画好），之后每帧 1:1 贴图、不缩放。
 * 原因（CI 实测）：Windows 0.4.7 起默认 CPU（软件）渲染，CPU 渲染每帧整窗重画；0.4.8 的整窗背景每帧按三次插值放大
 * + 两层整窗渐变，占了首页一帧的大半。窗口大小变了 120ms 后重烤，期间先拉伸旧图顶着。
 */
private object BakedCache { var key = ""; var img: ImageBitmap? = null }

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun BakedBackdrop(file: String, w: Int, h: Int, portrait: Boolean, s: Float, bg: Color) {
    val key = "$file@${w}x$h@$s@${bg.value}"
    val img by produceState(BakedCache.img, key) {
        if (BakedCache.key == key && BakedCache.img != null) { value = BakedCache.img; return@produceState }
        kotlinx.coroutines.delay(120)
        val b = withContext(Dispatchers.Default) {
            try {
                val src = BackdropCache.get(file) ?: decodeBackdrop(Res.readBytes(file), w, h)?.also { BackdropCache.put(file, it) }
                src?.let { bake(it, w, h, portrait, s + backdropAutoDimExtra(lumaFor(file, it)), bg) }
            } catch (_: Throwable) { null }
        }
        if (b != null) { BakedCache.key = key; BakedCache.img = b }
        value = b ?: value
    }
    val im = img ?: return
    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
        if (im.width == size.width.toInt() && im.height == size.height.toInt()) drawImage(im, filterQuality = FilterQuality.None)
        else drawImage(im, dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt()), filterQuality = FilterQuality.Low)
    }
}

private fun bake(src: ImageBitmap, w: Int, h: Int, portrait: Boolean, s: Float, bg: Color): ImageBitmap {
    val out = ImageBitmap(w, h)
    val canvas = androidx.compose.ui.graphics.Canvas(out)
    val scope = androidx.compose.ui.graphics.drawscope.CanvasDrawScope()
    val sz = androidx.compose.ui.geometry.Size(w.toFloat(), h.toFloat())
    scope.draw(androidx.compose.ui.unit.Density(1f), androidx.compose.ui.unit.LayoutDirection.Ltr, canvas, sz) {
        drawRect(bg)
        // Crop：等比放大到盖住窗口，居中裁
        val k = kotlin.math.max(w.toFloat() / src.width, h.toFloat() / src.height)
        val cw = (w / k).toInt().coerceIn(1, src.width)
        val ch = (h / k).toInt().coerceIn(1, src.height)
        drawImage(
            src,
            srcOffset = androidx.compose.ui.unit.IntOffset((src.width - cw) / 2, (src.height - ch) / 2),
            srcSize = androidx.compose.ui.unit.IntSize(cw, ch),
            dstSize = androidx.compose.ui.unit.IntSize(w, h),
            filterQuality = FilterQuality.High,
        )
        drawRect(Brush.verticalGradient(
            0f to bg.copy(alpha = (s + 0.12f).coerceAtMost(0.92f)),
            0.35f to bg.copy(alpha = s),
            0.7f to bg.copy(alpha = s + 0.04f),
            1f to bg.copy(alpha = (s + 0.16f).coerceAtMost(0.95f)),
        ))
        if (!portrait) drawRect(Brush.horizontalGradient(0f to bg.copy(alpha = 0.18f), 0.55f to Color.Transparent))
    }
    return out
}
