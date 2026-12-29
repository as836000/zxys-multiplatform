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
 * 媒体库 GET /Users/{uid}/Views；目录 GET /Users/{uid}/Items?ParentId=…；最新 GET /Users/{uid}/Items/Latest；
 * 海报 /Items/{id}/Images/Primary；播放 /Videos/{id}/stream.{容器}?static=true（直出原文件，不转码）。
 *
 * 认证：Jellyfin 用 `Authorization: MediaBrowser …, Token="…"`（10.11 起旧的 X-Emby-* / api_key 可被服务器关掉，12.0 默认关），
 * 地址里用 ApiKey=（另带 api_key= 兼容老版本）；Emby 用 `X-Emby-Authorization` + `X-Emby-Token`，地址里 api_key=。
 * 请求头只放 ASCII（OkHttp 拒收非 ASCII 头值），设备名不放中文。
 */
object EmbyClient {
    const val CLIENT = "ZXYS"

    data class Session(val token: String, val userId: String)

    private val sessions = HashMap<String, Session>()

    fun authValue(deviceId: String, version: String, token: String = ""): String {
        val dev = com.linas.zxys.platform.platformName().filter { it.code in 0x20..0x7E && it != '"' }.ifBlank { "Device" }
        val did = deviceId.filter { it.code in 0x20..0x7E && it != '"' }
        val ver = version.filter { it.code in 0x20..0x7E && it != '"' }
        return "MediaBrowser Client=\"$CLIENT\", Device=\"$dev\", DeviceId=\"$did\", Version=\"$ver\"" +
            (if (token.isNotEmpty()) ", Token=\"$token\"" else "")
    }

    fun headers(kind: LibKind, deviceId: String, version: String, token: String = ""): Map<String, String> {
        val auth = authValue(deviceId, version, token)
        return if (kind == LibKind.Jellyfin) mapOf("Authorization" to auth, "Accept" to "application/json")
        else buildMap {
            put("X-Emby-Authorization", auth)
            if (token.isNotEmpty()) put("X-Emby-Token", token)
            put("Accept", "application/json")
        }
    }

    /** 地址里的令牌参数（给播放器 / 海报，它们带不了每家不同的头）。 */
    fun tokenQuery(kind: LibKind, token: String): String =
        if (token.isEmpty()) "" else if (kind == LibKind.Jellyfin) "ApiKey=$token&api_key=$token" else "api_key=$token"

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

    fun streamUrl(s: LibServer, itemId: String, container: String, token: String, deviceId: String): String {
        val q = buildList {
            add("static=true"); add("MediaSourceId=" + LibUrl.encodeSegment(itemId))
            if (deviceId.isNotBlank()) add("DeviceId=" + LibUrl.encodeSegment(deviceId))
            tokenQuery(s.kind, token).takeIf { it.isNotEmpty() }?.let { add(it) }
        }.joinToString("&")
        return LibUrl.mediaBase(s) + "/Videos/" + LibUrl.encodeSegment(itemId) + "/stream." + containerExt(container) + "?" + q
    }

    // ---------------- 网络 ----------------

    fun cached(s: LibServer): Session? = sessions[s.id]
    fun forget(id: String) { sessions.remove(id) }

    suspend fun login(s: LibServer, deviceId: String, version: String): Session {
        if (s.user.isBlank()) throw LibException("${s.kind.label} 需要用户名（密码可空）")
        val r = Http.rawRequest(
            "POST", LibUrl.mediaBase(s) + "/Users/AuthenticateByName", loginBody(s.user, s.password),
            headers = headers(s.kind, deviceId, version),
        )
        when (r.code) {
            in 200..299 -> {}
            401, 403 -> throw LibException("用户名或密码不对（HTTP ${r.code}）")
            404 -> throw LibException("找不到 ${s.kind.label} 接口（HTTP 404），检查地址、端口")
            else -> throw LibException("登录失败：HTTP ${r.code}")
        }
        val sess = parseLogin(decodeText(r.bytes)) ?: throw LibException("登录回包看不懂，确认这是 ${s.kind.label} 服务器")
        sessions[s.id] = sess
        return sess
    }

    private suspend fun session(s: LibServer, deviceId: String, version: String): Session = cached(s) ?: login(s, deviceId, version)

    /** 带令牌 GET；401 时重新登录再试一次。 */
    private suspend fun getJson(s: LibServer, deviceId: String, version: String, pathAndQuery: (Session) -> String): Pair<String, Session> {
        var sess = session(s, deviceId, version)
        var r = Http.rawRequest("GET", LibUrl.mediaBase(s) + pathAndQuery(sess), headers = headers(s.kind, deviceId, version, sess.token))
        if (r.code == 401) {
            sessions.remove(s.id)
            sess = login(s, deviceId, version)
            r = Http.rawRequest("GET", LibUrl.mediaBase(s) + pathAndQuery(sess), headers = headers(s.kind, deviceId, version, sess.token))
        }
        if (r.code !in 200..299) throw LibException("${s.kind.label} 返回 HTTP ${r.code}")
        return decodeText(r.bytes) to sess
    }

    private const val FIELDS = "Fields=PrimaryImageAspectRatio,ProductionYear,Container,MediaType&EnableImageTypes=Primary&ImageTypeLimit=1"

    /** [parentId] 空 = 媒体库列表（Views）。 */
    suspend fun list(s: LibServer, parentId: String, deviceId: String, version: String): List<LibEntry> {
        val (text, sess) = getJson(s, deviceId, version) { se ->
            if (parentId.isEmpty()) "/Users/${se.userId}/Views"
            else "/Users/${se.userId}/Items?ParentId=${LibUrl.encodeSegment(parentId)}&SortBy=SortName&SortOrder=Ascending&$FIELDS"
        }
        return parseItems(text, s, sess.token)
    }

    suspend fun latest(s: LibServer, deviceId: String, version: String, limit: Int = 16): List<LibEntry> {
        val (text, sess) = getJson(s, deviceId, version) { se ->
            "/Users/${se.userId}/Items/Latest?Limit=$limit&$FIELDS"
        }
        return parseItems(text, s, sess.token)
    }
}
