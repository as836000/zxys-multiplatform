package com.linas.zxys.data.library

import com.linas.zxys.data.Stores
import com.linas.zxys.data.mapJson
import com.linas.zxys.data.optBoolean
import com.linas.zxys.data.optInt
import com.linas.zxys.data.optJSONArray
import com.linas.zxys.data.optString
import com.linas.zxys.data.randomId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * 0.4.34「资源库」第一步：用户自己的 NAS / 媒体服务器（WebDAV、SMB、FTP、Emby、Jellyfin）。
 * 0.4.37：照旧 iOS「云盘」（CloudKind）补 Plex（Token）、123云盘（开放平台 Client ID/Secret）；
 * 另按用户要求加 PikPak（账号密码登录，旧版没有）。旧 iOS 的飞牛影视 / 115 / 光鸭 / 百度在旧版里未实现（CloudClientFactory 返回 nil），不加入口。
 */
enum class LibKind(val id: String, val label: String, val defaultPort: Int, val httpBased: Boolean) {
    WebDav("webdav", "WebDAV", 80, true),
    Smb("smb", "SMB", 445, false),
    Ftp("ftp", "FTP", 21, false),
    Emby("emby", "Emby", 8096, true),
    Jellyfin("jellyfin", "Jellyfin", 8096, true),
    Plex("plex", "Plex", 32400, true),
    Pan123("pan123", "123云盘", 443, true),
    PikPak("pikpak", "PikPak", 443, true);

    val isMediaServer: Boolean get() = this == Emby || this == Jellyfin

    /** 网盘类：不填服务器地址（固定走官方接口）。 */
    val isDrive: Boolean get() = this == Pan123 || this == PikPak

    /** 播放地址要现取（有时效的直链）：列表里先放 zxlib:// 占位，起播时再换。 */
    val lazyPlayUrl: Boolean get() = this == Pan123 || this == PikPak

    companion object {
        fun of(id: String): LibKind? = entries.firstOrNull { it.id == id }
    }
}

/**
 * 一个已添加的资源。[path]：WebDAV 起始路径（如 /dav）、SMB「共享名/子目录」、FTP 起始目录；Emby/Jellyfin 是服务器子路径（反代时用）。
 * [password] 只存在本机私有目录的 library_servers.json 里；toString 不带密码（防进日志）。
 */
data class LibServer(
    val id: String,
    val kind: LibKind,
    val name: String,
    val host: String,
    val port: Int = 0,
    val https: Boolean = false,
    val path: String = "",
    val user: String = "",
    val password: String = "",
    val anonymous: Boolean = false,
    /** PikPak 的 refresh_token（登录换来的，只存本机；不进 toString / 日志）。 */
    val token: String = "",
) {
    /** 实际端口（没填用默认：WebDAV https 443 / http 80，SMB 445，FTP 21，Emby/Jellyfin 8096）。 */
    val effectivePort: Int
        get() = when {
            port in 1..65535 -> port
            // 0.4.37：https 且没填端口 = 443（旧 iOS/安卓照填的地址直连；以前 Emby 这里错补成 8096，反代在 443 的服务器连不上）
            kind.httpBased && https -> 443
            else -> kind.defaultPort
        }

    val displayName: String get() = name.ifBlank { "${kind.label} · $host" }

    /** 给人看的地址（不含账号密码）。 */
    val addressLabel: String
        get() {
            if (kind.isDrive) return kind.label + " 官方接口"
            val scheme = when {
                kind.httpBased -> if (https) "https" else "http"
                kind == LibKind.Smb -> "smb"
                else -> "ftp"
            }
            val p = path.trim().trim('/')
            return "$scheme://$host:$effectivePort" + (if (p.isNotEmpty()) "/$p" else "")
        }

    val useAuth: Boolean get() = !anonymous && user.isNotBlank()

    override fun toString(): String = "LibServer(id=$id, kind=${kind.id}, name=$name, host=$host, port=$port, path=$path, user=$user, password=***, token=***)"

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id); put("kind", kind.id); put("name", name); put("host", host); put("port", port)
        put("https", https); put("path", path); put("user", user); put("password", password); put("anonymous", anonymous)
        if (token.isNotEmpty()) put("token", token)
    }

    companion object {
        fun fromJson(o: JsonObject): LibServer? {
            val kind = LibKind.of(o.optString("kind")) ?: return null
            val host = o.optString("host").trim()
            if (host.isEmpty() && !kind.isDrive) return null
            return LibServer(
                id = o.optString("id").ifBlank { randomId() }, kind = kind, name = o.optString("name"), host = host,
                port = o.optInt("port", 0), https = o.optBoolean("https", false), path = o.optString("path"),
                user = o.optString("user"), password = o.optString("password"), anonymous = o.optBoolean("anonymous", false), token = o.optString("token"),
            )
        }

        /**
         * 表单 → 资源。地址栏可以直接粘整条：`https://nas.local:5006/dav`、`192.168.1.5:8096`、`smb://nas/movies`。
         * 地址里带的协议 / 端口 / 路径优先于空着的端口栏和路径栏（端口栏填了以端口栏为准）。
         */
        fun fromForm(
            id: String, kind: LibKind, name: String, address: String, portText: String, pathText: String,
            user: String, password: String, anonymous: Boolean,
        ): LibServer {
            val a = parseAddress(address)
            // 0.4.37：地址里明写了 http:// 又没写端口 → 80（照旧版：地址原样用）；没写协议的才用默认端口（Emby 8096 等）
            val port = portText.trim().toIntOrNull()?.takeIf { it in 1..65535 }
                ?: a.port.takeIf { it > 0 }
                ?: if (a.explicitScheme && !a.https && kind.httpBased && kind != LibKind.WebDav) 80 else 0
            val path = pathText.trim().ifBlank { a.path }
            return LibServer(
                id = id.ifBlank { randomId() }, kind = kind, name = name.trim(), host = a.host, port = port,
                https = a.https, path = path, user = if (anonymous) "" else user.trim(), password = if (anonymous) "" else password,
                anonymous = anonymous,
            )
        }
    }
}

