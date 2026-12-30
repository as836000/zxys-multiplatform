package com.linas.zxys.data.library

import com.linas.zxys.data.Episode
import com.linas.zxys.data.ioDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * SMB / FTP 要本机原生库 + 本地代理（安卓、Mac、Windows：smbj + 自带 FTP 客户端，经 127.0.0.1 本地代理给播放器）。
 * iOS 没有 JVM 库，这两种这版不显示（见 notes）。
 */
expect object LibNative {
    val supportsSmb: Boolean
    val supportsFtp: Boolean

    /** 列目录（阻塞，调用方放 IO 线程）。 */
    fun list(s: LibServer, loc: String): List<LibEntry>

    /** 文件 → 本机代理播放地址（http://127.0.0.1:端口/proxy/…），不支持 / 代理起不来返回 null。地址里不带账号密码。 */
    fun streamUrl(s: LibServer, loc: String): String?
}

/** FTP LIST 回包解析（Unix `ls -l` 与 Windows/IIS DOS 两种格式）。纯函数，四端共用、可单测。 */
object FtpListParser {
    private val unixRe = Regex("""^([\-dlbcps])([rwxsStT\-]{9})[+@.]?\s+\d+\s+(\S+\s+)?(\S+\s+)?(\d+)\s+(\w{3}\s+\d{1,2}\s+(?:\d{1,2}:\d{2}|\d{4}))\s+(.+)$""")
    private val dosRe = Regex("""^(\d{1,2}-\d{1,2}-\d{2,4})\s+(\d{1,2}:\d{2}\s*[AaPp]?[Mm]?)\s+(<DIR>|\d+)\s+(.+)$""")

    fun parseLine(line: String): LibEntry? {
        val l = line.trimEnd('\r', '\n')
        if (l.isBlank() || l.startsWith("total ", true)) return null
        unixRe.find(l)?.let { m ->
            val t = m.groupValues[1]
            var name = m.groupValues[7]
            val isLink = t == "l"
            if (isLink) name = name.substringBefore(" -> ")
            if (name == "." || name == "..") return null
            // 链接到目录还是文件看不出：名字像视频就当文件，否则当目录（点进去失败会提示）
            val isDir = t == "d" || (isLink && !LibFiles.isVideo(name) && !LibFiles.isImage(name))
            val size = m.groupValues[5].toLongOrNull() ?: -1L
            return LibEntry(name, name, isDir, if (isDir) -1 else size)
        }
        dosRe.find(l)?.let { m ->
            val name = m.groupValues[4]
            if (name == "." || name == "..") return null
            val dir = m.groupValues[3].equals("<DIR>", true)
            return LibEntry(name, name, dir, if (dir) -1 else m.groupValues[3].toLongOrNull() ?: -1L)
        }
        return null
    }

    fun parse(text: String): List<LibEntry> = text.split('\n').mapNotNull { parseLine(it) }
}

/** 资源库门面：按类型分派列目录、拼播放地址。 */
object Library {
    var version: String = com.linas.zxys.platform.AppInfo.VERSION_NAME

    /** 本端能加的类型（＋ 菜单只列这些）。 */
    fun supportedKinds(): List<LibKind> = LibKind.entries.filter { supported(it) }

    fun supported(k: LibKind): Boolean = when (k) {
        LibKind.Smb -> LibNative.supportsSmb
        LibKind.Ftp -> LibNative.supportsFtp
        else -> true
    }

    /** 一页目录：条目（文件夹在前、视频在后）+ 这个目录的海报（poster.jpg / folder.jpg…，没有为空）。 */
    data class Listing(val entries: List<LibEntry>, val folderPoster: String = "")

    /** 一次列目录的总时限：超过就报超时（0.4.37：不再无限转圈）。 */
    const val LIST_TIMEOUT_MS = 60_000L

