package com.linas.zxys.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 0.4.11 本机自更新：最新 Release（含预发布）、versionCode、本机 ABI 的包、比版本。 */
class SelfUpdate0411Test {
    private fun rel(tag: String, at: String, code: Int?, assets: List<String>, draft: Boolean = false) = """
        {"tag_name":"$tag","draft":$draft,"prerelease":true,"published_at":"$at","html_url":"https://github.com/as836000/zxys-multiplatform/releases/tag/$tag",
         "body":"壳 ${tag.removePrefix("v")}（预发布）${code?.let { " · versionCode $it" } ?: ""}",
         "assets":[${assets.joinToString(",") { """{"name":"$it","size":45000000,"browser_download_url":"https://github.com/x/$it"}""" }}]}
    """.trimIndent()

    private val json = "[" + listOf(
        rel("v0.4.10", "2026-12-13T10:10:00Z", 23, listOf("ZXYS-Next-0.4.10-android-arm64-v8a.zip", "ZXYS-Next-0.4.10-android-armeabi-v7a.zip")),
        rel("v0.4.12", "2026-12-14T10:00:00Z", 25, listOf("ZXYS-Next-0.4.12-android-arm64-v8a.zip", "ZXYS-Next-0.4.12-android-armeabi-v7a.zip", "ZXYS-Next-0.4.12-mac-intel.dmg")),
        rel("v0.4.13-draft", "2026-12-15T10:00:00Z", 26, listOf("ZXYS-Next-0.4.13-android-arm64-v8a.zip"), draft = true),
    ).joinToString(",") + "]"

    @Test
    fun picksNewestNonDraftAndAbiAsset() {
        val f = assertNotNull(SelfUpdate.parse(json, "armeabi-v7a"))
        assertEquals("v0.4.12", f.tag)
        assertEquals(25, f.versionCode)
        assertEquals("ZXYS-Next-0.4.12-android-armeabi-v7a.zip", f.apk?.name)
        assertTrue(f.pageUrl.endsWith("/tag/v0.4.12"))
        assertTrue(SelfUpdate.isNewer(f, myCode = 24, myName = "0.4.11"))
        assertFalse(SelfUpdate.isNewer(f, myCode = 25, myName = "0.4.12"))
        val v8 = assertNotNull(SelfUpdate.parse(json, "arm64-v8a"))
        assertEquals("ZXYS-Next-0.4.12-android-arm64-v8a.zip", v8.apk?.name)
    }

    @Test
    fun iosDesktopGetPageOnly() {
        val f = assertNotNull(SelfUpdate.parse(json, null))
        assertNull(f.apk)
        assertEquals("v0.4.12", f.tag)
    }

    @Test
    fun newestWithoutAndroidAssetFallsBackToOneThatHasIt() {
        val j = "[" + rel("v0.5.0", "2026-12-20T00:00:00Z", 30, listOf("ZXYS-Next-0.5.0-mac-intel.dmg")) + "," +
            rel("v0.4.12", "2026-12-14T10:00:00Z", 25, listOf("ZXYS-Next-0.4.12-android-arm64-v8a.zip")) + "]"
        val f = assertNotNull(SelfUpdate.parse(j, "arm64-v8a"))
        assertEquals("v0.4.12", f.tag)
        assertEquals(25, f.apk?.versionCode)
    }

    @Test
    fun versionNameFallbackAndThrottle() {
        val f = SelfUpdate.Found("v0.4.12", "0.4.12", null, "", null)
        assertTrue(SelfUpdate.isNewer(f, 24, "0.4.11"))
        assertFalse(SelfUpdate.isNewer(f, 24, "0.4.12"))
        assertTrue(SelfUpdate.shouldAutoCheck(0, 1_000_000_000L))
        assertFalse(SelfUpdate.shouldAutoCheck(1_000_000_000L, 1_000_000_000L + 3600_000L))
        assertTrue(SelfUpdate.shouldAutoCheck(1_000_000_000L, 1_000_000_000L + 21 * 3600_000L))
    }
}