data class ParsedAddress(val host: String, val port: Int, val https: Boolean, val path: String, val explicitScheme: Boolean = false)

/** 「地址」栏解析：去协议、拆端口和路径；IPv6 方括号保留。 */
fun parseAddress(raw: String): ParsedAddress {
    var s = raw.trim()
    var https = false
    val schemeCut = s.indexOf("://")
    val explicit = schemeCut > 0
    if (schemeCut > 0) {
        https = s.substring(0, schemeCut).equals("https", true) || s.substring(0, schemeCut).equals("davs", true)
        s = s.substring(schemeCut + 3)
    }
    // 地址里误填的 user:pass@ 去掉（账号在专门的框里）
    val at = s.substringBefore('/').lastIndexOf('@')
    if (at >= 0) s = s.substring(at + 1)
    val slash = s.indexOf('/')
    val authority = if (slash >= 0) s.substring(0, slash) else s
    val path = if (slash >= 0) s.substring(slash).trim('/') else ""
    var host = authority
    var port = 0
    if (authority.startsWith("[")) {
        val end = authority.indexOf(']')
        if (end > 0) {
            host = authority.substring(0, end + 1)
            port = authority.substring(end + 1).removePrefix(":").toIntOrNull() ?: 0
        }
    } else if (authority.count { it == ':' } == 1) {
        host = authority.substringBefore(':')
        port = authority.substringAfter(':').toIntOrNull() ?: 0
    }
    return ParsedAddress(host.trim(), if (port in 1..65535) port else 0, https, path, explicit)
}

/** 目录里的一项。[loc]：WebDAV/SMB/FTP 是相对起始目录的路径（/ 分隔），Emby/Jellyfin 是条目 Id。 */
data class LibEntry(
    val name: String,
    val loc: String,
    val isDir: Boolean,
    val size: Long = -1,
    /** 海报（Emby/Jellyfin 服务器自带；WebDAV 等同目录 poster.jpg / 同名 jpg）。空 = 没有。 */
    val poster: String = "",
    /** Emby/Jellyfin：容器（mkv / mp4…），拼播放地址的后缀用。 */
    val container: String = "",
    val year: Int = 0,
    /** Emby/Jellyfin 条目类型（Movie / Series / Season / Episode / CollectionFolder…）。 */
    val type: String = "",
) {
    val isVideo: Boolean get() = !isDir && (type.isNotEmpty() || LibFiles.isVideo(name))
}

object LibFiles {
    val VIDEO_EXTS = setOf(
        "mp4", "mkv", "avi", "mov", "m4v", "ts", "m2ts", "mts", "flv", "wmv", "webm", "rmvb", "rm", "mpg", "mpeg",
        "vob", "3gp", "f4v", "iso", "strm", "m3u8",
    )
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp")
    val FOLDER_POSTERS = listOf("poster", "folder", "cover", "fanart")

