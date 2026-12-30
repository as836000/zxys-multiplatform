package com.linas.zxys.ui

import com.linas.zxys.data.Stores
import com.linas.zxys.data.library.LibKind
import com.linas.zxys.data.library.LibServer
import com.linas.zxys.data.library.Library
import com.linas.zxys.data.library.LibraryStore
import com.linas.zxys.data.library.Pan123Client
import com.linas.zxys.data.library.PikPakClient
import com.linas.zxys.data.library.PlexClient
import com.linas.zxys.data.library.parseAddress
import com.linas.zxys.data.parseJsonOrNull
import com.linas.zxys.data.randomId
import com.linas.zxys.music.LxRuntime
import com.linas.zxys.music.LxSource
import com.linas.zxys.music.MfEngine
import com.linas.zxys.music.MfPlugin
import com.linas.zxys.music.MusicCrypto
import com.linas.zxys.music.MusicKind
import com.linas.zxys.music.MusicStore
import com.linas.zxys.music.MusicTrack
import com.linas.zxys.platform.AppInfo
import com.linas.zxys.ui.library.LazyPlay
import com.linas.zxys.ui.library.validate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 0.4.37 资源库：Emby 照旧版对齐（认证头 / UA / https 端口 / 播放地址）、去掉媒体库与 IPTV 两块、
 * 加 Plex / 123云盘（照旧 iOS）与 PikPak（用户要求）、音乐（洛雪 / MusicFree，照旧 Windows / iOS）。
 * JS 运行时的端到端测试在 desktopTest MusicJsTest（QuickJS 原生库只在 JVM 桌面测试里能加载）。
 */
class Release0437Test {
    private fun newStores() = Stores(("/t/" + randomId()).toPath(), FakeFileSystem())

    @Test
    fun version() {
        assertEquals("0.4.37", AppInfo.VERSION_NAME)
        assertEquals(50, AppInfo.VERSION_CODE)
    }

    @Test
    fun kindsFollowOldCloudKindPlusPikPak() {
        val ids = LibKind.entries.map { it.id }.toSet()
        assertEquals(setOf("webdav", "smb", "ftp", "emby", "jellyfin", "plex", "pan123", "pikpak"), ids)
        // 新加的三种纯 HTTP，四端都能用（＋菜单里有）
        assertTrue(listOf(LibKind.Plex, LibKind.Pan123, LibKind.PikPak).all { it in Library.supportedKinds() })
        assertTrue(LibKind.Pan123.isDrive && LibKind.PikPak.isDrive && !LibKind.Plex.isDrive)
        assertTrue(LibKind.Pan123.lazyPlayUrl && LibKind.PikPak.lazyPlayUrl && !LibKind.Emby.lazyPlayUrl)
    }

    @Test
    fun addressHttpsWithoutPortIs443LikeOldVersion() {
        // 用户粘 https://emby.example.com（反代在 443）：以前补成 :8096 连不上
        val s = LibServer.fromForm("", LibKind.Emby, "", "https://emby.example.com", "", "", "me", "", false)
        assertEquals(443, s.effectivePort)
        assertEquals("https://emby.example.com", com.linas.zxys.data.library.LibUrl.mediaBase(s))
        // 明写 http:// 又没端口 → 80（旧版地址原样用）
        val h = LibServer.fromForm("", LibKind.Emby, "", "http://emby.example.com", "", "", "me", "", false)
        assertEquals(80, h.effectivePort)
        // 没写协议也没端口 → 默认 8096
        assertEquals(8096, LibServer.fromForm("", LibKind.Emby, "", "192.168.1.5", "", "", "me", "", false).effectivePort)
        // 带反代子路径
        val p = LibServer.fromForm("", LibKind.Jellyfin, "", "https://x.org:8443/jf", "", "", "me", "", false)
        assertEquals("https://x.org:8443/jf", com.linas.zxys.data.library.LibUrl.mediaBase(p))
        assertTrue(parseAddress("https://a.b").explicitScheme)
        assertFalse(parseAddress("a.b").explicitScheme)
    }

