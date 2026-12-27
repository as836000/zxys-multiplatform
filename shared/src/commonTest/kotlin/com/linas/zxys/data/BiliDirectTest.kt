package com.linas.zxys.data

import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** B站直连纯函数（2026-12-27）：WBI 签名、时长/过滤、BV 与分P 解析、挑流。 */
class BiliDirectTest {

    @Test
    fun wbiSignDeterministic() {
        val mixin = BiliDirect.mixinKeyOf(
            "7cd084941338484aae1ad9425b84077c",
            "4932caff0ff746eab6f01bf08b70ac45"
        )
        assertEquals(32, mixin.length)
        val q = BiliDirect.signParams(mapOf("bvid" to "BV1gx411n7cY", "cid" to "123"), mixin, 1700000000L)
        assertTrue(q.startsWith("bvid=BV1gx411n7cY&cid=123&wts=1700000000&w_rid="))
        assertEquals(32, q.substringAfter("w_rid=").length)
    }

    @Test
    fun durationAndFilter() {
        assertEquals(795 * 60 + 32, BiliDirect.durationSec("795:32"))
        assertEquals(3723, BiliDirect.durationSec("1:02:03"))
        assertTrue(BiliDirect.keepSearchHit("陈三五娘 全剧", "137:5"))
        assertFalse(BiliDirect.keepSearchHit("陈三五娘 解说", "137:5"))
        assertFalse(BiliDirect.keepSearchHit("短片段合集", "3:20"))
        assertFalse(BiliDirect.keepSearchHit("宅舞翻跳", "20:00"))
    }

    @Test
    fun bvidAndPage() {
        assertEquals("BV1gx411n7cY", BiliDirect.bvidOf("https://www.bilibili.com/video/BV1gx411n7cY?p=3"))
        assertEquals(3, BiliDirect.pageOf("https://www.bilibili.com/video/BV1gx411n7cY?p=3"))
        assertEquals(1, BiliDirect.pageOf("https://www.bilibili.com/video/BV1gx411n7cY"))
        assertNull(BiliDirect.bvidOf("https://www.iqiyi.com/v_x.html"))
    }

    @Test
    fun pickStream() {
        val ok = parseJsonOrNull(
            """{"code":0,"data":{"durl":[{"url":"https://upos.example.com/a.mp4"}]}}"""
        ) as JsonObject
        assertEquals("https://upos.example.com/a.mp4", BiliDirect.pickStream(ok))
        val bad = parseJsonOrNull("""{"code":-404,"message":"啥都木有"}""") as JsonObject
        assertNull(BiliDirect.pickStream(bad))
    }
}
