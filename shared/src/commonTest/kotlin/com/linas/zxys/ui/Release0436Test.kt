package com.linas.zxys.ui

import com.linas.zxys.platform.AppInfo
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 0.4.36：只修电视盒子（天猫魔盒 M17）。ExoPlayer2 + Guava 打包期重定位（不受系统旧 Guava 影响）、
 * 盒子路径 libVLC 本地 m3u8 先试 avformat、自检缺项完整写进闪退日志。安卓侧核对见 androidUnitTest
 * Exo2BoxPathTest（重定位 jar 扫描、完整缺项写法、盒子 libVLC 选项）。
 */
class Release0436Test {
    @Test
    fun versionIs0436() {
        assertEquals("0.4.36", AppInfo.VERSION_NAME)
        assertEquals(49, AppInfo.VERSION_CODE)
    }
}
