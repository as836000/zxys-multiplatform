package com.linas.zxys.data

import kotlin.test.Test
import kotlin.test.assertEquals

// 0.4.30：线路条标签去域名——带域名剥掉、普通源名不动、纯域名回退不留空白。
class SourceLabel0430Test {

    @Test
    fun stripsDomainPrefix() {
        assertEquals("YouTube电影", stripSourceDomainPrefix("collect.jiaronglin836.nyc \u2022 YouTube电影"))
        assertEquals("rym3u8", stripSourceDomainPrefix("36.nyc \u00b7 rym3u8"))
        assertEquals("线路A", stripSourceDomainPrefix("https://api.example.com \u2022 线路A"))
        assertEquals("线路B", stripSourceDomainPrefix("example.com:8080 \u2022 线路B"))
    }

    @Test
    fun ordinaryNamesUnchanged() {
        assertEquals("rym3u8", stripSourceDomainPrefix("rym3u8"))
        assertEquals("某源名", stripSourceDomainPrefix("某源名"))
        assertEquals("我的 源 \u00b7 线路1", stripSourceDomainPrefix("我的 源 \u00b7 线路1"))
        assertEquals("源站名 \u00b7 线路1", stripSourceDomainPrefix("源站名 \u00b7 线路1"))
        assertEquals("某某源.com \u2022 线路1", stripSourceDomainPrefix("某某源.com \u2022 线路1"))
    }

    @Test
    fun pureDomainFallbackNeverBlank() {
        assertEquals("collect.jiaronglin836.nyc", stripSourceDomainPrefix("collect.jiaronglin836.nyc"))
        assertEquals("collect.x.com", stripSourceDomainPrefix("collect.x.com \u2022 "))
        assertEquals("", stripSourceDomainPrefix(""))
    }
}
