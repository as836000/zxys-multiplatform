package com.linas.zxys.music

import com.linas.zxys.data.Stores
import com.linas.zxys.data.randomId
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 0.4.37：洛雪 / MusicFree 脚本运行时端到端（QuickJS JVM 原生库 + 原样照抄旧版的 lx-preload.js / mf-bootstrap.js）。
 * 本机起一个 HTTP 服务当「音乐平台」，用 ES2017+ 写法（async/await、class、箭头函数）的假插件 / 假音源跑一遍导入、搜索、取地址。
 */
class MusicJsTest {
    private lateinit var server: HttpServer
    private lateinit var base: String

    @BeforeTest
    fun up() {
        val dir = listOf("src/commonMain/composeResources/files/js", "shared/src/commonMain/composeResources/files/js").map(::File).first { it.exists() }
        MusicAssets.inject(File(dir, "lx-preload.js").readText(), File(dir, "mf-bootstrap.js").readText())
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/search") { ex ->
            val q = java.net.URLDecoder.decode(ex.requestURI.rawQuery.orEmpty().substringAfter("q=").substringBefore('&'), "UTF-8")
            val body = """{"list":[{"id":"s1","t":"$q 一"},{"id":"s2","t":"$q 二"}]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/plain") // 故意不标 json（酷我那样）
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        server.createContext("/lx") { ex ->
            val id = ex.requestURI.rawQuery.orEmpty().substringAfter("id=")
            val body = """{"url":"https://cdn.example/$id.mp3","ua":"${ex.requestHeaders.getFirst("User-Agent")}"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    @AfterTest
    fun down() { server.stop(0) }

    private fun newStore() = MusicStore(Stores(("/t/" + randomId()).toPath(), FakeFileSystem()))

    @Test
    fun musicFreePluginImportSearchAndMediaSource() = runBlocking {
        val store = newStore()
        val plugin = """
            const axios = require("axios");
            const CryptoJS = require("crypto-js");
            class Helper { static tag(s) { return `[${'$'}{s}]`; } }
            module.exports = {
              platform: "测试源", version: "1.2.3", author: "me",
              userVariables: [{ key: "token", name: "令牌", default: "abc" }],
              async search(query, page, type) {
                const r = await axios.get("$base/search", { params: { q: query } });
                await new Promise(res => setTimeout(res, 20));
                const list = r.data.list.map(x => ({ id: x.id, title: x.t, artist: Helper.tag("歌手"), duration: 200, md5: CryptoJS.MD5(x.t).toString() }));
                return { isEnd: true, data: list };
              },
              async getMediaSource(item, quality) {
                if (quality !== "high") throw new Error("no " + quality);
                return { url: "https://cdn.example/" + item.id + ".mp3?v=" + (globalThis.userVariables || {}).token, headers: { referer: "https://ref.example/" }, userAgent: "UA-X" };
              }
            };
        """.trimIndent()
        val meta = MfEngine.importPlugin(store, plugin)
        assertEquals("测试源", meta.platform); assertEquals("1.2.3", meta.version); assertTrue(meta.hasSearch)
        assertEquals("abc", meta.userVariables["token"])
        val r = MfEngine.search(store, meta.id, "晴天")
        assertEquals(listOf("晴天 一", "晴天 二"), r.map { it.title })
        assertEquals("[歌手]", r[0].artist)
        assertTrue(r[0].raw.contains(md5Hex("晴天 一")), r[0].raw)
        val (url, headers) = MfEngine.mediaSource(store, r[0])
        assertEquals("https://cdn.example/s1.mp3?v=abc", url)
        assertEquals("https://ref.example/", headers["Referer"]); assertEquals("UA-X", headers["User-Agent"])
        assertTrue(MfEngine.test(store, meta.id).startsWith("✓"))
        MfEngine.unload(meta.id)
    }

    @Test
    fun musicFreeRejectsNonPlugin() = runBlocking {
        val e = runCatching { MfEngine.importPlugin(newStore(), "var x = 1;") }.exceptionOrNull()
        assertTrue(e is MusicException && (e.message ?: "").contains("platform"), e.toString())
    }

    @Test
    fun lxSourceInitSearchAndMusicUrl() = runBlocking {
        val store = newStore()
        val script = """
            /*!
             * @name 本机测试源
             * @version 1.0.0
             */
            const { EVENT_NAMES, request, on, send, utils } = globalThis.lx;
            const md5 = utils.crypto.md5("abc");
            on(EVENT_NAMES.request, async ({ source, action, info }) => {
              if (action === "search") return { list: [{ songmid: "m1", name: info.key, singer: md5, interval: "03:20" }], total: 1, page: 1, limit: 20 };
              if (action === "musicUrl") {
                const body = await new Promise((resolve, reject) => {
                  request("$base/lx?id=" + info.musicInfo.songmid, { method: "GET", timeout: 5000 }, (err, resp) => err ? reject(err) : resolve(resp.body));
                });
                return body.url;
              }
              throw new Error("action not support");
            });
            setTimeout(() => send(EVENT_NAMES.inited, { status: true, openDevTools: false, sources: {
              kw: { name: "酷我", type: "music", actions: ["musicUrl"], qualitys: ["128k", "320k"] } } }), 10);
        """.trimIndent()
        val src = LxEngine.importScript(store, script)
        assertEquals("本机测试源", src.name)
        val sup = LxEngine.initialize(store, src.id)
        assertEquals(listOf("128k", "320k"), sup["kw"])
        assertEquals(listOf("kw"), store.lxAvailablePlatforms())
        val tracks = LxEngine.searchPlatform(store, "kw", "七里香")
        assertEquals("七里香", tracks.single().title)
        assertEquals("900150983cd24fb0d6963f7d28e17f72", tracks.single().artist)
        assertEquals(200, tracks.single().durationSec)
        assertEquals("https://cdn.example/m1.mp3", LxEngine.resolve(store, tracks.single()))
        LxEngine.unload(src.id)
    }

    @Test
    fun lxInitFailureIsReported() = runBlocking {
        val store = newStore()
        val src = LxEngine.importScript(store, "/* @name 坏源 */ globalThis.lx.send(globalThis.lx.EVENT_NAMES.inited, null); throw new Error('boom')")
        val e = runCatching { LxEngine.initialize(store, src.id) }.exceptionOrNull()
        assertTrue(e is MusicException, e.toString())
        assertEquals("failed", store.lxGet(src.id)!!.initState)
    }

    // ---------------- 加解密与 JCA 对照 ----------------

    @Test
    fun cryptoMatchesJca() {
        val data = "0123456789abcdef-洛雪-MusicFree-".repeat(7).toByteArray()
        for (a in listOf("md5" to "MD5", "sha1" to "SHA-1", "sha224" to "SHA-224", "sha256" to "SHA-256", "sha384" to "SHA-384", "sha512" to "SHA-512")) {
            assertEquals(MessageDigest.getInstance(a.second).digest(data).toList(), MusicCrypto.digest(a.first, data).toList(), a.first)
        }
        val key = "k".repeat(150).toByteArray()
        for (a in listOf("md5" to "HmacMD5", "sha1" to "HmacSHA1", "sha256" to "HmacSHA256", "sha384" to "HmacSHA384", "sha512" to "HmacSHA512")) {
            val mac = Mac.getInstance(a.second).apply { init(SecretKeySpec(key, a.second)) }
            assertEquals(mac.doFinal(data).toList(), MusicCrypto.hmac(a.first, data, key).toList(), a.first)
        }
        for (ks in listOf(16, 24, 32)) {
            val k = ByteArray(ks) { (it * 7 + 3).toByte() }
            val iv = ByteArray(16) { (it * 5).toByte() }
            val jca = Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(iv)) }.doFinal(data)
            assertEquals(jca.toList(), MusicCrypto.aesCbc(true, data, k, iv).toList(), "cbc $ks")
            assertEquals(data.toList(), MusicCrypto.aesCbc(false, jca, k, iv).toList())
            val ecb = Cipher.getInstance("AES/ECB/PKCS5Padding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES")) }.doFinal(data)
            assertEquals(ecb.toList(), MusicCrypto.aesEcbEncrypt(data, k).toList(), "ecb $ks")
        }
        // RSA：OAEP-SHA1 与裸 RSA，用 JCA 私钥解开
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.genKeyPair()
        val pub = MusicCrypto.toB64(kp.public.encoded)
        val msg = "lx-music".toByteArray()
        val oaep = MusicCrypto.fromB64(MusicCrypto.lxRsaEncrypt(MusicCrypto.toB64(msg), pub, "RSA/ECB/OAEPWithSHA1AndMGF1Padding"))
        val dec = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding").apply { init(Cipher.DECRYPT_MODE, kp.private) }.doFinal(oaep)
        assertEquals("lx-music", String(dec))
        val raw = MusicCrypto.fromB64(MusicCrypto.lxRsaEncrypt(MusicCrypto.toB64(msg), pub, "RSA/ECB/NoPadding"))
        assertEquals(128, raw.size)
        val decRaw = Cipher.getInstance("RSA/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, kp.private) }.doFinal(raw)
        assertEquals("lx-music", String(decRaw.dropWhile { it == 0.toByte() }.toByteArray()))
    }

    private fun md5Hex(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