    @Test
    fun drivesNeedNoAddressAndTokenNeverInToString() {
        val s = LibServer("p1", LibKind.PikPak, "", "", user = "me@x.com", password = "secret", token = "rt-123")
        assertEquals("", validate(s))
        assertFalse(s.toString().contains("secret") || s.toString().contains("rt-123"))
        val back = LibServer.fromJson(s.toJson())
        assertEquals(s, back)
        assertTrue(validate(s.copy(password = "")).contains("密码"))
        assertTrue(validate(LibServer("1", LibKind.Pan123, "", "")).contains("Client ID"))
        assertTrue(validate(LibServer("1", LibKind.Plex, "", "nas")).contains("Token"))
        assertEquals("", validate(LibServer("1", LibKind.Plex, "", "nas", password = "tok")))
        assertEquals("PikPak 官方接口", s.addressLabel)
    }

    @Test
    fun lazyUrlsRoundTrip() {
        val u = Library.lazyUrl("srv-1", "VN12/文件 a")
        assertTrue(Library.isLazy(u) && LazyPlay.isLazy(u))
        val st = LibraryStore(newStores())
        st.upsert(LibServer("srv-1", LibKind.Pan123, "", "", user = "id", password = "sec"))
        val pikpak = LibServer("srv-2", LibKind.PikPak, "", "", user = "u", password = "p")
        assertTrue(Library.playUrl(st, pikpak, com.linas.zxys.data.library.LibEntry("a.mkv", "f1", false))!!.startsWith("zxlib://"))
        val t = MusicTrack(MusicKind.MF, "kuwo", "酷我/插件", "晴天", "周杰伦", raw = """{"id":"1/2","title":"晴天"}""")
        val mu = LazyPlay.musicUrl(t)
        assertTrue(LazyPlay.isLazy(mu) && !Library.isLazy(mu))
        val back = LazyPlay.parseMusic(mu)!!
        assertEquals(MusicKind.MF, back.kind); assertEquals("kuwo", back.source); assertEquals("酷我/插件", back.sourceName); assertEquals(t.raw, back.raw)
    }

    @Test
    fun plexParse() {
        val s = LibServer("1", LibKind.Plex, "", "nas", 32400, password = "tk")
        val items = listOf(
            parseJsonOrNull("""{"ratingKey":"9","type":"show","title":"剧","thumb":"/library/metadata/9/thumb/1"}""") as JsonObject,
            parseJsonOrNull("""{"ratingKey":"5","type":"movie","title":"电影 B","year":2020,"Media":[{"Part":[{"key":"/library/parts/5/1/file name.mkv","container":"mkv"}]}]}""") as JsonObject,
            parseJsonOrNull("""{"ratingKey":"6","type":"track","title":"歌","Media":[{"Part":[{"key":"/x"}]}]}""") as JsonObject,
            parseJsonOrNull("""{"ratingKey":"7","type":"episode","index":2,"title":"归来","Media":[{"Part":[{"key":"/library/parts/7/1/e.mp4"}]}]}""") as JsonObject,
        )
        val list = PlexClient.parseMetadata(s, items)
        assertEquals(listOf("剧", "电影 B", "第2集 归来"), list.map { it.name })
        assertEquals("metadata:9", list[0].loc); assertTrue(list[0].isDir)
        assertEquals("http://nas:32400/library/metadata/9/thumb/1?X-Plex-Token=tk", list[0].poster)
        assertEquals("http://nas:32400/library/parts/5/1/file%20name.mkv?X-Plex-Token=tk", PlexClient.streamUrl(s, list[1].loc))
        assertEquals(PlexClient.headers("tk")["X-Plex-Token"], "tk")
    }

