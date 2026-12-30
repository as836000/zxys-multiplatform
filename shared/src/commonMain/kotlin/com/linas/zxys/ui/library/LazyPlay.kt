package com.linas.zxys.ui.library

import com.linas.zxys.data.library.Library
import com.linas.zxys.data.library.LibUrl
import com.linas.zxys.music.LxEngine
import com.linas.zxys.music.MfEngine
import com.linas.zxys.music.MusicKind
import com.linas.zxys.music.MusicLyricFallback
import com.linas.zxys.music.MusicLyricText
import com.linas.zxys.music.MusicStore
import com.linas.zxys.music.MusicTrack
import com.linas.zxys.ui.AppModel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * 0.4.37：资源库虚拟源（kind="library"）里「起播这一刻才取」的地址。
 * - zxlib://服务器/文件 → 123云盘 / PikPak 有时效直链；
 * - zxmusic://… → 洛雪音源 / MusicFree 插件现取歌曲地址（MF 可能带 UA / Referer）。
 *
 * zxmusic 段序：kind / source / sourceName / raw / title / artist / album / cover / durationSec，
 * 每段百分号编码（raw 是交还脚本的 JSON）。后五段是音乐播放页画封面、歌名、歌词用的；
 * 旧四段格式（只有 raw）仍认，歌名歌手为空时播放页退回集名显示。
 */
object LazyPlay {
    const val MUSIC_SCHEME = "zxmusic://"

    fun isLazy(url: String): Boolean = Library.isLazy(url) || url.startsWith(MUSIC_SCHEME)

    fun isMusic(url: String): Boolean = url.startsWith(MUSIC_SCHEME)

    fun musicUrl(t: MusicTrack): String =
        MUSIC_SCHEME + listOf(
            t.kind.id, t.source, t.sourceName, t.raw, t.title, t.artist, t.album, t.cover, t.durationSec.toString(),
        ).joinToString("/") { LibUrl.encodeSegment(it) }

    fun parseMusic(url: String): MusicTrack? {
        if (!isMusic(url)) return null
        val parts = url.removePrefix(MUSIC_SCHEME).split('/')
        if (parts.size < 4) return null
        fun d(i: Int): String = parts.getOrNull(i)?.let { LibUrl.decode(it) } ?: ""
        return MusicTrack(
            kind = MusicKind.of(d(0)),
            source = d(1),
            sourceName = d(2),
            title = d(4),
            artist = d(5),
            album = d(6),
            durationSec = d(8).toIntOrNull() ?: 0,
            cover = d(7),
            raw = d(3),
        )
    }

    suspend fun resolve(app: AppModel, url: String): Pair<String, Map<String, String>> {
        if (Library.isLazy(url)) return Library.resolveLazy(app.libStore, url)
        val t = parseMusic(url) ?: throw IllegalStateException("歌曲信息不完整")
        val store = MusicStore(app.stores)
        return if (t.kind == MusicKind.LX) LxEngine.resolve(store, t) to emptyMap() else MfEngine.mediaSource(store, t)
    }

    /** 现取歌词（LX lyric 动作 / MF getLyric，空了设备端兜底）；拿不到回 null，播放页显示暂无歌词。 */
    suspend fun lyric(app: AppModel, url: String): MusicLyricText? = lyricAndCover(app, url).first

    /**
     * 歌词 + 补封面：先问脚本 / 插件（LX / MF 都走这里），回空再设备端直连兜底
     * （酷我 → 酷狗 → LRCLIB，绝不走音乐台）。
     * 曲目没封面时，酷我搜索与问脚本并行跑：脚本有词就用同一次搜索的专辑图补封面，
     * 脚本没词就把搜好的候选交给兜底，不重复搜。回的封面只在原曲目没封面时才有值。
     */
    suspend fun lyricAndCover(app: AppModel, url: String): Pair<MusicLyricText?, String> {
        val t = parseMusic(url) ?: return null to ""
        val store = MusicStore(app.stores)
        return coroutineScope {
            val kuwo = if (t.cover.isBlank() && t.title.isNotBlank()) {
                async { MusicLyricFallback.kuwoSearch(t) }
            } else null
            var primary = if (t.kind == MusicKind.LX) LxEngine.lyric(store, t) else MfEngine.lyric(store, t)
            // 保险：引擎层没下完的外链在这里再下一次，链接本身绝不进显示层
            val p0 = primary
            if (p0 != null && p0.lyric.isBlank() && p0.link.isNotBlank()) {
                primary = MusicLyricFallback.downloadLink(p0.link)
                    ?.let { it.copy(tlyric = it.tlyric.ifBlank { p0.tlyric }) }
            }
            if (primary != null && primary.lyric.isNotBlank()) {
                return@coroutineScope primary to (kuwo?.await()?.cover.orEmpty())
            }
            val prefetched = kuwo?.await()
            val fallback = MusicLyricFallback.fetch(
                t,
                prefetchedKuwo = prefetched,
                kuwoSearched = kuwo != null,
            )
            val lyric = fallback.lyric.takeIf { it.lyric.isNotBlank() }
                ?: primary?.takeIf { it.tlyric.isNotBlank() }
            lyric to fallback.cover
        }
    }
}
