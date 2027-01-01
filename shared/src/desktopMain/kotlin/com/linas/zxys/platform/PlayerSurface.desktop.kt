package com.linas.zxys.platform

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.linas.zxys.engine.VlcjPlayerEngine
import kotlin.math.roundToInt

/** 0.4.7：CI 渲染冒烟用的计数（画了几次视频帧、累计耗时）。只读不影响播放。 */
object SurfaceStats {
    @Volatile var draws = 0L
    @Volatile var drawNanos = 0L
}

/**
 * 3期：桌面画面 = vlcj 回调帧（VideoFrameSink）用 Canvas 画；画面比例在这里算：
 * 适应 = 按片源宽高比（含 SAR）完整显示；填充 = 拉满；16:9 / 4:3 = 强制比例完整显示；原始 = 1:1 像素居中。
 */
@Composable
actual fun PlatformPlayerSurface(engine: PlayerEngine, modifier: Modifier) {
    // 0.4.9：vlcj（备用）和系统原生（Media Foundation / AVPlayer）都是把帧交给 VideoFrameSink，画法相同
    val (frames, scaleState) = when (engine) {
        is VlcjPlayerEngine -> engine.frames to engine.scaleState
        is com.linas.zxys.engine.MpvDesktopEngine -> engine.frames to engine.scaleState
        is com.linas.zxys.engine.DesktopNativePlayerEngine -> engine.frames to engine.scaleState
        else -> {
            Box(modifier.background(Color.Black))
            return
        }
    }
    val img = frames.image
    val aspect = frames.displayAspect
    val sar = frames.sampleAspect
    val visW = frames.visibleW
    val visH = frames.visibleH
    val scale = scaleState.value
    Canvas(modifier.background(Color.Black).clipToBounds()) {
        val im = img ?: return@Canvas
        val cw = size.width
        val ch = size.height
        if (cw <= 0f || ch <= 0f) return@Canvas
        // 0.4.5：裁掉解码对齐填充（缓冲 1280×736、片源 1280×720 这类）。4K 片源被缩到 1080p 内时按同一比例换算。
        val (srcW, srcH) = cropToVisible(im.width, im.height, visW, visH)
        // 画面比例：轨道宽高 × SAR（片源真实比例）；读不到再按（裁过填充的）帧宽高 × SAR / 帧宽高
        val srcAr = when {
            aspect > 0f -> aspect
            else -> srcW.toFloat() / srcH.coerceAtLeast(1) * (if (sar > 0f) sar else 1f)
        }
        fun contain(ar: Float): Pair<Float, Float> = if (cw / ch > ar) (ch * ar) to ch else cw to (cw / ar)
        val (w, h) = when (scale) {
            VideoScale.Fill -> cw to ch
            VideoScale.R16x9 -> contain(16f / 9f)
            VideoScale.R4x3 -> contain(4f / 3f)
            VideoScale.Original -> (srcH * srcAr) to srcH.toFloat()
            VideoScale.Fit -> contain(srcAr)
        }
        val t0 = System.nanoTime()
        drawImage(
            im,
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(srcW, srcH),
            dstOffset = IntOffset(((cw - w) / 2f).roundToInt(), ((ch - h) / 2f).roundToInt()),
            dstSize = IntSize(w.roundToInt().coerceAtLeast(1), h.roundToInt().coerceAtLeast(1)),
            // 0.4.9：正好 1:1 时不插值（不糊、也没有半像素偏移）
            // 0.4.10「不清晰」：缩放时 0.4.9 一律双线性（Low）；显卡渲染（Direct3D / Metal / OpenGL）改三次插值（High，放大更锐、
            // 缩小不发虚），只有 CPU 软件渲染时（PerfFlags.imageQuality 被降成 Low）才保留双线性
            filterQuality = if (w.roundToInt() == srcW && h.roundToInt() == srcH) FilterQuality.None else com.linas.zxys.ui.kit.PerfFlags.imageQuality
        )
        SurfaceStats.draws++
        SurfaceStats.drawNanos += System.nanoTime() - t0
    }
}

/** 0.4.5：缓冲宽高 → 去掉对齐填充后的可见宽高（visW/visH 是轨道信息里的片源尺寸，0 = 不知道 → 不裁）。 */
internal fun cropToVisible(bufW: Int, bufH: Int, visW: Int, visH: Int): Pair<Int, Int> {
    if (bufW <= 0 || bufH <= 0) return bufW to bufH
    if (visW <= 0 || visH <= 0) return guessPadding(bufW, bufH)
    val k = if (visW > bufW + 16) bufW.toFloat() / visW else 1f // 4K 被缩小过
    val w = minOf(bufW, kotlin.math.round(visW * k).toInt()).coerceAtLeast(1)
    val h = minOf(bufH, kotlin.math.round(visH * k).toInt()).coerceAtLeast(1)
    // 只裁「填充」量级的差（≤ 8%）；差得多说明轨道信息是别的清晰度的，不信它
    return if (bufW - w <= bufW * 0.08f && bufH - h <= bufH * 0.08f) w to h else bufW to bufH
}

/**
 * 0.4.5：读不到轨道尺寸时（CI Windows runner 上直播 HLS 实测 SAR / 轨道信息一直是空的）按常见规格猜填充：
 * 缓冲高比标准高（1080/720/540/480/360）多出 1～16 行、且宽正好是该标准高的 16:9 宽 → 裁到标准高。
 */
internal fun guessPadding(bufW: Int, bufH: Int): Pair<Int, Int> {
    for (h in intArrayOf(1080, 720, 540, 480, 360)) {
        val extra = bufH - h
        if (extra in 1..16 && kotlin.math.abs(bufW - h * 16 / 9) <= 2) return bufW to h
    }
    return bufW to bufH
}