    @Test
    fun pan123Parse() {
        val arr = parseJsonOrNull("""[{"fileId":11,"filename":"电影","type":1},{"fileId":12,"filename":"a.mkv","type":0,"size":100},
            {"fileId":13,"filename":"b.mp4","type":0,"trashed":1},{"fileId":14,"fileName":"c.mp4","type":0}]""") as JsonArray
        val l = Pan123Client.parseFiles(arr)
        assertEquals(listOf("电影", "a.mkv", "c.mp4"), l.map { it.name })
        assertTrue(l[0].isDir); assertEquals("12", l[1].loc); assertEquals(100L, l[1].size)
    }

    @Test
    fun pikpakSignAndParse() {
        // captcha_sign：1. + 15 轮 md5（alist web 端算法）——确定性
        val sign = PikPakClient.captchaSign("dev", "1700000000000")
        assertTrue(sign.startsWith("1.") && sign.length == 34)
        assertEquals(sign, PikPakClient.captchaSign("dev", "1700000000000"))
        assertEquals("email", PikPakClient.loginMetaKey("a.b@c.com"))
        assertEquals("phone_number", PikPakClient.loginMetaKey("+8613800138000"))
        assertEquals("username", PikPakClient.loginMetaKey("lin"))
        assertEquals(32, PikPakClient.deviceId(LibServer("1", LibKind.PikPak, "", "", user = "u", password = "p")).length)
        assertTrue(PikPakClient.isNeedVerify(parseJsonOrNull("""{"url":"https://user.mypikpak.com/captcha/v2/..."}""") as JsonObject))
        assertFalse(PikPakClient.isNeedVerify(parseJsonOrNull("""{"captcha_token":"ck.x","url":""}""") as JsonObject))
        val files = PikPakClient.parseFiles(parseJsonOrNull("""[{"id":"VA","kind":"drive#folder","name":"电影"},
            {"id":"VB","kind":"drive#file","name":"x.rmvb","size":"1234","mime_type":"video/x-rmvb","thumbnail_link":"https://t/1.jpg"}]""") as JsonArray)
        assertTrue(files[0].isDir); assertEquals(1234L, files[1].size); assertEquals("video", files[1].type); assertTrue(files[1].isVideo)
    }

    // ---------------- 音乐（纯 Kotlin 部分） ----------------

    @Test
    fun cryptoKnownVectors() {
        fun h(a: String, s: String) = MusicCrypto.hex(MusicCrypto.digest(a, s.encodeToByteArray()))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", h("md5", "abc"))
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", h("sha1", "abc"))
        assertEquals("23097d223405d8228642a477bda255b32aadbce4bda0b3f7e36c9da7", h("sha224", "abc"))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", h("sha256", "abc"))
        assertEquals("cb00753f45a35e8bb5a03d699ac65007272c32ab0eded1631a8b605a43ff5bed8086072ba1e7cc2358baeca134c825a7", h("sha384", "abc"))
        assertEquals("ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f", h("sha512", "abc"))
        // 跨 64 字节分组
        assertEquals("248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1", h("sha256", "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"))
        // HMAC（RFC 4231 用例 2）
        assertEquals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            MusicCrypto.hex(MusicCrypto.hmac("sha256", "what do ya want for nothing?".encodeToByteArray(), "Jefe".encodeToByteArray())))
        // AES-128（FIPS-197 附录 C.1）单块；CBC 往返；ECB
        val aes = com.linas.zxys.music.Aes(MusicCrypto.fromHex("000102030405060708090a0b0c0d0e0f"))
        assertEquals("69c4e0d86a7b0430d8cdb78070b4c55a", MusicCrypto.hex(aes.encryptBlock(MusicCrypto.fromHex("00112233445566778899aabbccddeeff"))))
        assertEquals("00112233445566778899aabbccddeeff", MusicCrypto.hex(aes.decryptBlock(MusicCrypto.fromHex("69c4e0d86a7b0430d8cdb78070b4c55a"))))
        val aes256 = com.linas.zxys.music.Aes(MusicCrypto.fromHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"))
        assertEquals("8ea2b7ca516745bfeafc49904b496089", MusicCrypto.hex(aes256.encryptBlock(MusicCrypto.fromHex("00112233445566778899aabbccddeeff"))))
        val key = MusicCrypto.fromHex("2b7e151628aed2a6abf7158809cf4f3c"); val iv = ByteArray(16) { it.toByte() }
        val ct = MusicCrypto.aesCbc(true, "你好，洛雪".encodeToByteArray(), key, iv)
        assertEquals("你好，洛雪", MusicCrypto.aesCbc(false, ct, key, iv).decodeToString())
        // crypto-js 口令模式（EVP）往返
        val enc = parseJsonOrNull(MusicCrypto.mfAesEnc(MusicCrypto.hex("hi".encodeToByteArray()), "pass", false, "")) as JsonObject
        val dec = parseJsonOrNull(MusicCrypto.mfAesDec(enc["ct"].toString().trim('"'), "pass", false, "", enc["salt"].toString().trim('"'))) as JsonObject
        assertEquals(MusicCrypto.hex("hi".encodeToByteArray()), dec["hex"].toString().trim('"'))
        assertEquals("aGVsbG8=", MusicCrypto.conv("hello", "utf8", "base64"))
        assertEquals("68656c6c6f", MusicCrypto.conv("aGVsbG8", "base64", "hex"))
    }

