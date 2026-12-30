package com.linas.zxys.data.library

import com.linas.zxys.data.Http
import com.linas.zxys.data.decodeText
import com.linas.zxys.data.mapJson
import com.linas.zxys.data.optInt
import com.linas.zxys.data.optJSONArray
import com.linas.zxys.data.optJSONObject
import com.linas.zxys.data.optLong
import com.linas.zxys.data.optString
import com.linas.zxys.data.parseJsonOrNull
import io.ktor.http.ContentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.ByteString.Companion.encodeUtf8

/** 资源库网络小工具（各家共用）。 */
object LibHttp {
    /**
     * 媒体服务器 / 网盘请求用的 UA：不用浏览器串（旧版 iOS/安卓走系统默认：CFNetwork / Dalvik）。
     * 空串 = 不设 UA，交给系统默认（iOS Darwin 引擎）。
     */
    fun clientUa(): String = libClientUa()

    /** Ktor 超时异常（有的版本是 CancellationException 子类）。 */
    fun isTimeout(e: Throwable): Boolean =
        e::class.simpleName in setOf("HttpRequestTimeoutException", "ConnectTimeoutException", "SocketTimeoutException", "TimeoutCancellationException")

    fun nowMs(): Long = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()

    fun md5Hex(s: String): String = s.encodeUtf8().md5().hex()

    /** 包一层：超时给中文、其它网络异常原样交给门面的 friendly()。 */
    suspend fun request(
        method: String, url: String, body: String? = null, headers: Map<String, String> = emptyMap(),
        contentType: ContentType = ContentType.Application.Json, timeoutMs: Long = 20_000,
    ): Http.RawResponse = try {
        Http.rawRequest(method, url, body, contentType, headers, timeoutMs)
    } catch (e: CancellationException) {
        if (isTimeout(e)) throw LibException("连接超时：服务器 ${timeoutMs / 1000} 秒没有回应") else throw e
    }
}

/** 平台默认 UA：安卓 = 系统 http.agent（Dalvik/…，旧 fix16 HttpURLConnection 同款）；iOS = 空（NSURLSession 默认）；桌面 = ZXYS/1.0。 */
expect fun libClientUa(): String

// =====================================================================================
// Plex：照旧 iOS PlexClient.swift / fix16 PlexClient —— Token 粘贴式，不收密码
// =====================================================================================
object PlexClient {
    fun headers(token: String): Map<String, String> = mapOf(
        "Accept" to "application/json", "X-Plex-Token" to token, "User-Agent" to LibHttp.clientUa(),
    )

    private fun needToken(s: LibServer): String {
        val t = s.password.trim()
        if (t.isEmpty()) throw LibException("没填 Token：去 Plex 网页版，打开任意影片详情 → 查看 XML，地址里 ?X-Plex-Token= 后面那串就是")
        return t
    }

    private suspend fun get(s: LibServer, path: String): JsonObject {
        val r = LibHttp.request("GET", LibUrl.mediaBase(s) + path, headers = headers(needToken(s)), timeoutMs = 30_000)
        when (r.code) {
            in 200..299 -> {}
            401, 403 -> throw LibException("Token 无效或过期，请重新填一次 Token")
            404 -> throw LibException("找不到这个位置，可能是地址填错了")
            else -> throw LibException("Plex 返回 HTTP ${r.code}")
        }
        return (parseJsonOrNull(decodeText(r.bytes)) as? JsonObject)?.optJSONObject("MediaContainer")
            ?: throw LibException("服务器返回的数据无法解析：确认这是 Plex 服务器地址（如 http://192.168.1.10:32400）")
    }

