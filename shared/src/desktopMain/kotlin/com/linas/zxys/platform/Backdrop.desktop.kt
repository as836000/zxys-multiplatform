package com.linas.zxys.platform

import androidx.compose.ui.graphics.ImageBitmap
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.decodeToImageBitmap

@OptIn(ExperimentalResourceApi::class)
actual fun decodeBackdrop(bytes: ByteArray, targetW: Int, targetH: Int): ImageBitmap? = try {
    bytes.decodeToImageBitmap()
} catch (_: Throwable) {
    null
}

actual fun backdropUseHiRes(targetW: Int, targetH: Int): Boolean = kotlin.math.max(targetW, targetH) > 1920
