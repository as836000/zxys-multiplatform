package com.linas.zxys.cast

import com.linas.zxys.data.VodSource
import com.linas.zxys.platform.UnsupportedSpiderEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 4期冒烟：同一个 JVM 里起电视端 CastServer + 发送端 CastSession（127.0.0.1 真套接字）：
 * 配对 → 免确认重连 → 推片源 → 遥控 → 状态回传 → 借引擎（含 TvBackedSpiderEngine）→ /relay 转发 → 拒绝配对。
 */
class CastLoopbackTest {
    private class FakeHost(var allow: Boolean = true) : CastHost {
        val casts = mutableListOf<CastMedia>()
        val controls = mutableListOf<CastMsg.Control>()
        var pairAsked = 0
        var lastCode = ""
        var lastRelay = ""
        override fun tvInfo() = TvInfo(id = "tv-test", name = "测试电视", ver = "0.4.0", engine = true)
        override suspend fun confirmPair(clientName: String, code: String): PairDecision { pairAsked++; lastCode = code; return if (allow) PairDecision.Always else PairDecision.Deny }
        override fun onCast(media: CastMedia, from: String) { synchronized(casts) { casts += media } }
        override fun onControl(c: CastMsg.Control) { synchronized(controls) { controls += c } }
        override fun status() = CastMsg.Status("playing", "测试剧", "第2集", 1, 3, 5000, 60000, 0.5f, false, listOf("第1集", "第2集", "第3集"))
        override suspend fun engine(req: CastMsg.EngineReq, relayBase: String): CastMsg.EngineRes {
            lastRelay = relayBase
            return when (req.op) {
                "home" -> CastMsg.EngineRes(req.id, true, payload = CastJson.encodeToJsonElement(HomeDto.serializer(), HomeDto(listOf(listOf("1", "电影"), listOf("2", "剧集")))))
                "play" -> CastMsg.EngineRes(req.id, true, payload = CastJson.encodeToJsonElement(PlayDto.serializer(), PlayDto(CastRelay.rewrite("http://127.0.0.1:9978/proxy?x=1", relayBase))))
                else -> CastMsg.EngineRes(req.id, false, "不支持")
            }
        }
    }

    private fun memStore(): CastStore { var d: String? = null; return CastStore({ d }, { d = it }) }

    @Test
    fun pairCastControlStatusEngineRelay() = runBlocking {
        val host = FakeHost()
        val tvStore = memStore()
        val server = CastServer(tvStore, host, pairTimeoutMs = 5000)
        assertTrue(server.start(0))
        val port = server.port
        try {
            // /zxys/info
            val info = CastSession.info("127.0.0.1", port)
            assertEquals("tv-test", info?.id)

            val phone = memStore()
            var shownCode = ""
            val s1 = CastSession.open("127.0.0.1", port, phone, "测试手机", onPairing = { shownCode = it })
            assertEquals(1, host.pairAsked)
            assertEquals(host.lastCode, shownCode, "电视和手机显示同一个配对码")
            assertEquals("测试电视", s1.tv.name)
            assertTrue(phone.tokenFor("tv-test").isNotBlank())
            s1.close()

            // 第二次：带令牌，不再弹确认
            val s = CastSession.open("127.0.0.1", port, phone, "测试手机", tvIdHint = "tv-test", allowPairing = false)
            assertEquals(1, host.pairAsked)

            val media = CastMedia("测试剧", source = CastSource("s", "jar 源", "csp_A", "jar"), episodes = listOf(CastEp("第1集", "id1")), positionMs = 42)
            s.cast(media)
            s.control("seekBy", 10_000)
            s.control("volume", f = 0.25f)
            withTimeout(5000) { while (synchronized(host.controls) { host.controls.size } < 2) delay(20) }
            assertEquals(media, synchronized(host.casts) { host.casts.single() })
            assertEquals(listOf("seekBy", "volume"), host.controls.map { it.action })
            assertEquals(10_000, host.controls[0].value)

            val st = withTimeout(5000) { var x = s.status.value; while (x == null) { delay(50); x = s.status.value }; x }
            assertEquals("第2集", st.epName)
            assertEquals(listOf("第1集", "第2集", "第3集"), s.episodes.value)

            val r = s.engine("home", CastSource("s", "jar 源", "csp_A", "jar"))
            assertTrue(r.ok, r.error)
            assertEquals(listOf(listOf("1", "电影"), listOf("2", "剧集")), CastJson.decodeFromJsonElement(HomeDto.serializer(), r.payload!!).types)
            val token = phone.tokenFor("tv-test")
            assertEquals("http://127.0.0.1:$port/relay/$token", host.lastRelay)

            // 「电视当引擎」：桌面/iOS 的 TvBackedSpiderEngine 经记住的电视静默连上
            s.close()
            Cast.init(phone, "测试电脑")
            val engine = TvBackedSpiderEngine(UnsupportedSpiderEngine())
            val jar = VodSource(id = "s", name = "jar 源", api = "csp_A", kind = "jar")
            val types = engine.home(jar).getOrThrow()
            assertEquals("电影", types.first().second)
            assertTrue(Cast.engineAvailable.value)
            assertTrue(engine.canRun(jar))
            val (url, _) = engine.resolvePlay(jar, "线路", "id").getOrThrow()
            assertEquals("http://127.0.0.1:$port/relay/$token/9978/proxy?x=1", url)

            // /relay：转发到本机上游
            val up = ServerSocket(0)
            thread(isDaemon = true) {
                up.accept().use { c ->
                    val req = c.getInputStream().bufferedReader().readLine()
                    val body = "hello:$req"
                    c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${body.toByteArray().size}\r\n\r\n$body".toByteArray())
                    c.getOutputStream().flush()
                }
            }
            val got = rawGet(port, "/relay/$token/${up.localPort}/seg/1.ts?a=b")
            assertTrue(got.startsWith("HTTP/1.1 200"), got)
            assertTrue(got.endsWith("hello:GET /seg/1.ts?a=b HTTP/1.1"), got)
            assertTrue(rawGet(port, "/relay/wrongtoken/${up.localPort}/x").startsWith("HTTP/1.1 403"))
            up.close()
            Cast.disconnect()
        } finally {
            server.close()
        }
    }

    @Test
    fun deniedPairing() = runBlocking {
        val host = FakeHost(allow = false)
        val server = CastServer(memStore(), host, pairTimeoutMs = 3000)
        assertTrue(server.start(0))
        try {
            val e = assertFailsWith<CastException> { CastSession.open("127.0.0.1", server.port, memStore(), "陌生人") }
            assertNotNull(e.message)
            assertTrue(e.message!!.contains("拒绝"))
        } finally {
            server.close()
        }
    }

    private fun rawGet(port: Int, path: String): String = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = 5000
        s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
        s.getOutputStream().flush()
        s.getInputStream().readBytes().decodeToString()
    }
}