    /** 根 = 库分区（loc "section:<key>"）；文件夹 loc "metadata:<ratingKey>"；文件 loc = Part.key（播放地址就拼它）。 */
    suspend fun list(s: LibServer, loc: String): List<LibEntry> {
        if (loc.isEmpty()) {
            val c = get(s, "/library/sections")
            return (c.optJSONArray("Directory") ?: JsonArray(emptyList())).mapJson { d ->
                LibEntry(d.optString("title"), "section:" + d.optString("key"), isDir = true, type = "section")
            }.filter { it.name.isNotBlank() }.sortedWith { a, b -> LibFiles.naturalCompare(a.name, b.name) }
        }
        val base = when {
            loc.startsWith("section:") -> "/library/sections/${loc.removePrefix("section:")}/all"
            loc.startsWith("metadata:") -> "/library/metadata/${loc.removePrefix("metadata:")}/children"
            else -> throw LibException("找不到这个位置")
        }
        val all = ArrayList<JsonObject>()
        var start = 0
        var pages = 0
        while (pages < 50) {
            pages++
            val items = get(s, "$base?X-Plex-Container-Start=$start&X-Plex-Container-Size=500").optJSONArray("Metadata") ?: JsonArray(emptyList())
            items.forEach { (it as? JsonObject)?.let(all::add) }
            if (items.size < 500) break
            start += items.size
        }
        return parseMetadata(s, all)
    }

    fun parseMetadata(s: LibServer, items: List<JsonObject>): List<LibEntry> {
        val out = items.mapNotNull { m ->
            val type = m.optString("type")
            val title = m.optString("title").ifBlank { m.optString("ratingKey") }
            val thumb = m.optString("thumb").ifBlank { m.optString("parentThumb") }.ifBlank { m.optString("grandparentThumb") }
            val poster = if (thumb.startsWith("/")) LibUrl.mediaBase(s) + thumb + "?X-Plex-Token=" + LibUrl.encodeSegment(s.password.trim()) else ""
            if (type in setOf("show", "season", "collection", "playlist")) {
                return@mapNotNull LibEntry(title, "metadata:" + m.optString("ratingKey"), isDir = true, poster = poster, year = m.optInt("year", 0), type = type)
            }
            // 只列视频（movie / episode / clip）；音乐不在资源库里播
            if (type !in setOf("movie", "episode", "clip")) return@mapNotNull null
            val part = m.optJSONArray("Media")?.mapJson { it.optJSONArray("Part") }?.filterNotNull()?.flatMap { it.mapJson { p -> p } }?.firstOrNull()
                ?: return@mapNotNull null
            val key = part.optString("key")
            if (key.isBlank()) return@mapNotNull null
            var name = title
            if (type == "episode") {
                val n = m.optInt("index", 0)
                if (n > 0) name = "第${n}集 $name"
            }
            LibEntry(name, key, isDir = false, poster = poster, container = part.optString("container"), year = m.optInt("year", 0), type = type)
        }
        return out.filter { it.isDir }.sortedWith { a, b -> LibFiles.naturalCompare(a.name, b.name) } +
            out.filter { !it.isDir }.sortedWith { a, b -> LibFiles.naturalCompare(a.name, b.name) }
    }

    /** Part.key 按段编码（先解码防双重编码）+ ?X-Plex-Token=（交给播放器，只能放地址里，不打日志）。 */
    fun streamUrl(s: LibServer, partKey: String): String {
        val enc = partKey.split('/').joinToString("/") { seg -> if (seg.isEmpty()) "" else LibUrl.encodeSegment(LibUrl.decode(seg)) }
        return LibUrl.mediaBase(s) + enc + "?X-Plex-Token=" + LibUrl.encodeSegment(s.password.trim())
    }
}

// =====================================================================================
// 123云盘：照旧 iOS Pan123Client.swift / fix16 Pan123Client —— 官方开放平台，用户自己的 Client ID / Secret
// =====================================================================================
object Pan123Client {
    private const val BASE = "https://open-api.123pan.com"
    private data class Tok(val token: String, val expiresAt: Long)
    private val tokens = HashMap<String, Tok>()

    fun forget(id: String) { tokens.remove(id) }