    fun ext(name: String): String = name.substringAfterLast('.', "").lowercase()
    fun isVideo(name: String): Boolean = ext(name) in VIDEO_EXTS
    fun isImage(name: String): Boolean = ext(name) in IMAGE_EXTS
    fun baseName(name: String): String = if (name.contains('.')) name.substringBeforeLast('.') else name

    /** 目录海报：poster/folder/cover/fanart.jpg（按这个顺序）。 */
    fun folderPoster(entries: List<LibEntry>): LibEntry? =
        FOLDER_POSTERS.firstNotNullOfOrNull { p -> entries.firstOrNull { !it.isDir && isImage(it.name) && baseName(it.name).equals(p, true) } }

    /** 视频同名海报：「片名.jpg」「片名-poster.jpg」「片名.poster.jpg」。 */
    fun videoPoster(video: LibEntry, entries: List<LibEntry>): LibEntry? {
        val base = baseName(video.name)
        val names = listOf(base, "$base-poster", "$base.poster", "$base-thumb")
        return names.firstNotNullOfOrNull { n -> entries.firstOrNull { !it.isDir && isImage(it.name) && baseName(it.name).equals(n, true) } }
    }

    /** 目录在前、视频在后，各按名字自然排序（第2集排在第10集前）。只留文件夹和视频。 */
    fun sortForBrowse(entries: List<LibEntry>): List<LibEntry> {
        val dirs = entries.filter { it.isDir }.sortedWith { a, b -> naturalCompare(a.name, b.name) }
        val vids = entries.filter { !it.isDir && isVideo(it.name) }.sortedWith { a, b -> naturalCompare(a.name, b.name) }
        return dirs + vids
    }

    fun naturalCompare(a: String, b: String): Int {
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]; val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ei = i; while (ei < a.length && a[ei].isDigit()) ei++
                var ej = j; while (ej < b.length && b[ej].isDigit()) ej++
                val na = a.substring(i, ei).trimStart('0'); val nb = b.substring(j, ej).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb)
                if (c != 0) return c
                i = ei; j = ej
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++; j++
            }
        }
        return (a.length - i) - (b.length - j)
    }

    /** 相对路径拼接（/ 分隔，去多余斜杠）。 */
    fun join(dir: String, name: String): String {
        val d = dir.trim('/')
        val n = name.trim('/')
        return if (d.isEmpty()) n else if (n.isEmpty()) d else "$d/$n"
    }

    fun parent(loc: String): String = loc.trim('/').substringBeforeLast('/', "")
}

object LibAuth {
    @OptIn(ExperimentalEncodingApi::class)
    fun basic(user: String, password: String): String =
        "Basic " + Base64.encode("$user:$password".encodeToByteArray())

    /** WebDAV 请求头（匿名 = 空）。 */
    fun webDavHeaders(s: LibServer): Map<String, String> =
        if (s.useAuth) mapOf("Authorization" to basic(s.user, s.password)) else emptyMap()
}

/** 本地持久化：library_servers.json = {"deviceId": "...", "servers": [...]}。 */
class LibraryStore(private val stores: Stores) {
    private val file = "library_servers.json"

    private fun root(): JsonObject = stores.readObject(file)

    fun load(): List<LibServer> = root().optJSONArray("servers")?.mapJson { LibServer.fromJson(it) }?.filterNotNull() ?: emptyList()

    fun get(id: String): LibServer? = load().firstOrNull { it.id == id }

    /** Emby/Jellyfin 要的设备 Id：第一次用时生成，之后固定。 */
    fun deviceId(): String = stores.transaction {
        val r = root()
        r.optString("deviceId").ifBlank {
            val id = randomId()
            write(id, load())
            id
        }
    }

    fun upsert(s: LibServer): Unit = stores.transaction {
        val list = load().toMutableList()
        val i = list.indexOfFirst { it.id == s.id }
        if (i >= 0) list[i] = s else list.add(s)
        write(root().optString("deviceId"), list)
    }

    fun delete(id: String): Unit = stores.transaction {
        write(root().optString("deviceId"), load().filterNot { it.id == id })
    }

    private fun write(deviceId: String, list: List<LibServer>) {
        stores.writeObject(file, buildJsonObject {
            put("deviceId", deviceId)
            put("servers", JsonArray(list.map { it.toJson() }))
        })
    }
}
