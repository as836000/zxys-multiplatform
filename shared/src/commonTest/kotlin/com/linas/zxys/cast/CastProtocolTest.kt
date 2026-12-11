package com.linas.zxys.cast

import com.linas.zxys.net.Bytes
import com.linas.zxys.net.Sha1
import com.linas.zxys.net.WsCodec
import com.linas.zxys.data.VodSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CastProtocolTest {
    @Test
    fun sha1Vectors() {
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", Bytes.hex(Sha1.digest("abc".encodeToByteArray())))
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", Bytes.hex(Sha1.digest(ByteArray(0))))
        assertEquals(
            "84983e441c3bd26ebaae4aa1f95129e5e54670f1",
            Bytes.hex(Sha1.digest("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()))
        )
    }

    @Test
    fun wsAcceptKeyRfcExample() {
        // RFC 6455 §1.3
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WsCodec.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test
    fun wsFrameEncodeLengths() {
        val small = WsCodec.encode(WsCodec.OP_TEXT, "hi".encodeToByteArray(), null)
        assertEquals(0x81, small[0].toInt() and 0xFF)
        assertEquals(2, small[1].toInt())
        val mid = WsCodec.encode(WsCodec.OP_TEXT, ByteArray(300), byteArrayOf(1, 2, 3, 4))
        assertEquals(0x80 or 126, mid[1].toInt() and 0xFF)
        assertEquals(2 + 2 + 4 + 300, mid.size)
        // 掩码后第 0 个字节 = 0 xor 1
        assertEquals(1, mid[8].toInt())
        val big = WsCodec.encode(WsCodec.OP_BIN, ByteArray(70000), null)
        assertEquals(127, big[1].toInt() and 0x7F)
        assertEquals(2 + 8 + 70000, big.size)
    }

    @Test
    fun messagesRoundTrip() {
        val media = CastMedia(
            title = "测试剧", pic = "http://x/p.jpg", source = CastSource("s1", "某 jar 源", "csp_Test", "jar", "http://x/a.jar", "{\"k\":1}"),
            vodId = "v9", lines = listOf(CastLine("线路1", listOf(CastEp("第1集", "id1"), CastEp("第2集", "id2")))),
            episodes = listOf(CastEp("第1集", "http://m/1.m3u8"), CastEp("第2集", "id2")), index = 1, positionMs = 12345,
            headers = mapOf("Referer" to "http://r/"),
        )
        val msgs: List<CastMsg> = listOf(
            CastMsg.Hello("c1", "手机", "tok", "1234", "0.4.0"),
            CastMsg.Pairing("1234"),
            CastMsg.Welcome(TvInfo(id = "tv1", name = "客厅", engine = true), "t0k"),
            CastMsg.Denied("拒绝"),
            CastMsg.Cast(media),
            CastMsg.Control("seekBy", -10_000),
            CastMsg.Control("volume", f = 0.5f),
            CastMsg.Status("playing", "测试剧", "第2集", 1, 2, 1000, 2000, 0.3f, false, listOf("第1集", "第2集")),
            CastMsg.EngineReq("e1", "browse", media.source!!, "tid", page = 3),
            CastMsg.EngineRes("e1", true, payload = CastJson.encodeToJsonElement(HomeDto.serializer(), HomeDto(listOf(listOf("1", "电影"))))),
            CastMsg.Ping(5), CastMsg.Pong(5), CastMsg.Bye(),
        )
        for (m in msgs) {
            val text = m.encode()
            assertEquals(m, CastMsg.decode(text), text)
        }
        assertTrue(CastMsg.Pairing("1").encode().contains("\"type\":\"pairing\""))
        // 未知字段 / 未知类型
        assertEquals(CastMsg.Ping(1), CastMsg.decode("""{"type":"ping","t":1,"future":"x"}"""))
        assertNull(CastMsg.decode("""{"type":"nope"}"""))
        assertNull(CastMsg.decode("not json"))
    }

    @Test
    fun sourceMapping() {
        val s = VodSource(id = "a", name = "源", api = "csp_X", kind = "jar", jarUrl = "j", ext = "e")
        val back = CastSource.of(s).toVodSource()
        assertEquals(s.copy(enabled = true), back)
    }

    @Test
    fun relayRewrite() {
        val base = "http://192.168.1.20:9958/relay/abc"
        assertEquals("http://192.168.1.20:9958/relay/abc/9978/proxy?do=py&url=x", CastRelay.rewrite("http://127.0.0.1:9978/proxy?do=py&url=x", base))
        assertEquals("http://192.168.1.20:9958/relay/abc/9990/", CastRelay.rewrite("http://localhost:9990", base))
        assertEquals("https://cdn.x/a.m3u8", CastRelay.rewrite("https://cdn.x/a.m3u8", base))
        assertEquals(Triple("abc", 9978, "/proxy?do=py"), CastRelay.parse("/relay/abc/9978/proxy?do=py"))
        assertEquals(Triple("abc", 9990, "/"), CastRelay.parse("/relay/abc/9990/"))
        assertNull(CastRelay.parse("/relay/abc/9958/x"))
        assertNull(CastRelay.parse("/relay/abc/80/x"))
        assertNull(CastRelay.parse("/relay//9978/x"))
        assertNull(CastRelay.parse("/other"))
    }

    @Test
    fun pairingStore() {
        var disk: String? = null
        val tv = CastStore({ disk }, { disk = it })
        val id = tv.selfId
        assertTrue(id.isNotBlank())
        assertEquals(id, CastStore({ disk }, { disk = it }).selfId, "selfId 要落盘")
        assertFalse(tv.isPaired("c1", ""))
        val t = tv.issue("c1", "手机")
        assertTrue(tv.isPaired("c1", t))
        assertFalse(tv.isPaired("c2", t))
        assertTrue(tv.tokenValid(t))
        val t2 = tv.issue("c1", "手机")
        assertFalse(tv.isPaired("c1", t), "重新配对旧令牌作废")
        assertTrue(tv.isPaired("c1", t2))
        tv.revoke("c1")
        assertFalse(tv.isPaired("c1", t2))

        var d2: String? = null
        val phone = CastStore({ d2 }, { d2 = it })
        phone.remember(TvInfo(id = "tv1", name = "客厅", engine = true), "192.168.1.5", 9958, "tk")
        assertEquals("tk", phone.tokenFor("tv1"))
        assertEquals(1, CastStore({ d2 }, {}).knownTvs().size)
        phone.forgetTv("tv1")
        assertEquals("", phone.tokenFor("tv1"))
    }

    @Test
    fun dlnaDescription() {
        val xml = """<?xml version="1.0"?><root xmlns="urn:schemas-upnp-org:device-1-0"><device><friendlyName>客厅 &amp; 电视</friendlyName>
            <serviceList><service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>/rc</controlURL></service>
            <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
            <controlURL>upnp/control/AVTransport1</controlURL></service></serviceList></device></root>"""
        val d = Dlna.parseDescription("http://192.168.1.8:49152/description.xml", xml)!!
        assertEquals("客厅 & 电视", d.name)
        assertEquals("http://192.168.1.8:49152/upnp/control/AVTransport1", d.controlUrl)
        assertNull(Dlna.parseDescription("http://x/", "<root><service><serviceType>other</serviceType><controlURL>/a</controlURL></service></root>"))
        assertTrue(Dlna.envelope("Play", "<Speed>1</Speed>").contains("<u:Play xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID><Speed>1</Speed>"))
        assertTrue(Dlna.problemOf("http://127.0.0.1:9978/x", emptyMap())!!.contains("本机代理"))
        assertNull(Dlna.problemOf("http://cdn/x.m3u8", emptyMap()))
    }
}
