package com.linas.zxys.data.library

import com.linas.zxys.data.Http
import com.linas.zxys.data.decodeText
import com.linas.zxys.data.mapJson
import com.linas.zxys.data.optBoolean
import com.linas.zxys.data.optInt
import com.linas.zxys.data.optJSONArray
import com.linas.zxys.data.optJSONObject
import com.linas.zxys.data.optString
import com.linas.zxys.data.parseJsonOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Emby / Jellyfin 官方 REST（两家同源）：
 * 登录 POST /Users/AuthenticateByName → AccessToken + User.Id；
 * 媒体库 GET /Users/{uid}/Views；目录 GET /Users/{uid}/Items?ParentId=…（分页 200）；
 * 海报 /Items/{id}/Images/Primary；播放 /Videos/{id}/stream.{容器}?Static=true&api_key=…（直出原文件，不转码）。
 *
 * 0.4.37 照旧版（iOS MediaServerClient.swift / 安卓 fix16 CloudClients.kt MediaServerClient，用户说旧版能连上）对齐：
 * - Emby 认证头写 `X-Emby-Authorization: Emby Client="ZXYS", Device="<设备>", DeviceId="…", Version="1.0"`（以前写成 MediaBrowser 前缀）+ `X-Emby-Token`；
 *   Jellyfin 写 `Authorization: MediaBrowser …`；
 * - 不再带浏览器 UA（以前全局 UA 是 Chrome/Safari 浏览器串，旧版是系统默认 Dalvik / CFNetwork）：不少公开 Emby 反代按 UA 拦浏览器；
 * - 播放地址只带 Static=true + 令牌（去掉 MediaSourceId / DeviceId，和旧版一样让服务器挑默认版本）；
 * - https 没写端口 = 443（见 LibServer.effectivePort）；
 * - 登录 / 请求 20 秒超时，失败给明确中文原因（门面 Library.list 另有整体超时，不会无限转圈）。
 */
object EmbyClient {
    const val CLIENT = "ZXYS"
    const val CLIENT_VERSION = "1.0"

    data class Session(val token: String, val userId: String)

    private val sessions = HashMap<String, Session>()

    /** 旧版设备名：安卓 "Android"、iOS "iPhone"；桌面按系统。只放 ASCII。 */
    fun deviceName(): String {
        val p = com.linas.zxys.platform.platformName().lowercase()
        return when {
            p.startsWith("android") -> "Android"
            p.startsWith("ios") -> "iPhone"
            p.contains("mac") -> "Mac"
            p.contains("windows") -> "Windows"
            else -> "Desktop"
        }
    }

    fun authValue(kind: LibKind, deviceId: String, token: String = ""): String {
        val did = deviceId.filter { it.code in 0x20..0x7E && it != '"' }
        val scheme = if (kind == LibKind.Jellyfin) "MediaBrowser" else "Emby"
        return "$scheme Client=\"$CLIENT\", Device=\"${deviceName()}\", DeviceId=\"$did\", Version=\"$CLIENT_VERSION\"" +
            (if (token.isNotEmpty()) ", Token=\"$token\"" else "")
    }

    fun headers(kind: LibKind, deviceId: String, token: String = ""): Map<String, String> {
        val auth = authValue(kind, deviceId, token)
        return buildMap {
            if (kind == LibKind.Jellyfin) put("Authorization", auth)
            else {
                put("X-Emby-Authorization", auth)
                if (token.isNotEmpty()) put("X-Emby-Token", token)
            }
            put("Accept", "application/json")
            // 不带浏览器 UA：空串 = 用系统默认（安卓 Dalvik 串见 LibHttp.clientUa）
            put("User-Agent", LibHttp.clientUa())
        }
    }

    /** 地址里的令牌参数（给播放器 / 海报，它们带不了每家不同的头）。 */
    fun tokenQuery(kind: LibKind, token: String): String =
        if (token.isEmpty()) "" else if (kind == LibKind.Jellyfin) "ApiKey=$token" else "api_key=$token"

    fun loginBody(user: String, password: String): String = buildJsonObject {
        put("Username", user); put("Pw", password)
    }.toString()

