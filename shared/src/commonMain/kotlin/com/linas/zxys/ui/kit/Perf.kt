package com.linas.zxys.ui.kit

import androidx.compose.ui.graphics.FilterQuality

/**
 * 0.4.9：画面开销开关（默认值 = 正式行为）。CI 帧时冒烟（ZXYS_PERF=...）逐项关掉量出每一项的代价；
 * 桌面在 CPU（软件）渲染时把图片缩放降到双线性（[softwareMode]），见 desktopApp Main.kt。
 */
object PerfFlags {
    /** 背景图（胶片极光）。 */
    var backdrop = true
    /** 剧照四边淡出（整块离屏层）。 */
    var fade = true
    /** 液态玻璃渐变（关 = 纯色底）。 */
    var glass = true
    /** 焦点卡片阴影。 */
    var shadows = true
    /** 动画（焦点缩放、大图淡入淡出）。 */
    var animations = true
    /** 背景图 / 海报 / 大图的缩放质量。High 在 Skia 上是三次插值（CatmullRom），CPU 渲染时每帧整窗重算。 */
    var imageQuality: FilterQuality = FilterQuality.High
    /** 背景图按窗口像素预先「烤」好（缩放 + 暗罩一次画完，每帧 1:1 贴图）。桌面打开（ZxysDesktop.init）。 */
    var bakeBackdrop = false
    /** 桌面：本次启动的默认画质档（applySpec 复位用）。 */
    var defaultImageQuality: FilterQuality = FilterQuality.High
    var defaultBake = false
    /** 剧照淡出用离屏层（真透明淡出）；false = 往页面底色压渐变（CPU 渲染时用，省一整块离屏层）。 */
    var fadeOffscreen = true
    var defaultFadeOffscreen = true
    var scrim: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color(0xFF0A0B0F)
}

/** 冒烟用：逗号分隔 nobg,nofade,noglass,noshadow,noanim,norowwheel,bake,nobake,q=none|low|med|high；空串 = 全部默认。 */
fun PerfFlags.applySpec(spec: String) {
    backdrop = true; fade = true; glass = true; shadows = true; animations = true; imageQuality = defaultImageQuality; bakeBackdrop = defaultBake; fadeOffscreen = defaultFadeOffscreen
    ScrollTuning.rowWheelEnabled = true
    for (t in spec.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }) when {
        t == "nobg" -> backdrop = false
        t == "nofade" -> fade = false
        t == "noglass" -> glass = false
        t == "noshadow" -> shadows = false
        t == "noanim" -> animations = false
        t == "norowwheel" -> ScrollTuning.rowWheelEnabled = false
        t == "nobake" -> bakeBackdrop = false
        t == "bake" -> bakeBackdrop = true
        t == "scrimfade" -> fadeOffscreen = false
        t == "layerfade" -> fadeOffscreen = true
        t.startsWith("q=") -> imageQuality = when (t.substring(2)) {
            "none" -> FilterQuality.None; "low" -> FilterQuality.Low; "med" -> FilterQuality.Medium; else -> FilterQuality.High
        }
    }
}
