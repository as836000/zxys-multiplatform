package com.linas.zxys.engine

import kotlin.test.Test
import kotlin.test.assertEquals

class HeaderProxy0101Test {
    @Test
    fun encodeChineseAndSpacePath() {
        assertEquals(
            "https://x.example/%E5%91%A8%E6%9D%B0%E4%BC%A6%20a.mp4?t=1",
            HeaderProxy.encodeUrlPath("https://x.example/周杰伦 a.mp4?t=1"),
        )
        assertEquals(
            "https://x.example/a%20b.mp4",
            HeaderProxy.encodeUrlPath("https://x.example/a%20b.mp4"),
        )
    }
}
