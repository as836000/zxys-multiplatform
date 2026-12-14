package com.linas.zxys.adb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 0.4.12：安卓 5.x 盒子（天猫魔盒）一键装：getprop 读法、armeabi 映射、SDK 门槛、只挑 0.4.12+、GitHub 失败都有原因。
 */
class Toolbox0412Test {
    // 安卓 5.1 盒子：老 shell（pty）\r\n 行尾；没装壳 → 没有 dumpsys 段
    private val android51 = "ZX_SDK=22\r\nZX_REL=5.1.1\r\nZX_ABILIST=armeabi-v7a,armeabi\r\nZX_ABI=armeabi-v7a\r\nZX_ABI2=armeabi\r\nZX_END\r\n"
    // abilist 读不到（空行）、只报 armeabi 的老盒子
    private val armeabiOnly = "ZX_SDK=21\r\nZX_REL=5.0.2\r\nZX_ABILIST=\r\nZX_ABI=armeabi\r\nZX_ABI2=\r\nZX_END\r\n"

    private val releases = """[
      {"tag_name":"v0.4.11","draft":false,"prerelease":true,"published_at":"2026-12-13T12:20:00Z","body":"壳 0.4.11 versionCode 24",
       "assets":[{"name":"ZXYS-Next-0.4.11-android-arm64-v8a.zip","size":45358696,"browser_download_url":"https://x/11a.zip"},
                 {"name":"ZXYS-Next-0.4.11-android-armeabi-v7a.zip","size":45045282,"browser_download_url":"https://x/11b.zip"}]},
      {"tag_name":"v0.4.12","draft":false,"prerelease":true,"published_at":"2026-12-14T03:00:00Z","body":"壳 0.4.12\nversionCode 25",
       "assets":[{"name":"ZXYS-Next-0.4.12-android-arm64-v8a.zip","size":45400000,"browser_download_url":"https://x/12a.zip"},
                 {"name":"ZXYS-Next-0.4.12-android-armeabi-v7a.zip","size":45100000,"browser_download_url":"https://x/12b.zip"}]}
    ]"""
    private val onlyOld = """[
      {"tag_name":"v0.4.11","draft":false,"prerelease":true,"published_at":"2026-12-13T12:20:00Z","body":"壳 0.4.11 versionCode 24",
       "assets":[{"name":"ZXYS-Next-0.4.11-android-armeabi-v7a.zip","size":45045282,"browser_download_url":"https://x/11b.zip"}]},
      {"tag_name":"v0.4.2","draft":false,"published_at":"2026-12-11T11:53:00Z","body":"",
       "assets":[{"name":"ZXYS-Next-0.4.2-android.zip","size":85044375,"browser_download_url":"https://x/42.zip"}]}
    ]"""

    @Test
    fun parseAndroid5Getprop() {
        val ti = TvAbi.parseInfo(android51)
        assertEquals(22, ti.sdk)
        assertEquals("5.1.1", ti.release)
        assertEquals(listOf("armeabi-v7a", "armeabi"), ti.abis)
        assertNull(ti.installedCode)
        assertEquals(TvAbi.V7A, TvAbi.pick(ti.abis))
        assertTrue(ti.summary.contains("安卓 5.1.1") && ti.summary.contains("32 位"))
        // 安卓 5.x 能装（0.4.12 minSdk 21），但只能装 0.4.12+
        assertNull(TvToolbox.unsupportedReason(ti))
        assertEquals(TvToolbox.FIRST_CODE_FOR_SDK21, TvToolbox.minCodeFor(ti))
    }

    @Test
    fun armeabiOnlyFallsBackToV7a() {
        val ti = TvAbi.parseInfo(armeabiOnly)
        assertEquals(21, ti.sdk)
        assertEquals(listOf("armeabi"), ti.abis) // abilist 空 → 退到 cpu.abi / abi2
        assertEquals(TvAbi.V7A, TvAbi.pick(ti.abis))
        assertNull(TvAbi.pick(listOf("x86_64", "x86")))
        assertEquals(TvAbi.V8A, TvAbi.pick(listOf("arm64-v8a", "armeabi-v7a", "armeabi")))
    }

    @Test
    fun sdkGate() {
        val kitkat = TvInfo(19, "", listOf("armeabi-v7a"), null, null)
        assertTrue(TvToolbox.unsupportedReason(kitkat)!!.contains("安卓 4.4"))
        assertNull(TvToolbox.unsupportedReason(TvInfo(23, "6.0", listOf("armeabi-v7a"), null, null)))
        assertNull(TvToolbox.minCodeFor(TvInfo(23, "6.0", emptyList(), null, null)))
        assertNull(TvToolbox.unsupportedReason(TvInfo(0, "", emptyList(), null, null))) // 读不到 SDK 不拦
    }

    @Test
    fun android5PicksOnlySdk21Release() {
        val ti = TvAbi.parseInfo(android51)
        val rel = TvToolbox.pickFromResponse(200, releases, TvAbi.V7A, ti)
        assertEquals("0.4.12", rel.version)
        assertEquals("ZXYS-Next-0.4.12-android-armeabi-v7a.zip", rel.name)
        // 只有老版本：给出明确原因，不静默
        val e = assertFailsWith<AdbException> { TvToolbox.pickFromResponse(200, onlyOld, TvAbi.V7A, ti) }
        assertTrue(e.message!!.contains("安卓 5.1.1") && e.message!!.contains("0.4.12"), e.message)
        // 安卓 7 电视照旧拿最新（含老版本）
        val tv7 = TvInfo(25, "7.1.2", listOf("armeabi-v7a"), null, null)
        assertEquals("0.4.11", TvToolbox.pickFromResponse(200, onlyOld, TvAbi.V7A, tv7).version)
    }

    @Test
    fun githubFailuresHaveReasons() {
        val ti = TvAbi.parseInfo(android51)
        val limited = assertFailsWith<AdbException> { TvToolbox.pickFromResponse(403, "", TvAbi.V7A, ti) }
        assertTrue(limited.message!!.startsWith("网络获取版本失败") && limited.message!!.contains("重试"))
        val down = assertFailsWith<AdbException> { TvToolbox.pickFromResponse(502, "", TvAbi.V7A, ti) }
        assertTrue(down.message!!.contains("502"))
        val junk = assertFailsWith<AdbException> { TvToolbox.pickFromResponse(200, "<html>", TvAbi.V7A, ti) }
        assertTrue(junk.message!!.startsWith("网络获取版本失败"))
    }

    @Test
    fun olderSdkInstallFailureText() {
        val t = InstallText.explainFailure("Failure [INSTALL_FAILED_OLDER_SDK]")
        assertTrue(t.contains("安卓 5.0"))
    }
}
