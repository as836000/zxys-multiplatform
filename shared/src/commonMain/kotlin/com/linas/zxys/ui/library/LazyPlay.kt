package com.linas.zxys.ui.library

import com.linas.zxys.data.library.Library
import com.linas.zxys.music.LxEngine
import com.linas.zxys.music.MfEngine
import com.linas.zxys.music.MusicKind
import com.linas.zxys.music.MusicStore
import com.linas.zxys.music.MusicTrack
import com.linas.zxys.ui.AppModel

/**
 * 0.4.37：资源库虚拟源（kind="library"）里「起播这一刻才取」的地址。
 * - zxlib://服务器/文件 → 123云盘 / PikPak 有时效直链；
 * - zxmusic://… → 洛雪音源 / MusicFree 插件现取歌曲地址（MF 可能带 UA / Referer）。
 */
object LazyPlay {
    const val MUSIC_SCHEME = "zxmusic://"

    fun isLazy(url: String): Boolean = Library.isLazy(url) || url.startsWith(MUSIC_SCHEME)

    fun musicUrl(t: MusicTrack): String =
        MUSIC_SCHEME + t.kind.id + "/" + com.linas.zxys.data.library.LibUrl.encodeSegment(t.source) + "/" +
            com.linas.zxys.data.library.LibUrl.encodeSegment(t.sourceName) + "/" + com.linas.zxys.data.library.LibUrl.encodeSegment(t.raw)

    fun parseMusic(url: String): MusicTrack? {
        val parts = url.removePrefix(MUSIC_SCHEME).split('/')
        if (parts.size < 4) return null
        val d = com.linas.zxys.data.library.LibUrl::decode
        return MusicTrack(MusicKind.of(parts[0]), d(parts[1]), d(parts[2]), "", "", raw = d(parts.drop(3).joinToString("/")))
    }

    suspend fun resolve(app: AppModel, url: String): Pair<String, Map<String, String>> {
        if (Library.isLazy(url)) return Library.resolveLazy(app.libStore, url)
        val t = parseMusic(url) ?: throw IllegalStateException("歌曲信息不完整")
        val store = MusicStore(app.stores)
        return if (t.kind == MusicKind.LX) LxEngine.resolve(store, t) to emptyMap() else MfEngine.mediaSource(store, t)
    }
}
