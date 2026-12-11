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

/**
 * 3期：桌面画面 = vlcj 回调帧（VideoFrameSink）用 Canvas 画；画面比例在这里算：
 * 适应 = 按片源宽高比（含 SAR）完整显示；填充 = 拉满；16:9 / 4:3 = 强制比例完整显示；原始 = 1:1 像素居中。
 */
@Composable
actual fun PlayerSurface(engine: PlayerEngine, modifier: Modifier) {
    val vlcj = engine as? VlcjPlayerEngine
    if (vlcj == null) {
        Box(modifier.background(Color.Black))
        return
    }
    val img = vlcj.frames.image
    val aspect = vlcj.frames.displayAspect
    val scale = vlcj.scaleState.value
    Canvas(modifier.background(Color.Black).clipToBounds()) {
        val im = img ?: return@Canvas
        val cw = size.width
        val ch = size.height
        if (cw <= 0f || ch <= 0f) return@Canvas
        val srcAr = if (aspect > 0f) aspect else im.width.toFloat() / im.height.coerceAtLeast(1)
        fun contain(ar: Float): Pair<Float, Float> = if (cw / ch > ar) (ch * ar) to ch else cw to (cw / ar)
        val (w, h) = when (scale) {
            VideoScale.Fill -> cw to ch
            VideoScale.R16x9 -> contain(16f / 9f)
            VideoScale.R4x3 -> contain(4f / 3f)
            VideoScale.Original -> (im.height * srcAr) to im.height.toFloat()
            VideoScale.Fit -> contain(srcAr)
        }
        drawImage(
            im,
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(im.width, im.height),
            dstOffset = IntOffset(((cw - w) / 2f).roundToInt(), ((ch - h) / 2f).roundToInt()),
            dstSize = IntSize(w.roundToInt().coerceAtLeast(1), h.roundToInt().coerceAtLeast(1)),
            filterQuality = FilterQuality.Low
        )
    }
}