    private suspend fun fetchToken(s: LibServer): String {
        if (s.user.isBlank() || s.password.isBlank()) throw LibException("没填 Client ID 或 Client Secret：去 123云盘开放平台建一个应用拿")
        val body = buildJsonObject { put("clientID", s.user.trim()); put("clientSecret", s.password) }.toString()
        val r = LibHttp.request("POST", "$BASE/api/v1/access_token", body, mapOf("Platform" to "open_platform"), timeoutMs = 30_000)
        if (r.code !in 200..299) throw LibException("123 换令牌失败：HTTP ${r.code}")
        val o = parseJsonOrNull(decodeText(r.bytes)) as? JsonObject ?: throw LibException("服务器返回的数据无法解析")
        if (o.optInt("code", -1) != 0) throw LibException(o.optString("message").ifBlank { "Client ID 或 Client Secret 不对，请检查连接设置" })
        val t = o.optJSONObject("data")?.optString("accessToken").orEmpty()
        if (t.isBlank()) throw LibException("服务器返回的数据无法解析")
        // 过期时间格式不定：按 55 分钟算，宁可多换一次（旧版解析不出时同样处理）
        tokens[s.id] = Tok(t, LibHttp.nowMs() + 55 * 60_000L)
        return t
    }

    private suspend fun token(s: LibServer): String = tokens[s.id]?.takeIf { it.expiresAt > LibHttp.nowMs() }?.token ?: fetchToken(s)

    private suspend fun get(s: LibServer, path: String, retry: Boolean = true): JsonObject {
        val r = LibHttp.request("GET", BASE + path, headers = mapOf("Platform" to "open_platform", "Authorization" to "Bearer ${token(s)}"), timeoutMs = 30_000)
        when (r.code) {
            in 200..299 -> {}
            401 -> if (retry) { tokens.remove(s.id); return get(s, path, false) } else throw LibException("Client ID 或 Client Secret 不对，请检查连接设置")
            403 -> throw LibException("Client ID 或 Client Secret 不对，请检查连接设置")
            429 -> throw LibException("123 请求太频繁，稍后再试")
            in 500..599 -> throw LibException("123 服务器出了点问题，稍后再试")
            404 -> throw LibException("找不到这个位置")
            else -> throw LibException("123 返回 HTTP ${r.code}")
        }
        val o = parseJsonOrNull(decodeText(r.bytes)) as? JsonObject ?: throw LibException("服务器返回的数据无法解析")
        if (o.optInt("code", -1) == 401 && retry) { tokens.remove(s.id); return get(s, path, false) }
        return o
    }

    suspend fun list(s: LibServer, loc: String): List<LibEntry> {
        val parent = loc.ifBlank { "0" }
        val out = ArrayList<LibEntry>()
        var last = 0L
        for (i in 0 until 50) {
            val o = get(s, "/api/v2/file/list?parentFileId=$parent&limit=100" + (if (last > 0) "&lastFileId=$last" else ""))
            if (o.optInt("code", -1) != 0) throw LibException(o.optString("message").ifBlank { "123 列目录失败" })
            val data = o.optJSONObject("data")
            val files = data?.optJSONArray("fileList") ?: JsonArray(emptyList())
            out += parseFiles(files)
            val next = data?.optLong("lastFileId", -1L) ?: -1L
            if (files.size < 100 || next <= 0 || next == last) break
            last = next
        }
        return LibFiles.sortForBrowse(out)
    }

    fun parseFiles(files: JsonArray): List<LibEntry> = files.mapJson { f ->
        if (f.optInt("trashed", 0) == 1) return@mapJson null
        val name = f.optString("filename").ifBlank { f.optString("fileName") }
        val id = f.optLong("fileId", 0L)
        if (name.isBlank() || id <= 0) null
        else LibEntry(name, id.toString(), isDir = f.optInt("type", 0) == 1, size = f.optLong("size", -1L))
    }.filterNotNull()

    /** 先直链（要先在网页端对文件夹开「直链空间」）；拿不到退到下载地址。有时效，拿到即用。 */
    suspend fun playUrl(s: LibServer, fileId: String): String {
        val d = runCatching { get(s, "/api/v1/direct-link/url?fileID=$fileId") }.getOrNull()
        d?.takeIf { it.optInt("code", -1) == 0 }?.optJSONObject("data")?.optString("url")?.takeIf { it.startsWith("http") }?.let { return it }
        val i = get(s, "/api/v1/file/download_info?fileId=$fileId")
        val data = i.takeIf { it.optInt("code", -1) == 0 }?.optJSONObject("data")
        val u = data?.optString("downloadUrl").orEmpty().ifBlank { data?.optString("DownloadURL").orEmpty() }
        if (u.startsWith("http")) return u
        throw LibException("拿不到播放地址：先在 123云盘网页端对这个文件夹右键启用直链空间，再回来播")
    }
}