    suspend fun list(store: LibraryStore, s: LibServer, loc: String): Listing = withContext(ioDispatcher) {
        try {
            kotlinx.coroutines.withTimeout(LIST_TIMEOUT_MS) {
                when (s.kind) {
                    LibKind.WebDav -> filesListing(s, WebDavClient.list(s, loc))
                    LibKind.Emby, LibKind.Jellyfin -> Listing(EmbyClient.list(s, loc, store.deviceId()))
                    LibKind.Plex -> Listing(PlexClient.list(s, loc))
                    LibKind.Pan123 -> Listing(Pan123Client.list(s, loc))
                    LibKind.PikPak -> Listing(PikPakClient.list(store, s, loc))
                    LibKind.Smb, LibKind.Ftp -> {
                        if (!supported(s.kind)) throw LibException("这台设备暂不支持 ${s.kind.label}")
                        filesListing(s, LibNative.list(s, loc))
                    }
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw LibException("连接超时（${LIST_TIMEOUT_MS / 1000} 秒没有结果）：检查地址、端口、网络")
        } catch (e: CancellationException) {
            if (LibHttp.isTimeout(e)) throw LibException("连接超时：检查地址、端口、网络")
            throw e
        } catch (e: LibException) {
            throw e
        } catch (e: Throwable) {
            throw LibException(friendly(e))
        }
    }

    /** 测试连接（添加 / 编辑「保存」前先连一下，连通了才保存——旧版「测试连接」同款）。成功返回 null，失败返回原因。 */
    suspend fun test(store: LibraryStore, s: LibServer): String? = try {
        forget(s.id)
        list(store, s, "")
        null
    } catch (e: LibException) {
        e.message ?: "连接失败"
    }

    /** 删掉 / 改了资源后清内存里的登录态。 */
    fun forget(id: String) {
        EmbyClient.forget(id); Pan123Client.forget(id); PikPakClient.forget(id)
    }

    private fun filesListing(s: LibServer, raw: List<LibEntry>): Listing = Listing(withPosters(s, raw), folderPosterUrl(s, raw))

    /** 同目录海报：目录里的 poster/folder.jpg 不显示成条目，视频带上同名 jpg。 */
    fun withPosters(s: LibServer, raw: List<LibEntry>): List<LibEntry> {
        val sorted = LibFiles.sortForBrowse(raw)
        return sorted.map { e ->
            if (e.isDir || e.poster.isNotEmpty()) e
            else LibFiles.videoPoster(e, raw)?.let { p -> imageUrl(s, p.loc)?.let { e.copy(poster = it) } } ?: e
        }
    }

    /** 目录海报地址（poster.jpg / folder.jpg…）；没有返回空。 */
    fun folderPosterUrl(s: LibServer, entriesRaw: List<LibEntry>): String =
        LibFiles.folderPoster(entriesRaw)?.let { imageUrl(s, it.loc) }.orEmpty()

    /** 图片地址：WebDAV 直连（认证头另给），SMB/FTP 走本地代理。 */
    fun imageUrl(s: LibServer, loc: String): String? = when (s.kind) {
        LibKind.WebDav -> LibUrl.webDav(s, loc, dir = false)
        LibKind.Smb, LibKind.Ftp -> LibNative.streamUrl(s, loc)
        else -> null
    }

    /** 图片 / 播放要带的请求头（WebDAV Basic；其它地址自带令牌或走本地代理）。 */
    fun requestHeaders(s: LibServer): Map<String, String> = if (s.kind == LibKind.WebDav) LibAuth.webDavHeaders(s) else emptyMap()

    /** 一个视频 → 播放器地址（网盘类先给 zxlib:// 占位，起播时 [resolveLazy] 现取直链）。 */
    fun playUrl(store: LibraryStore, s: LibServer, e: LibEntry): String? = when (s.kind) {
        LibKind.WebDav -> LibUrl.webDav(s, e.loc, dir = false)
        LibKind.Smb, LibKind.Ftp -> LibNative.streamUrl(s, e.loc)
        LibKind.Emby, LibKind.Jellyfin -> EmbyClient.cached(s)?.let { EmbyClient.streamUrl(s, e.loc, e.container, it.token) }
        LibKind.Plex -> PlexClient.streamUrl(s, e.loc)
        LibKind.Pan123, LibKind.PikPak -> lazyUrl(s.id, e.loc)
    }

    /** 当前目录的视频 → 播放列表（下一集照常走）。 */
    fun episodes(store: LibraryStore, s: LibServer, entries: List<LibEntry>): List<Pair<LibEntry, Episode>> =
        entries.filter { it.isVideo }.mapNotNull { e -> playUrl(store, s, e)?.let { e to Episode(LibFiles.baseName(e.name).ifBlank { e.name }, it) } }

    const val LAZY_SCHEME = "zxlib://"

    fun lazyUrl(serverId: String, loc: String): String = LAZY_SCHEME + LibUrl.encodeSegment(serverId) + "/" + LibUrl.encodeSegment(loc)

    fun isLazy(url: String): Boolean = url.startsWith(LAZY_SCHEME)

    /** zxlib://服务器/文件 → (直链, 请求头)。只在播放器起播时调（PlayerController，资源库虚拟源）。 */
    suspend fun resolveLazy(store: LibraryStore, url: String): Pair<String, Map<String, String>> = withContext(ioDispatcher) {
        val rest = url.removePrefix(LAZY_SCHEME)
        val sid = LibUrl.decode(rest.substringBefore('/'))
        val loc = LibUrl.decode(rest.substringAfter('/', ""))
        val s = store.get(sid) ?: throw LibException("这个资源已被删除")
        try {
            kotlinx.coroutines.withTimeout(45_000) {
                when (s.kind) {
                    LibKind.Pan123 -> Pan123Client.playUrl(s, loc) to emptyMap()
                    LibKind.PikPak -> PikPakClient.playUrl(store, s, loc) to emptyMap()
                    else -> throw LibException("不支持的资源类型")
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw LibException("取播放地址超时")
        }
    }

    fun friendly(e: Throwable): String {
        val m = (e.message ?: "").replace(Regex("""://[^/\s@]*@"""), "://")
        val low = (e::class.simpleName ?: "") + " " + m.lowercase()
        return when {
            low.contains("timeout") || low.contains("timed out") -> "连接超时：检查地址、端口，设备和服务器要在同一网络"
            low.contains("refused") -> "连接被拒绝：端口不对或服务没开"
            low.contains("unknownhost") || low.contains("unresolved") || low.contains("nodename") -> "找不到这个地址"
            low.contains("logon_failure") || low.contains("access_denied") || low.contains("530") -> "用户名或密码不对"
            low.contains("bad_network_name") -> "共享名不存在（路径第一段要填共享名）"
            m.isNotBlank() -> "连接失败：" + m.take(120)
            else -> "连接失败：" + (e::class.simpleName ?: "未知错误")
        }
    }
}
