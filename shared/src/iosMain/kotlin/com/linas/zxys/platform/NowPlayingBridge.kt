package com.linas.zxys.platform

/**
 * 音乐后台播放的 iOS 桥：Swift 实现（iosApp/iosApp/NowPlayingCenter.swift，照旧版 AudioPlayer.swift 的
 * MPNowPlayingInfoCenter + MPRemoteCommandCenter + AVAudioSession 写法），启动时经
 * MainViewController(factory, nowPlaying) 注入，和 MPV 工厂同一条路。
 * MainViewController 把它接到共享层 Hooks 的 NowPlaying 钩子上；安卓/桌面不注入即空实现。
 * 方法名不用 set/get 开头（ObjC 导出到 Swift 时不跟属性存取器撞名，同 NativeVideoPlayer）。
 */
interface IosNowPlaying {
    fun attachListener(listener: IosNowPlayingListener?)

    /** 刷锁屏信息；封面由 Swift 侧异步下载，不阻塞调用方。durationSec 为 0 表示未知。 */
    fun update(
        title: String,
        artist: String,
        album: String,
        coverUrl: String,
        positionSec: Double,
        durationSec: Double,
        playing: Boolean,
        rate: Double,
        hasNext: Boolean,
        hasPrevious: Boolean,
    )

    /** 清锁屏信息（离开音乐页）。 */
    fun clear()

    /** 起播切音频会话：music=true 用 .playback/.default，false 用 .playback/.moviePlayback，两者都重新 setActive。 */
    fun activateSession(music: Boolean)
}

/**
 * Swift 远程命令 → Kotlin：kind 为 play / pause / toggle / next / previous / seek（seek 时 value 为目标秒数）。
 * 返回 false = 当前不适用（没在播音乐、没有下一首等），Swift 回 commandFailed。
 */
interface IosNowPlayingListener {
    fun onCommand(kind: String, value: Double): Boolean
}