// =====================================================================================
// PikPak：旧版没有，用户 2026-12-30 明确要。按开源 alist（AlistGo/alist drivers/pikpak）web 端流程实现：
// captcha/init → auth/signin（账号密码）→ refresh_token 续期 → drive/v1/files 列目录 → files/{id} 取 web_content_link / medias 播放地址。
// =====================================================================================
object PikPakClient {
    private const val CLIENT_ID = "YUMx5nI8ZU8Ap8pm"
    private const val CLIENT_SECRET = "dbw2OtmVEeuUvIptb1Coyg"
    private const val CLIENT_VERSION = "2.0.0"
    private const val PACKAGE_NAME = "mypikpak.com"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/117.0.0.0 Safari/537.36"
    private const val USER_API = "https://user.mypikpak.com"
    private const val DRIVE_API = "https://api-drive.mypikpak.com"
    private val ALGORITHMS = listOf(
        "C9qPpZLN8ucRTaTiUMWYS9cQvWOE", "+r6CQVxjzJV6LCV", "F", "pFJRC", "9WXYIDGrwTCz2OiVlgZa90qpECPD6olt",
        "/750aCr4lm/Sly/c", "RB+DT/gZCrbV", "", "CyLsf7hdkIRxRm215hl", "7xHvLi2tOYP0Y92b", "ZGTXXxu8E/MIWaEDB+Sm/",
        "1UI3", "E7fP5Pfijd+7K+t6Tg/NhuLq0eEUVChpJSkrKxpO", "ihtqpG6FMt65+Xk+tWUH2", "NhXXU9rg4XXdzo7u5o",
    )

    /** 内存会话（access_token / captcha_token / 用户 id）。refresh_token 存 LibServer.token（本机文件）。 */
    private class Sess(var access: String = "", var refresh: String = "", var captcha: String = "", var userId: String = "")
    private val sessions = HashMap<String, Sess>()

    fun forget(id: String) { sessions.remove(id) }

    /** 设备 Id：照 alist = md5(用户名+密码)。 */
    fun deviceId(s: LibServer): String = LibHttp.md5Hex(s.user + s.password)

    fun captchaSign(deviceId: String, timestamp: String): String {
        var str = CLIENT_ID + CLIENT_VERSION + PACKAGE_NAME + deviceId + timestamp
        for (a in ALGORITHMS) str = LibHttp.md5Hex(str + a)
        return "1.$str"
    }

    /** 登录前的验证 meta：邮箱 / 手机号 / 用户名（alist RefreshCaptchaTokenInLogin 同款判断）。 */
    fun loginMetaKey(user: String): String = when {
        Regex("""\w+([-+.]\w+)*@\w+([-.]\w+)*\.\w+([-.]\w+)*""").containsMatchIn(user) -> "email"
        user.length in 11..18 -> "phone_number"
        else -> "username"
    }

    private fun baseHeaders(s: LibServer, sess: Sess?): Map<String, String> = buildMap {
        put("User-Agent", UA)
        put("X-Device-ID", deviceId(s))
        sess?.captcha?.takeIf { it.isNotEmpty() }?.let { put("X-Captcha-Token", it) }
        sess?.access?.takeIf { it.isNotEmpty() }?.let { put("Authorization", "Bearer $it") }
    }

    private class ApiError(val code: Int, val desc: String) : Exception(desc)

    private fun parse(r: Http.RawResponse): JsonObject {
        val o = parseJsonOrNull(decodeText(r.bytes)) as? JsonObject
            ?: throw LibException(if (r.code in 200..299) "PikPak 返回的数据无法解析" else "PikPak 返回 HTTP ${r.code}")
        val code = o.optInt("error_code", 0)
        if (code != 0 || (r.code !in 200..299 && o.optString("error").isNotEmpty())) {
            throw ApiError(code, o.optString("error_description").ifBlank { o.optString("error") }.ifBlank { "HTTP ${r.code}" })
        }
        return o
    }