    @Test
    fun lxHeaderAndScriptItems() {
        val m = LxSource.parseHeader("/* license */\n/*!\n * @name 测试源\n * @description 说明\n * @version v1.2\n * @author me\n */\nlx.send()")
        assertEquals("测试源", m.name); assertEquals("v1.2", m.version); assertEquals("me", m.author)
        val t = LxRuntime.trackFromScriptItem(parseJsonOrNull("""{"songmid":"123","name":"晴天","singer":"周杰伦","interval":"04:29","img":"https://i/1.jpg"}""") as JsonObject, "kw")!!
        assertEquals(269, t.durationSec); assertEquals("酷我", t.sourceName); assertTrue(t.raw.contains("\"source\":\"kw\""))
        assertNull(LxRuntime.trackFromScriptItem(parseJsonOrNull("""{"name":"x"}""") as JsonObject, "kw"))
        assertEquals("4:29", t.durationText)
    }

    @Test
    fun mfIdsAndItems() {
        assertEquals("kuwo_music", MfPlugin.normalizedId("Kuwo Music".replace(" ", "_")))
        assertEquals("酷我", MfPlugin.normalizedId("酷我"))
        assertEquals(6, MfPlugin.shortHash("x").length)
        val t = MfEngine.toTrack(parseJsonOrNull("""{"id":5,"title":"晴天","artist":"周杰伦","duration":269000,"artwork":"https://a"}""") as JsonObject, "kw", "酷我", 0)
        assertEquals(269, t.durationSec); assertEquals("https://a", t.cover)
        assertNotNull(MfEngine.subscriptionEntries("""{"plugins":[{"name":"a","url":"https://x/a.js"}]}"""))
        assertNull(MfEngine.subscriptionEntries("module.exports = {}"))
    }

    @Test
    fun musicStoreRoundTrip() {
        val st = MusicStore(newStores())
        val s = LxSource(name = "源", supported = mapOf("kw" to listOf("128k", "320k")))
        st.lxAdd(s, "lx.send()")
        assertEquals("lx.send()", st.lxScript(s.id))
        assertEquals(listOf("kw"), st.lxAvailablePlatforms())
        st.lxUpdate(s.id) { it.copy(enabled = false) }
        assertEquals(0, st.enabledCount(MusicKind.LX))
        st.lxDelete(s.id)
        assertNull(st.lxScript(s.id)); assertTrue(st.lxAll().isEmpty())
        st.mfPut(MfPlugin("kw", "酷我", "酷我", userVariables = mapOf("k" to "v")), "module.exports={}")
        assertEquals("v", st.mfGet("kw")!!.userVariables["k"])
    }
}
