package com.linas.zxys.data

import com.linas.zxys.net.Md5
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 平台线直取纯函数部分（2026-12-24）：MD5 向量、dash 签名定值、挑流与试看守卫、优酷 vid 与挑档。 */
class PlatformDirectTest {

    @Test
    fun md5Vectors() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", Md5.hex(""))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", Md5.hex("abc"))
        assertEquals(
            "0a49fe15561876836ac5aa48a37d7197",
            Md5.hex("d41d8cd98f00b204e9800998ecf8427e" + "1700000000000" + "7247267623100600")
        )
    }

    @Test
    fun dashPathSignatureFixed() {
        val path = PlatformDirect.buildDashPath(
            tvid = "7247267623100600",
            vid = "57c12bcfd4466932328ae437fc43d8f4",
            bid = "600",
            tm = "1700000000000",
            kUid = "0123456789abcdef0123456789abcdef"
        )
        assertTrue(path.startsWith("/dash?tvid=7247267623100600&bid=600&"))
        assertTrue(path.contains("&authKey=0a49fe15561876836ac5aa48a37d7197&"))
        assertTrue(path.endsWith("&ut=14&vf=8cf550309212f311d82f4879280195c4"))
    }

    private fun json(text: String): JsonObject = parseJsonOrNull(text) as JsonObject

    @Test
    fun iqiyiPickAndPreviewGuard() {
        val playlist = "#EXTM3U\n#EXTINF:10,\nhttp://x/1.ts\n#EXTINF:10,\nhttp://x/2.ts\n"
        val dashText = "{\"data\":{\"st\":101,\"program\":{\"video\":[" +
            "{\"bid\":\"200\",\"m3u8\":\"\"}," +
            "{\"bid\":\"500\",\"m3u8\":\"" + playlist.replace("\n", "\\n") + "\"}" +
            "]}}}"
        val dash = json(dashText)
        // 全长 20 秒量级：放行
        assertEquals(playlist.trim(), PlatformDirect.pickIqiyiStream(dash, 20)?.trim())
        // 全长 1 小时、列表只有 20 秒：试看，判失败落解析
        assertNull(PlatformDirect.pickIqiyiStream(dash, 3600))
        // VIP 无流（st 502，program 为空数组形态）
        assertNull(PlatformDirect.pickIqiyiStream(json("""{"data":{"st":502,"program":[]}}"""), 3600))
    }

    @Test
    fun iqiyiHevcRejectedWithoutHw() {
        val h265 = "#EXTM3U\n#EXTINF:10,\nhttp://x/1.265ts\n"
        val h264 = "#EXTM3U\n#EXTINF:10,\nhttp://x/1.ts\n"
        fun dashOf(vararg vids: String) = json(
            "{\"data\":{\"st\":101,\"program\":{\"video\":[" + vids.joinToString(",") + "]}}}"
        )
        val only265 = dashOf("{\"bid\":\"500\",\"ff\":\"265ts\",\"m3u8\":\"" + h265.replace("\n", "\\n") + "\"}")
        // 无 HEVC 硬解：只剩 265 档判失败落解析，不喂老盒子软解崩
        assertNull(PlatformDirect.pickIqiyiStream(only265, 10, allowHevc = false))
        assertEquals(h265.trim(), PlatformDirect.pickIqiyiStream(only265, 10, allowHevc = true)?.trim())
        val mixed = dashOf(
            "{\"bid\":\"500\",\"ff\":\"265ts\",\"m3u8\":\"" + h265.replace("\n", "\\n") + "\"}",
            "{\"bid\":\"300\",\"ff\":\"ts\",\"m3u8\":\"" + h264.replace("\n", "\\n") + "\"}"
        )
        // 支持 HEVC 硬解（魔盒）混合时拿高 bid 的 265 档，不降 264；不支持才拿 264
        assertEquals(h265.trim(), PlatformDirect.pickIqiyiStream(mixed, 10, allowHevc = true)?.trim())
        assertEquals(h264.trim(), PlatformDirect.pickIqiyiStream(mixed, 10, allowHevc = false)?.trim())
    }

    @Test
    fun youkuVidAndPick() {
        assertEquals(
            "XNTgzMTg1NDg0NA==",
            PlatformDirect.youkuVid("https://v.youku.com/v_show/id_XNTgzMTg1NDg0NA==.html?spm=a2hbt")
        )
        assertEquals(
            "XNTgzMTg1NDg0NA==",
            PlatformDirect.youkuVid("https://player.youku.com/embed/XNTgzMTg1NDg0NA==")
        )
        assertNull(PlatformDirect.youkuVid("https://v.youku.com/"))
        val ups = json(
            """{"data":{"stream":[
                {"width":640,"m3u8_url":"https://x/sd.m3u8"},
                {"width":1280,"m3u8_url":"https://x/hd.m3u8"},
                {"width":1920,"m3u8_url":""}
            ]}}"""
        )
        assertEquals("https://x/hd.m3u8", PlatformDirect.pickYoukuStream(ups))
        // 出口被标记 -6004：判失败落解析
        assertNull(
            PlatformDirect.pickYoukuStream(
                json("""{"data":{"error":{"code":-6004,"note":"x"}}}""")
            )
        )
    }

    @Test
    fun sanitizePlaylistStripsTimestampTags() {
        val raw = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-DISCONTINUITY-SEQUENCE:2\n" +
            "#EXT-X-PROGRAM-DATE-TIME:2026-12-29T08:42:06.000+08:00\n#EXTINF:10.0,\nhttps://cdn/a.265ts\n" +
            "#EXTINF:0,\nhttps://cdn/b.265ts\n"
        val out = PlatformDirect.sanitizePlaylist(raw)
        assertTrue(!out.contains("PROGRAM-DATE-TIME"))
        assertTrue(!out.contains("DISCONTINUITY-SEQUENCE"))
        assertTrue(out.contains("#EXT-X-TARGETDURATION:10"))
        assertTrue(out.contains("#EXTINF:10.0,"))
        assertTrue(out.trimEnd().endsWith("#EXT-X-ENDLIST"))
        assertTrue(out.contains("https://cdn/a.265ts"))
    }
}
