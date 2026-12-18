package com.linas.zxys.data

import kotlin.concurrent.Volatile

/**
 * 画质增强（Lin 2026-12-18「4K 超分也安上去」）：真 AI 超分在盒子/iPhone 软解上跑不动，
 * 落地的是高质量缩放 + 轻锐化——iOS MPV 走 ewa_lanczossharp 缩放，安卓/桌面 libVLC 走 sharpen 滤镜。
 * ExoPlayer（SurfaceView 硬件合成直出）和 AVPlayer 没有滤镜管线，不硬上（硬上要换 GL 渲染链，盒子易崩）。
 * 默认关（盒子性能敏感），设置 → 播放 里开；下次起播生效。开关状态存 ui_prefs.json（AppModel 读写）。
 */
object VideoEnhance {
    @Volatile var enabled: Boolean = false
}