    private suspend fun refreshCaptcha(s: LibServer, sess: Sess, action: String, meta: JsonObject) {
        val body = buildJsonObject {
            put("action", action)
            put("captcha_token", sess.captcha)
            put("client_id", CLIENT_ID)
            put("device_id", deviceId(s))
            put("meta", meta)
            put("redirect_uri", "xlaccsdk01://xbase.cloud/callback?state=harbor")
        }.toString()
        val o = try {
            parse(LibHttp.request("POST", "$USER_API/v1/shield/captcha/init?client_id=$CLIENT_ID", body, baseHeaders(s, sess)))
        } catch (e: ApiError) {
            throw LibException("PikPak 验证失败：${e.desc}")
        }
        if (o.optString("url").isNotBlank()) {
            // 需要人机验证（滑块 / 短信等）——纯接口过不去，如实告诉用户
            throw LibException("PikPak 要求人机验证，这里没法完成：请先在 PikPak 官方 App 或网页用这个账号登录一次（过了验证），过一会再回来保存")
        }
        sess.captcha = o.optString("captcha_token")
    }

    private suspend fun captchaAfterLogin(s: LibServer, sess: Sess, action: String) {
        val ts = LibHttp.nowMs().toString()
        refreshCaptcha(s, sess, action, buildJsonObject {
            put("client_version", CLIENT_VERSION); put("package_name", PACKAGE_NAME); put("user_id", sess.userId)
            put("timestamp", ts); put("captcha_sign", captchaSign(deviceId(s), ts))
        })
    }

    private suspend fun signIn(store: LibraryStore, s: LibServer, sess: Sess) {
        if (s.user.isBlank() || s.password.isEmpty()) throw LibException("PikPak 要填账号（邮箱 / 手机号）和密码")
        val url = "$USER_API/v1/auth/signin"
        sess.captcha = ""
        refreshCaptcha(s, sess, "POST:/v1/auth/signin", buildJsonObject { put(loginMetaKey(s.user.trim()), s.user.trim()) })
        val body = buildJsonObject {
            put("captcha_token", sess.captcha); put("client_id", CLIENT_ID); put("client_secret", CLIENT_SECRET)
            put("username", s.user.trim()); put("password", s.password)
        }.toString()
        val o = try {
            parse(LibHttp.request("POST", "$url?client_id=$CLIENT_ID", body, mapOf("User-Agent" to UA, "X-Device-ID" to deviceId(s))))
        } catch (e: ApiError) {
            throw LibException("PikPak 登录失败：${e.desc}")
        }
        acceptTokens(store, s, sess, o)
    }

    private fun acceptTokens(store: LibraryStore, s: LibServer, sess: Sess, o: JsonObject) {
        sess.access = o.optString("access_token")
        sess.refresh = o.optString("refresh_token")
        sess.userId = o.optString("sub")
        if (sess.access.isBlank()) throw LibException("PikPak 登录回包里没有令牌")
        // refresh_token 只存本机（library_servers.json）
        store.get(s.id)?.let { cur -> if (cur.token != sess.refresh) store.upsert(cur.copy(token = sess.refresh)) }
    }

    /** refresh_token 续期；失效（4126 等）就用账号密码重登。 */
    private suspend fun refresh(store: LibraryStore, s: LibServer, sess: Sess) {
        val rt = sess.refresh.ifBlank { store.get(s.id)?.token.orEmpty().ifBlank { s.token } }
        if (rt.isBlank()) { signIn(store, s, sess); return }
        val body = buildJsonObject {
            put("client_id", CLIENT_ID); put("client_secret", CLIENT_SECRET); put("grant_type", "refresh_token"); put("refresh_token", rt)
        }.toString()
        try {
            acceptTokens(store, s, sess, parse(LibHttp.request("POST", "$USER_API/v1/auth/token?client_id=$CLIENT_ID", body, mapOf("X-Device-ID" to deviceId(s)))))
        } catch (e: ApiError) {
            signIn(store, s, sess)
        }
    }

