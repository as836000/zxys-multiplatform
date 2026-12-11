package com.linas.zxys.platform

import androidx.compose.ui.graphics.ImageBitmap

/**
 * 0.3.1：全局背景图解码。targetW/H 是要铺满的像素尺寸（按 Crop 铺），实现按需下采样省内存。
 * 失败返回 null（界面退回纯色背景）。
 */
expect fun decodeBackdrop(bytes: ByteArray, targetW: Int, targetH: Int): ImageBitmap?

/** 用 4K 原图还是 1080 小图（安卓低内存 / 7.x 及以下 / 1080 及以下屏幕用小图）。 */
expect fun backdropUseHiRes(targetW: Int, targetH: Int): Boolean
