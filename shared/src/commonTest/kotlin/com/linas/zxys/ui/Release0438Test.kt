package com.linas.zxys.ui

import com.linas.zxys.data.Stores
import com.linas.zxys.data.randomId
import com.linas.zxys.platform.AppInfo
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 0.4.38：音乐播放页定版（美女花海背景＋原封面＋三行歌词＋喜欢）、设置页「播放」四项入口移除
 * （功能与存档保留，画质增强默认开并搬到播放页菜单）、影视页顶部加搜索入口、聚合开关挪进搜索页。
 */
class Release0438Test {
    @Test
    fun version() {
        assertEquals("0.4.38", AppInfo.VERSION_NAME)
        assertEquals(51, AppInfo.VERSION_CODE)
    }

    @Test
    fun musicLikesRoundTrip() {
        val s = Stores(("/t/" + randomId()).toPath(), FakeFileSystem())
        assertTrue(s.loadMusicLikes().isEmpty())
        s.saveMusicLikes(listOf("music://a", "music://b"))
        assertEquals(listOf("music://a", "music://b"), s.loadMusicLikes())
        s.saveMusicLikes(listOf("music://b"))
        assertEquals(listOf("music://b"), s.loadMusicLikes())
    }

    @Test
    fun aggSearchDefaultOnAndTogglePersists() {
        val s = Stores(("/t/" + randomId()).toPath(), FakeFileSystem())
        assertTrue(s.loadAggSearch())
        s.saveAggSearch(false)
        assertFalse(s.loadAggSearch())
        s.saveAggSearch(true)
        assertTrue(s.loadAggSearch())
    }
}
