package com.linas.zxys.platform

import com.linas.zxys.engine.VlcjPlayerEngine
import com.linas.zxys.engine.VlcjProfile

/**
 * 3期：桌面启动注入（desktopApp Main 调一次）：vlcj 播放器工厂（直播 LIVE 档 / 点播 VOD 档）、扫码推送、
 * 播放音量（手势右半边上下拖 / 滚轮 / +- 键调的都是播放器音量）。全屏由 desktopApp 按窗口状态注入。
 */
object ZxysDesktop {
    fun init() {
        PlayerEngines.factory = { live -> VlcjPlayerEngine(if (live) VlcjProfile.LIVE else VlcjProfile.VOD) }
        ScanPush.start = { onText -> startScanPushServer(onText) }
        DeviceControls.getVolume = { VlcjPlayerEngine.volume }
        DeviceControls.setVolume = { v ->
            VlcjPlayerEngine.volume = v.coerceIn(0f, 1f)
            VlcjPlayerEngine.current?.applyVolume()
        }
    }
}