    private suspend fun ready(store: LibraryStore, s: LibServer): Sess {
        sessions[s.id]?.takeIf { it.access.isNotEmpty() }?.let { return it }
        val sess = Sess()
        refresh(store, s, sess)
        captchaAfterLogin(s, sess, "GET:/drive/v1/files")
        sessions[s.id] = sess
        return sess
    }

    /** 带令牌 GET：令牌过期（4122/4121/16）续期重试，验证码过期（9）刷新重试，各一次。 */
    private suspend fun driveGet(store: LibraryStore, s: LibServer, path: String, actionPath: String): JsonObject {
        var sess = ready(store, s)
        repeat(3) {
            try {
                return parse(LibHttp.request("GET", DRIVE_API + path, headers = baseHeaders(s, sess), timeoutMs = 30_000))
            } catch (e: ApiError) {
                when (e.code) {
                    4122, 4121, 16 -> { refresh(store, s, sess); captchaAfterLogin(s, sess, "GET:$actionPath") }
                    9 -> captchaAfterLogin(s, sess, "GET:$actionPath")
                    10 -> throw LibException("PikPak：操作太频繁，稍后再试")
                    else -> throw LibException("PikPak：${e.desc}")
                }
            }
        }
        throw LibException("PikPak 登录状态异常，编辑这个资源重新保存一次")
    }

    private const val FILTERS = """{"phase":{"eq":"PHASE_TYPE_COMPLETE"},"trashed":{"eq":false}}"""

    suspend fun list(store: LibraryStore, s: LibServer, loc: String): List<LibEntry> {
        val out = ArrayList<LibEntry>()
        var page = ""
        var pages = 0
        do {
            pages++
            val q = "parent_id=" + LibUrl.encodeSegment(loc) + "&thumbnail_size=SIZE_LARGE&with_audit=true&limit=100&filters=" +
                LibUrl.encodeSegment(FILTERS) + (if (page.isNotEmpty()) "&page_token=" + LibUrl.encodeSegment(page) else "")
            val o = driveGet(store, s, "/drive/v1/files?$q", "/drive/v1/files")
            out += parseFiles(o.optJSONArray("files") ?: JsonArray(emptyList()))
            page = o.optString("next_page_token")
        } while (page.isNotEmpty() && pages < 50)
        return LibFiles.sortForBrowse(out).let { sorted ->
            // sortForBrowse 只留文件夹和常见视频后缀；PikPak 标了视频 mime 的也留
            val extra = out.filter { !it.isDir && !LibFiles.isVideo(it.name) && it.type == "video" }
            sorted + extra.sortedWith { a, b -> LibFiles.naturalCompare(a.name, b.name) }
        }
    }

    fun parseFiles(files: JsonArray): List<LibEntry> = files.mapJson { f ->
        val id = f.optString("id")
        val name = f.optString("name")
        if (id.isBlank() || name.isBlank()) null
        else LibEntry(
            name, id, isDir = f.optString("kind") == "drive#folder", size = f.optString("size").toLongOrNull() ?: -1L,
            poster = f.optString("thumbnail_link"), type = if (f.optString("mime_type").startsWith("video/")) "video" else "",
        )
    }.filterNotNull()

    /** 播放地址：优先转码缓存（medias[0].link.url），没有用原文件 web_content_link（alist Link 同款）。有时效，拿到即用。 */
    suspend fun playUrl(store: LibraryStore, s: LibServer, fileId: String): String {
        val path = "/drive/v1/files/" + LibUrl.encodeSegment(fileId)
        val o = driveGet(store, s, "$path?_magic=2021&usage=CACHE&thumbnail_size=SIZE_LARGE", path)
        val media = o.optJSONArray("medias")?.mapJson { it.optJSONObject("link")?.optString("url").orEmpty() }?.firstOrNull { it.startsWith("http") }
        val u = media ?: o.optString("web_content_link")
        if (!u.startsWith("http")) throw LibException("PikPak 没给播放地址（文件可能还在处理或已被删除）")
        return u
    }

    /** 单测用：captcha/init 回包要不要人机验证。 */
    fun isNeedVerify(o: JsonObject): Boolean = o.optString("url").isNotBlank()
}