    fun parseLogin(text: String): Session? {
        val o = parseJsonOrNull(text) as? JsonObject ?: return null
        val token = o.optString("AccessToken")
        val uid = o.optJSONObject("User")?.optString("Id").orEmpty().ifBlank { o.optString("UserId") }
        return if (token.isNotBlank() && uid.isNotBlank()) Session(token, uid) else null
    }

    /** Items 回包：{"Items":[…]} 或直接数组（/Items/Latest）。 */
    fun parseItems(text: String, s: LibServer, token: String): List<LibEntry> {
        val root = parseJsonOrNull(text)
        val arr: JsonArray = when (root) {
            is JsonArray -> root
            is JsonObject -> root.optJSONArray("Items") ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        return arr.mapJson { o -> itemToEntry(o, s, token) }.filterNotNull()
    }

    private val PLAYABLE_TYPES = setOf("Movie", "Episode", "Video", "MusicVideo", "Trailer")
    private val FOLDER_TYPES = setOf("CollectionFolder", "UserView", "Folder", "BoxSet", "Series", "Season", "AggregateFolder")

    private fun itemToEntry(o: JsonObject, s: LibServer, token: String): LibEntry? {
        val id = o.optString("Id")
        if (id.isBlank()) return null
        val type = o.optString("Type")
        val media = o.optString("MediaType")
        val isFolder = o.optBoolean("IsFolder", false) || type in FOLDER_TYPES
        // 音乐、照片、有声书等不是视频的条目不列
        if (!isFolder && !(type in PLAYABLE_TYPES || media.equals("Video", true))) return null
        if (!isFolder && media.isNotEmpty() && !media.equals("Video", true)) return null
        val coll = o.optString("CollectionType")
        if (isFolder && coll in setOf("music", "photos", "books", "audiobooks", "playlists", "livetv")) return null
        var name = o.optString("Name")
        if (type == "Episode") {
            val n = o.optInt("IndexNumber", 0)
            if (n > 0) name = "第${n}集 $name"
        }
        val hasPrimary = o.optJSONObject("ImageTags")?.optString("Primary").orEmpty().isNotBlank()
        val seriesPoster = if (!hasPrimary && type == "Episode") o.optString("SeriesId") else ""
        val poster = when {
            hasPrimary -> posterUrl(s, id, token, o.optJSONObject("ImageTags")?.optString("Primary").orEmpty())
            seriesPoster.isNotBlank() -> posterUrl(s, seriesPoster, token, "")
            else -> ""
        }
        return LibEntry(
            name = name, loc = id, isDir = isFolder, size = -1, poster = poster,
            container = o.optString("Container"), year = o.optInt("ProductionYear", 0), type = type,
        )
    }

    fun posterUrl(s: LibServer, itemId: String, token: String, tag: String): String {
        val q = buildList {
            add("maxHeight=480"); add("quality=90")
            if (tag.isNotBlank()) add("tag=$tag")
            tokenQuery(s.kind, token).takeIf { it.isNotEmpty() }?.let { add(it) }
        }.joinToString("&")
        return LibUrl.mediaBase(s) + "/Items/" + LibUrl.encodeSegment(itemId) + "/Images/Primary?" + q
    }

    /** 容器 → 播放地址后缀（「mkv,webm」这类取第一个认识的）。 */
    fun containerExt(container: String): String {
        val parts = container.lowercase().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val known = if ("mp4" in parts) "mp4" else parts.firstOrNull { it in LibFiles.VIDEO_EXTS && it != "strm" && it != "iso" }
        return when {
            known != null -> known
            parts.any { it == "mpegts" } -> "ts"
            parts.any { it == "matroska" } -> "mkv"
            parts.any { it == "mov" || it == "mp4" || it == "m4v" } -> "mp4"
            else -> "mkv"
        }
    }

    fun streamUrl(s: LibServer, itemId: String, container: String, token: String): String {
        val q = buildList {
            add("Static=true")
            tokenQuery(s.kind, token).takeIf { it.isNotEmpty() }?.let { add(it) }
        }.joinToString("&")
        return LibUrl.mediaBase(s) + "/Videos/" + LibUrl.encodeSegment(itemId) + "/stream." + containerExt(container) + "?" + q
    }

    // ---------------- 网络 ----------------

    fun cached(s: LibServer): Session? = sessions[s.id]
    fun forget(id: String) { sessions.remove(id) }

    suspend fun login(s: LibServer, deviceId: String): Session {
        if (s.user.isBlank()) throw LibException("${s.kind.label} 需要用户名（密码可空）")
        val r = try {
            Http.rawRequest(
                "POST", LibUrl.mediaBase(s) + "/Users/AuthenticateByName", loginBody(s.user, s.password),
                headers = headers(s.kind, deviceId), timeoutMs = TIMEOUT_MS,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (LibHttp.isTimeout(e)) throw LibException("连接超时：${LibUrl.mediaBase(s)} 没有回应（检查地址、端口、https）") else throw e
        }
        when (r.code) {
            in 200..299 -> {}
            401, 403 -> throw LibException("账号或密码不对（HTTP ${r.code}）")
            404 -> throw LibException("找不到 ${s.kind.label} 登录接口（HTTP 404）：检查地址、端口；反代带子路径的填到「子路径」")
            else -> throw LibException("登录失败：服务器回了 HTTP ${r.code}")
        }
        val sess = parseLogin(decodeText(r.bytes)) ?: throw LibException("服务器返回的数据无法解析：确认这是 ${s.kind.label} 服务器地址")
        sessions[s.id] = sess
        return sess
    }

    private const val TIMEOUT_MS = 20_000L

    private suspend fun session(s: LibServer, deviceId: String): Session = cached(s) ?: login(s, deviceId)

    private suspend fun get(s: LibServer, deviceId: String, url: String, token: String) = try {
        Http.rawRequest("GET", url, headers = headers(s.kind, deviceId, token), timeoutMs = TIMEOUT_MS)
    } catch (e: kotlinx.coroutines.CancellationException) {
        if (LibHttp.isTimeout(e)) throw LibException("连接超时：服务器没有回应") else throw e
    }

    /** 带令牌 GET；401 时重新登录再试一次。 */
    private suspend fun getJson(s: LibServer, deviceId: String, pathAndQuery: (Session) -> String): Pair<String, Session> {
        var sess = session(s, deviceId)
        var r = get(s, deviceId, LibUrl.mediaBase(s) + pathAndQuery(sess), sess.token)
        if (r.code == 401) {
            sessions.remove(s.id)
            sess = login(s, deviceId)
            r = get(s, deviceId, LibUrl.mediaBase(s) + pathAndQuery(sess), sess.token)
        }
        when (r.code) {
            in 200..299 -> {}
            401, 403 -> throw LibException("登录过期或没有权限（HTTP ${r.code}），编辑资源重新保存一次")
            404 -> throw LibException("找不到这个位置（HTTP 404）")
            else -> throw LibException("${s.kind.label} 返回 HTTP ${r.code}")
        }
        return decodeText(r.bytes) to sess
    }

    private const val FIELDS = "Fields=PrimaryImageAspectRatio,ProductionYear,Container,MediaType&EnableImageTypes=Primary&ImageTypeLimit=1"

    /** [parentId] 空 = 媒体库列表（Views）。目录分页拉（200 一页，最多 50 页，同旧版）。 */
    suspend fun list(s: LibServer, parentId: String, deviceId: String): List<LibEntry> {
        if (parentId.isEmpty()) {
            val (text, sess) = getJson(s, deviceId) { se -> "/Users/${se.userId}/Views" }
            return parseItems(text, s, sess.token)
        }
        val out = ArrayList<LibEntry>()
        var start = 0
        var pages = 0
        while (pages < 50) {
            pages++
            val (text, sess) = getJson(s, deviceId) { se ->
                "/Users/${se.userId}/Items?ParentId=${LibUrl.encodeSegment(parentId)}&SortBy=SortName&SortOrder=Ascending&StartIndex=$start&Limit=200&$FIELDS"
            }
            val raw = rawCount(text)
            out += parseItems(text, s, sess.token)
            if (raw < 200) break
            start += raw
        }
        return out.distinctBy { it.loc }
    }

    private fun rawCount(text: String): Int = when (val root = parseJsonOrNull(text)) {
        is JsonArray -> root.size
        is JsonObject -> root.optJSONArray("Items")?.size ?: 0
        else -> 0
    }
}
