package com.linas.zxys.engine

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormatCallback
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.RenderCallback
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.format.RV32BufferFormat
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities

/**
 * 3期：vlcj CallbackVideoSurface → Compose。libVLC 把每帧解成 RV32（内存里是 BGRA）交给 [renderCallback]，
 * 这里拷进后备数组（三缓冲：vout 线程写 back、交换到 ready，界面线程换到 front 再 installPixels），
 * 界面线程更新 [image]，PlayerSurface 用 Canvas 按「画面」比例画出来。界面来不及画时丢帧（不排队）。
 *
 * 为什么不用 SwingPanel：重量级 AWT 画布盖在 Compose 上面，播放页的控制层/面板会被视频挡住。
 * 代价是每帧一次 CPU 拷贝：1080p 约 8MB/帧，老 Mac mini 也扛得住；超过 1920×1080 的片源让 VLC 先缩到 1080p 以内。
 */
class VideoFrameSink {
    /** 最新一帧（界面线程写）。null = 还没出画面 / 已停。 */
    var image by mutableStateOf<ImageBitmap?>(null)
        private set
    /** 显示宽高比（含像素宽高比 SAR，4:3 变形片 / 广电 MPEG-2 要它）；0 = 按帧尺寸算。 */
    var displayAspect by mutableStateOf(0f)
    /** 0.4.5：像素宽高比 SAR（读不到 0）。 */
    var sampleAspect by mutableStateOf(0f)
    /**
     * 0.4.5：片源可见宽高（轨道信息）。解码缓冲常带对齐填充（实测 HEVC 1280×720 → 回调 1280×736），
     * 以前整块缓冲都画出来：底下多一条填充，画面也被压扁约 2%。画的时候按它裁掉填充。0 = 不知道。
     */
    var visibleW by mutableStateOf(0)
    var visibleH by mutableStateOf(0)

    /** 收到过的帧数（看门狗的「画面在不在动」）。 */
    private val counter = AtomicInteger(0)
    val frameCount: Int get() = counter.get()

    /**
     * 0.4.26：持续纯绿帧连击数（硬解绿屏确诊用）。renderCallback 每 [GREEN_SAMPLE_EVERY_FRAMES] 帧抽样一次当前帧：
     * 顶部 80% 区域抽样像素须全是高饱和绿（G>180 且 R、B<90）且 G 值极差 <=8（近乎纯色均匀），才算一击；
     * 有纹理的绿画面（草地/片头绿幕带人物/阴影渐变）极差必大、抽样必混色，不会误击。越多越确诊，引擎 >=3 退软解。
     */
    @Volatile var pureGreenStreak = 0
        private set

    private val lock = Any()
    private var width = 0
    private var height = 0
    private var back = ByteArray(0)
    private var ready = ByteArray(0)
    private var front = ByteArray(0)
    private var readyW = 0
    private var readyH = 0
    private var hasNew = false
    private val posted = AtomicBoolean(false)
    private val bitmap = Bitmap()
    /** 换一路播放时 +1；旧播放器晚到的帧丢掉。 */
    @Volatile var generation = 0
        private set

    fun reset() {
        synchronized(lock) { hasNew = false }
        generation++
        counter.set(0)
        pureGreenStreak = 0
        runOnUi { image = null; displayAspect = 0f; sampleAspect = 0f; visibleW = 0; visibleH = 0 }
    }

    fun formatCallback(): BufferFormatCallback = object : BufferFormatCallback {
        override fun getBufferFormat(sourceWidth: Int, sourceHeight: Int): BufferFormat {
            var w = sourceWidth.coerceAtLeast(2)
            var h = sourceHeight.coerceAtLeast(2)
            // 4K 片源先让 VLC 缩到 1080p 内（CPU 拷贝/上传量减到 1/4）
            if (w > 1920 || h > 1080) {
                val k = minOf(1920.0 / w, 1080.0 / h)
                w = ((w * k).toInt() / 2) * 2
                h = ((h * k).toInt() / 2) * 2
            }
            synchronized(lock) {
                width = w
                height = h
                val n = w * h * 4
                if (back.size != n) {
                    back = ByteArray(n); ready = ByteArray(n); front = ByteArray(n)
                    hasNew = false
                }
            }
            return RV32BufferFormat(w, h)
        }

        override fun allocatedBuffers(buffers: Array<out ByteBuffer>) {}
    }

