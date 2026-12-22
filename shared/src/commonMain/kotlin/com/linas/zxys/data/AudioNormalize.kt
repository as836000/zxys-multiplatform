package com.linas.zxys.data

import kotlin.concurrent.Volatile

/**
 * 音量均衡（Lin 2026-12-22 定）：采集视频与直播音量忽大忽小，源压片无统一标准、采集改不了，
 * 播放器实时均衡——响的压低、小的拉高，点播直播都管。默认开（他定要管），设置 → 播放可关，下次起播生效。
 * 接法：安卓/桌面 libVLC 走 normvol 滤镜；iOS MPV 走 dynaudnorm；安卓 ExoPlayer/ExoPlayer2 走系统
 * LoudnessEnhancer（增益+限幅，API 19+，魔盒能用）。AVPlayer / 桌面系统原生没有滤镜管线，不生效（切备用内核生效）。
 * 都是轻量音频滤镜，盒子性能影响小。开关状态存 ui_prefs.json（AppModel 读写）。
 */
object AudioNormalize {
    @Volatile var enabled: Boolean = true
}
