package com.linas.zxys.platform

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlin.math.max

actual fun decodeBackdrop(bytes: ByteArray, targetW: Int, targetH: Int): ImageBitmap? = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val w = bounds.outWidth
    val h = bounds.outHeight
    if (w <= 0 || h <= 0) null else {
        // Crop 铺满要的尺寸：按长边比例放大到盖住屏幕
        val scale = max(targetW.coerceAtLeast(1).toFloat() / w, targetH.coerceAtLeast(1).toFloat() / h)
        val needW = (w * scale).toInt().coerceAtLeast(1)
        val needH = (h * scale).toInt().coerceAtLeast(1)
        // 2 的幂下采样：解出来仍不小于需要的尺寸（解码阶段就省内存，4K ARGB 整解要 33MB）
        var sample = 1
        while (w / (sample * 2) >= needW && h / (sample * 2) >= needH) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (bmp != null && bmp.width > needW * 1.25f && bmp.height > needH * 1.25f) {
            val scaled = Bitmap.createScaledBitmap(bmp, needW, needH, true)
            if (scaled !== bmp) bmp.recycle()
            bmp = scaled
        }
        bmp?.asImageBitmap()
    }
} catch (_: Throwable) {
    null // 包括 OutOfMemoryError：没背景图也不能崩
}

actual fun backdropUseHiRes(targetW: Int, targetH: Int): Boolean {
    if (Build.VERSION.SDK_INT <= 25) return false
    val heapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
    if (heapMb < 256) return false
    return max(targetW, targetH) > 1920
}
