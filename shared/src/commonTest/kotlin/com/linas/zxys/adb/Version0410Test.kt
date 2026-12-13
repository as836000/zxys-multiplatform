package com.linas.zxys.adb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 0.4.10：工具箱版本比较——0.4.10 要大于 0.4.9（按数字段比，不是字符串）；正文 versionCode 23 选中、电视上 22 → 可升级。 */
class Version0410Test {
    @Test
    fun versionNameNumeric() {
        assertTrue(InstallText.compareVersions("0.4.10", "0.4.9") > 0)
        assertTrue(InstallText.compareVersions("v0.4.10", "0.4.10") == 0)
        assertTrue(InstallText.compareVersions("0.4.9", "0.4.10") < 0)
    }

    @Test
    fun pickNewestAndCompareCode() {
        val json = """[
          {"tag_name":"v0.4.9","draft":false,"prerelease":true,"published_at":"2026-12-13T08:00:00Z","body":"壳 0.4.9 versionCode 22",
           "assets":[{"name":"ZXYS-Next-0.4.9-android-arm64-v8a.zip","size":45320770,"browser_download_url":"https://x/v9a.zip"},
                     {"name":"ZXYS-Next-0.4.9-android-armeabi-v7a.zip","size":45005941,"browser_download_url":"https://x/v9b.zip"}]},
          {"tag_name":"v0.4.10","draft":false,"prerelease":true,"published_at":"2026-12-13T12:00:00Z","body":"壳 0.4.10（预发布）\nversionCode 23",
           "assets":[{"name":"ZXYS-Next-0.4.10-android-arm64-v8a.zip","size":46000000,"browser_download_url":"https://x/v10a.zip"},
                     {"name":"ZXYS-Next-0.4.10-android-armeabi-v7a.zip","size":45700000,"browser_download_url":"https://x/v10b.zip"}]}
        ]"""
        val rel = TvToolbox.pickRelease(json, TvAbi.V7A)!!
        assertEquals("0.4.10", rel.version)
        assertEquals(23, rel.versionCode)
        assertEquals("ZXYS-Next-0.4.10-android-armeabi-v7a.zip", rel.name)
        val tv = TvInfo(25, "7.1.2", listOf("armeabi-v7a"), 22, "0.4.9")
        assertEquals(false, TvToolbox.isUpToDate(tv, rel))
        assertEquals(true, TvToolbox.isUpToDate(tv.copy(installedCode = 23, installedName = "0.4.10"), rel))
    }
}
