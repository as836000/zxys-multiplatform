package com.linas.zxys.platform

import platform.UIKit.UIView

/**
 * 3期 iOS：MPV 播放器由 Swift 实现（iosApp/iosApp/MPV/MPVNativePlayer.swift，MPVKit 1.1.0），
 * Kotlin 这边只认这几个接口；Swift 启动时把工厂传给 MainViewController(factory)。
 *
 * 方法名故意不用 set/get 开头（ObjC 导出到 Swift 时不跟属性存取器撞名）。
 * 线程：全部在主线程调用；Swift 的事件也回到主线程再调 [NativeVideoListener.onEvent]。
 */
interface NativeVideoPlayer {
    /** 画面视图（OpenGL ES 渲染 mpv 帧）。PlayerSurface 用 UIKitView 挂上去。 */
    fun view(): UIView

    fun attach(listener: NativeVideoListener?)

    /**
     * 载入并起播（loadfile replace，异步）。
     * @param headerFields 额外请求头，每行一个 `Name: value`（UA / Referer 走单独参数）
     * @param startSec >0 时从这里起播（mpv `start`）
     */
    fun load(url: String, userAgent: String, referrer: String, headerFields: String, startSec: Double, speed: Double)

    fun pauseVideo(paused: Boolean)

    /**
     * 纯音频（音乐）：进后台只停 GL 绘制/displayLink，不 pause 音频；影视传 false，进后台照旧 pause。
     * 每次 load 前由 MpvPlayerEngine 按 PlayRequest.audioOnly 下发。
     */
    fun setAudioOnly(audioOnly: Boolean)
    fun seekTo(sec: Double)
    fun seekBy(sec: Double)
    fun changeSpeed(speed: Double)

    /** 运行时改 mpv 属性（panscan / keepaspect / video-aspect-override / video-unscaled …）。 */
    fun putProperty(name: String, value: String)

    /** 读 double 属性（time-pos / duration / estimated-frame-number …），读不到返回 NaN。 */
    fun readDouble(name: String): Double

    /** 读 flag 属性（paused-for-cache / seeking / core-idle …），读不到 false。 */
    fun readFlag(name: String): Boolean

    /** 停流（不销毁）。 */
    fun stopVideo()

    /** 销毁：停渲染、释放 render context、销毁 mpv（后台线程等事件循环退出）。 */
    fun destroyPlayer()
}

/**
 * Swift → Kotlin 事件：
 * - `loaded`：文件读到了（还没出画面）
 * - `playing`：这一路第一次出画面（或纯音频起播）
 * - `restart`：起播 / 拖动后重新开始出帧（引擎记活动）
 * - `ended`：播完（EOF）
 * - `error`：打不开 / 播错，detail = 最近的 mpv 错误日志
 * - `activity`：缓存/进度有动静（看门狗用）
 */
interface NativeVideoListener {
    fun onEvent(kind: String, detail: String)
}

/** Swift 实现（MPVPlayerFactory）。live=true 用直播缓存档。返回 null = MPV 起不来（引擎报错）。 */
interface NativeVideoPlayerFactory {
    fun create(live: Boolean): NativeVideoPlayer?
}

/** Swift 注入的工厂（MainViewController 里设置）。 */
object IosPlayers {
    var nativeFactory: NativeVideoPlayerFactory? = null
}
