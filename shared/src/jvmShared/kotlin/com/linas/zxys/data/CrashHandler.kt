package com.linas.zxys.data

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * 0.2.1：JVM 平台（安卓 / 桌面）全局崩溃捕获——堆栈写进 [CrashLog]，再交还给原来的处理器（照常退出）。
 * 安卓在 ZxysApp.onCreate（ZxysAndroid.init 之后）调；桌面在 main 开头调。
 */
fun installCrashHandler() {
    val prev = Thread.getDefaultUncaughtExceptionHandler()
    if (prev is ZxysCrashHandler) return
    Thread.setDefaultUncaughtExceptionHandler(ZxysCrashHandler(prev))
    CrashLog.qrMatrix = { text -> utf8Qr(text) }
}

private class ZxysCrashHandler(private val prev: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
    override fun uncaughtException(t: Thread, e: Throwable) {
        // 后台线程（jar 爬虫自己开的线程、网络/解析线程池）漏出来的异常：记下来、只让这条线程结束，不拖死整个进程。
        // 主线程（安卓 main / 桌面 AWT 事件线程）的异常界面状态已不可信，照常记日志后交给系统退出。
        val isUi = t.name == "main" || t.name.startsWith("AWT-EventQueue")
        if (!isUi && e !is OutOfMemoryError) {
            try { CrashLog.recordBackground(e, t.name) } catch (_: Throwable) { }
            return
        }
        try {
            CrashLog.recordFatal(e, t.name)
        } catch (_: Throwable) {
        } finally {
            prev?.uncaughtException(t, e)
        }
    }
}

/** 中文日志扫码：UTF-8 + 低纠错（装得下更多字）。 */
private fun utf8Qr(content: String): Array<BooleanArray>? = try {
    if (content.isBlank()) null else {
        val m = QRCodeWriter().encode(
            content, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L)
        )
        Array(m.height) { y -> BooleanArray(m.width) { x -> m.get(x, y) } }
    }
} catch (_: Throwable) { null }