    fun renderCallback(gen: Int): RenderCallback = object : RenderCallback {
        override fun display(mediaPlayer: MediaPlayer, nativeBuffers: Array<out ByteBuffer>, bufferFormat: BufferFormat) {
            if (gen != generation) return
            val buf = nativeBuffers.firstOrNull() ?: return
            synchronized(lock) {
                val n = width * height * 4
                if (n <= 0 || back.size != n) return
                buf.rewind()
                if (buf.remaining() < n) return
                buf.get(back, 0, n)
                // 0.4.26 纯绿抽样：在交换缓冲前对刚拷进来的这一帧判（显示线程每帧一次、每 24 帧才真扫，~2000 点，开销可忽略）
                if ((counter.get() + 1) % VideoFrameSink.GREEN_SAMPLE_EVERY_FRAMES == 0) {
                    pureGreenStreak = if (VideoFrameSink.isUniformPureGreen(back, n)) pureGreenStreak + 1 else 0
                }
                val t = ready; ready = back; back = t
                readyW = width; readyH = height
                hasNew = true
            }
            counter.incrementAndGet()
            if (posted.compareAndSet(false, true)) SwingUtilities.invokeLater { publish(gen) }
        }
    }

    /**
     * 0.4.9：系统原生内核（Media Foundation / AVPlayer 帧服务）推帧：[fill] 往后备数组里写 BGRA（行宽 w*4），
     * 之后同 vlcj 路径（三缓冲、界面线程来不及就丢帧）。
     */
    fun pushFrame(gen: Int, w: Int, h: Int, fill: (ByteArray) -> Unit) {
        if (gen != generation || w <= 0 || h <= 0) return
        synchronized(lock) {
            val n = w * h * 4
            if (width != w || height != h || back.size != n) {
                width = w; height = h
                back = ByteArray(n); ready = ByteArray(n); front = ByteArray(n)
                hasNew = false
            }
            fill(back)
            val t = ready; ready = back; back = t
            readyW = w; readyH = h
            hasNew = true
        }
        counter.incrementAndGet()
        if (posted.compareAndSet(false, true)) SwingUtilities.invokeLater { publish(gen) }
    }

    private fun publish(gen: Int) {
        posted.set(false)
        if (gen != generation) return
        val w: Int
        val h: Int
        val arr: ByteArray
        synchronized(lock) {
            if (!hasNew) return
            val t = front; front = ready; ready = t
            hasNew = false
            w = readyW; h = readyH; arr = front
        }
        try {
            // installPixels 会把数组拷进 Skia 自己的内存，front 下一帧可以接着用
            bitmap.installPixels(ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), arr, w * 4)
            image = bitmap.asComposeImageBitmap()
        } catch (_: Throwable) {
        }
    }

    private fun runOnUi(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) block() else SwingUtilities.invokeLater(block)
    }

    companion object {
        /** 纯绿抽样间隔（帧）。 */
        const val GREEN_SAMPLE_EVERY_FRAMES = 24

        /**
         * 一帧是不是「近乎纯色的饱和绿」（硬解绿屏的典型现场）：只看顶部 80%（避开解码缓冲底部对齐填充行），
         * 抽样约 2000 点，须全部满足 G>180、R<90、B<90，且所有抽样点的 G 极差 <=8。任一条件不满足即非纯绿帧。
         * 帧太小（<4096 像素）不判——抽样可信度不足，宁可不触发。
         */
        fun isUniformPureGreen(bgra: ByteArray, byteCount: Int): Boolean {
            val pixels = byteCount / 4
            if (pixels < 4096 || bgra.size < byteCount) return false
            val limit = pixels * 4 / 5
            val stride = maxOf(1, limit / 2000)
            var samples = 0
            var gMin = 255
            var gMax = 0
            var i = 0
            while (i < limit) {
                val idx = i * 4
                val b = bgra[idx].toInt() and 0xFF
                val g = bgra[idx + 1].toInt() and 0xFF
                val r = bgra[idx + 2].toInt() and 0xFF
                if (g <= 180 || r >= 90 || b >= 90) return false
                if (g < gMin) gMin = g
                if (g > gMax) gMax = g
                samples++
                i += stride
            }
            return samples >= 500 && gMax - gMin <= 8
        }
    }
}
