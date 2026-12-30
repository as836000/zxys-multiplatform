package com.linas.zxys.data.library

import com.linas.zxys.data.Stores
import com.linas.zxys.data.randomId
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryTest {
    private fun newStores() = Stores(("/t/" + randomId()).toPath(), FakeFileSystem())

    // ---------------- 配置 / 持久化 ----------------

    @Test
    fun serverJsonRoundTripKeepsPasswordButToStringHidesIt() {
        val s = LibServer("a1", LibKind.Smb, "家里 NAS", "192.168.1.5", 4450, false, "movies/电影", "me", "p@ss:wörd", false)
        val back = LibServer.fromJson(s.toJson())
        assertEquals(s, back)
        assertFalse(s.toString().contains("p@ss"))
        assertTrue(s.toString().contains("***"))
    }

    @Test
    fun badJsonIgnored() {
        val st = newStores()
        st.writeRaw("library_servers.json", """{"servers":[{"kind":"feiniu","host":"x"},{"kind":"ftp","host":""},{"kind":"ftp","host":"h","id":"f"}]}""")
        val list = LibraryStore(st).load()
        assertEquals(listOf("f"), list.map { it.id })
    }

    @Test
    fun storeUpsertDeleteAndStableDeviceId() {
        val st = newStores()
        val store = LibraryStore(st)
        val dev = store.deviceId()
        assertTrue(dev.isNotBlank())
        assertEquals(dev, store.deviceId())
        store.upsert(LibServer("a", LibKind.WebDav, "", "nas"))
        store.upsert(LibServer("b", LibKind.Emby, "", "emby", user = "u"))
        store.upsert(LibServer("a", LibKind.WebDav, "改名", "nas"))
        assertEquals(listOf("a", "b"), store.load().map { it.id })
        assertEquals("改名", store.get("a")?.name)
        store.delete("a")
        assertEquals(listOf("b"), store.load().map { it.id })
        assertEquals(dev, store.deviceId())
    }

    @Test
    fun addressParsing() {
        assertEquals(ParsedAddress("192.168.1.5", 0, false, ""), parseAddress("192.168.1.5"))
        assertEquals(ParsedAddress("nas.local", 5006, true, "dav/movies", true), parseAddress("https://nas.local:5006/dav/movies/"))
        assertEquals(ParsedAddress("emby", 8920, false, "", true), parseAddress(" http://emby:8920 "))
        assertEquals(ParsedAddress("nas", 0, false, "share", true), parseAddress("smb://user:pw@nas/share"))
        assertEquals(ParsedAddress("[fe80::1]", 445, false, ""), parseAddress("[fe80::1]:445"))
    }

    @Test
    fun formBuildsServer() {
        val s = LibServer.fromForm("", LibKind.WebDav, " 家 ", "https://nas:5006/dav", "", "", "me", "pw", false)
        assertEquals("nas", s.host); assertEquals(5006, s.port); assertTrue(s.https); assertEquals("dav", s.path)
        assertEquals("家", s.name); assertTrue(s.id.isNotBlank())
        val portField = LibServer.fromForm("x", LibKind.Ftp, "", "ftp.example.com:2121", "21", "pub", "me", "pw", true)
        assertEquals(21, portField.port); assertEquals("pub", portField.path)
        // 匿名：不存账号密码
        assertEquals("", portField.user); assertEquals("", portField.password); assertFalse(portField.useAuth)
    }

    @Test
    fun effectivePorts() {
        assertEquals(80, LibServer("1", LibKind.WebDav, "", "h").effectivePort)
        assertEquals(443, LibServer("1", LibKind.WebDav, "", "h", https = true).effectivePort)
        assertEquals(445, LibServer("1", LibKind.Smb, "", "h").effectivePort)
        assertEquals(21, LibServer("1", LibKind.Ftp, "", "h").effectivePort)
        assertEquals(8096, LibServer("1", LibKind.Jellyfin, "", "h").effectivePort)
        assertEquals(9000, LibServer("1", LibKind.Emby, "", "h", port = 9000).effectivePort)
        // 0.4.37：https 没写端口 = 443（以前 Emby/Jellyfin 错补 8096，反代在 443 的连不上）
        assertEquals(443, LibServer("1", LibKind.Emby, "", "h", https = true).effectivePort)
        assertEquals(32400, LibServer("1", LibKind.Plex, "", "h").effectivePort)
    }

    // ---------------- URL / 认证 ----------------

    @Test
    fun basicAuthHeader() {
        assertEquals("Basic dXNlcjpwYXNz", LibAuth.basic("user", "pass"))
        assertEquals(mapOf("Authorization" to "Basic dXNlcjpwYXNz"), LibAuth.webDavHeaders(LibServer("1", LibKind.WebDav, "", "h", user = "user", password = "pass")))
        assertTrue(LibAuth.webDavHeaders(LibServer("1", LibKind.WebDav, "", "h", user = "user", password = "pass", anonymous = true)).isEmpty())
    }

    @Test
    fun webDavUrlsEncodeChineseAndSpaces() {
        val s = LibServer("1", LibKind.WebDav, "", "nas", 5005, false, "/dav/")
        assertEquals("http://nas:5005/dav/%E7%94%B5%E5%BD%B1/A%20B%23.mkv", LibUrl.webDav(s, "电影/A B#.mkv", dir = false))
        assertEquals("http://nas:5005/dav/", LibUrl.webDav(s, "", dir = true))
        val tls = LibServer("1", LibKind.WebDav, "", "nas", 443, true)
        assertEquals("https://nas/", LibUrl.webDav(tls, "", dir = true).let { if (it.endsWith("/")) it else "$it/" })
        assertEquals("电影/A B#.mkv", LibUrl.decode("%E7%94%B5%E5%BD%B1/A%20B%23.mkv"))
    }

    @Test
    fun webDavMultiStatusParse() {
        val xml = """<?xml version="1.0" encoding="utf-8"?>
<D:multistatus xmlns:D="DAV:">
 <D:response><D:href>/dav/%E7%94%B5%E5%BD%B1/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>
 <D:response><D:href>/dav/%E7%94%B5%E5%BD%B1/%E7%AC%AC2%E9%9B%86.mkv</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>1048576</D:getcontentlength></D:prop></D:propstat></D:response>
 <D:response><D:href>http://nas:5005/dav/%E7%94%B5%E5%BD%B1/Season%201/</D:href><D:propstat><D:prop><D:displayname>Season 1</D:displayname><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>
 <D:response><D:href>/dav/%E7%94%B5%E5%BD%B1/poster.jpg</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>2048</D:getcontentlength></D:prop></D:propstat></D:response>
</D:multistatus>"""
        val list = WebDavClient.parseMultiStatus(xml, "dav/%E7%94%B5%E5%BD%B1/")
        assertEquals(listOf("第2集.mkv", "Season 1", "poster.jpg"), list.map { it.name })
        assertEquals(1048576L, list[0].size)
        assertFalse(list[0].isDir)
        assertTrue(list[1].isDir)
    }

    // ---------------- Emby / Jellyfin ----------------

    @Test
    fun embyAuthHeadersPerServer() {
        // 0.4.37 照旧版：Emby 用 "Emby …" 前缀、Version="1.0"；Jellyfin 用 MediaBrowser
        val a = EmbyClient.authValue(LibKind.Emby, "dev-1", "tok")
        assertTrue(a.startsWith("Emby Client=\"ZXYS\""))
        assertTrue(a.contains("DeviceId=\"dev-1\"") && a.contains("Version=\"1.0\"") && a.endsWith("Token=\"tok\""))
        assertTrue(a.all { it.code in 0x20..0x7E }) // 只放 ASCII（OkHttp 拒收非 ASCII 头）
        assertTrue(EmbyClient.authValue(LibKind.Jellyfin, "d").startsWith("MediaBrowser Client=\"ZXYS\""))
        val jf = EmbyClient.headers(LibKind.Jellyfin, "d", "t")
        assertTrue(jf.containsKey("Authorization") && !jf.containsKey("X-Emby-Token") && !jf.containsKey("X-Emby-Authorization"))
        val em = EmbyClient.headers(LibKind.Emby, "d", "t")
        assertEquals("t", em["X-Emby-Token"]); assertTrue(em["X-Emby-Authorization"]!!.startsWith("Emby "))
        assertFalse(EmbyClient.headers(LibKind.Emby, "d").containsKey("X-Emby-Token"))
        // 不带浏览器 UA（旧版是系统默认 UA；不少公开 Emby 反代拦浏览器）
        assertFalse(em["User-Agent"].orEmpty().contains("Mozilla"))
    }

    @Test
    fun embyLoginParse() {
        val s = EmbyClient.parseLogin("""{"User":{"Id":"u42","Name":"me"},"AccessToken":"abc","ServerId":"s"}""")
        assertEquals(EmbyClient.Session("abc", "u42"), s)
        assertNull(EmbyClient.parseLogin("""{"error":1}"""))
        assertTrue(EmbyClient.loginBody("me", "p\"w").contains("\"Pw\":\"p\\\"w\""))
    }

    @Test
    fun embyItemsParse() {
        val s = LibServer("1", LibKind.Emby, "", "emby", 8096)
        val json = """{"Items":[
          {"Id":"v1","Name":"电影","Type":"CollectionFolder","IsFolder":true,"CollectionType":"movies","ImageTags":{"Primary":"t1"}},
          {"Id":"m1","Name":"音乐","Type":"CollectionFolder","IsFolder":true,"CollectionType":"music"},
          {"Id":"x1","Name":"星际穿越","Type":"Movie","IsFolder":false,"MediaType":"Video","Container":"mkv","ProductionYear":2014,"ImageTags":{"Primary":"p9"}},
          {"Id":"e3","Name":"归来","Type":"Episode","IsFolder":false,"IndexNumber":3,"SeriesId":"s1","MediaType":"Video","Container":"mp4"},
          {"Id":"a1","Name":"歌","Type":"Audio","IsFolder":false,"MediaType":"Audio"}
        ],"TotalRecordCount":5}"""
        val list = EmbyClient.parseItems(json, s, "tok")
        assertEquals(listOf("电影", "星际穿越", "第3集 归来"), list.map { it.name })
        assertTrue(list[0].isDir); assertFalse(list[1].isDir); assertTrue(list[1].isVideo)
        assertEquals(2014, list[1].year)
        assertEquals("http://emby:8096/Items/x1/Images/Primary?maxHeight=480&quality=90&tag=p9&api_key=tok", list[1].poster)
        // 单集没图用剧的海报
        assertTrue(list[2].poster.contains("/Items/s1/Images/Primary"))
        // /Items/Latest 回的是数组
        assertEquals(1, EmbyClient.parseItems("""[{"Id":"x","Name":"n","Type":"Movie","MediaType":"Video"}]""", s, "").size)
    }

    @Test
    fun streamUrls() {
        val em = LibServer("1", LibKind.Emby, "", "emby", 8096)
        assertEquals("http://emby:8096/Videos/x1/stream.mkv?Static=true&api_key=tok", EmbyClient.streamUrl(em, "x1", "mkv", "tok"))
        val jf = LibServer("1", LibKind.Jellyfin, "", "jf", 443, https = true, path = "jellyfin")
        assertEquals("https://jf/jellyfin/Videos/x1/stream.mp4?Static=true&ApiKey=tok", EmbyClient.streamUrl(jf, "x1", "mov,mp4,m4a,3gp,3g2,mj2", "tok"))
        assertEquals("mkv", EmbyClient.containerExt(""))
        assertEquals("ts", EmbyClient.containerExt("mpegts"))
        assertEquals("avi", EmbyClient.containerExt("avi"))
    }

    // ---------------- FTP / 文件 ----------------

    @Test
    fun ftpListUnixAndDos() {
        val text = """total 12
drwxr-xr-x    2 ftp      ftp          4096 Jan 01 12:00 电影
-rw-r--r--    1 ftp      ftp    1073741824 Dec 31  2025 A Movie (2024).mkv
lrwxrwxrwx    1 0        0              10 Mar  3 09:15 link -> /mnt/x
drwxr-xr-x    2 ftp      ftp          4096 Jan 01 12:00 .
12-25-24  08:30PM       <DIR>          Season 1
12-25-24  08:31PM            123456789 ep01.mp4
"""
        val list = FtpListParser.parse(text)
        assertEquals(listOf("电影", "A Movie (2024).mkv", "link", "Season 1", "ep01.mp4"), list.map { it.name })
        assertTrue(list[0].isDir); assertEquals(1073741824L, list[1].size); assertTrue(list[2].isDir)
        assertTrue(list[3].isDir); assertEquals(123456789L, list[4].size)
    }

    @Test
    fun browseSortingAndPosters() {
        val raw = listOf(
            LibEntry("第10集.mkv", "d/第10集.mkv", false), LibEntry("第2集.mkv", "d/第2集.mkv", false),
            LibEntry("说明.txt", "d/说明.txt", false), LibEntry("Extras", "d/Extras", true),
            LibEntry("poster.jpg", "d/poster.jpg", false), LibEntry("第2集.jpg", "d/第2集.jpg", false),
        )
        assertEquals(listOf("Extras", "第2集.mkv", "第10集.mkv"), LibFiles.sortForBrowse(raw).map { it.name })
        assertEquals("poster.jpg", LibFiles.folderPoster(raw)?.name)
        assertEquals("第2集.jpg", LibFiles.videoPoster(raw[1], raw)?.name)
        assertNull(LibFiles.videoPoster(raw[0], raw))
        val s = LibServer("1", LibKind.WebDav, "", "nas")
        val withPosters = Library.withPosters(s, raw)
        assertEquals("http://nas/d/%E7%AC%AC2%E9%9B%86.jpg", withPosters.first { it.name == "第2集.mkv" }.poster)
        assertNotNull(withPosters.firstOrNull { it.name == "Extras" })
        assertEquals("d/x", LibFiles.join("/d/", "/x"))
        assertEquals("a/b", LibFiles.parent("a/b/c"))
    }

    @Test
    fun friendlyErrorsHideCredentials() {
        val m = Library.friendly(RuntimeException("GET http://me:secret@nas/x failed"))
        assertFalse(m.contains("secret"))
        assertTrue(Library.friendly(RuntimeException("Connection refused")).contains("拒绝"))
    }
}
