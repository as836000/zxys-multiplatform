package com.linas.zxys.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 0.3.1：jar 原生库默认隔离规则。 */
class NativeLibPolicyTest {
    @Test
    fun blacklistMatchesDanmuLibs() {
        assertTrue(NativeLibPolicy.isBlacklisted("/data/user/0/com.linas.tvplayer.next/cache/danMugo_v7.so"))
        assertTrue(NativeLibPolicy.isBlacklisted("danMugo.so"))
        assertTrue(NativeLibPolicy.isBlacklisted("DANMUGO_V8.SO"))
        assertTrue(NativeLibPolicy.isBlacklisted("libdanmu_core.so"))
        assertTrue(NativeLibPolicy.isBlacklisted("libijkdanmaku.so"))
        assertFalse(NativeLibPolicy.isBlacklisted("wexguard_v7.so"))
        assertFalse(NativeLibPolicy.isBlacklisted("libvlc.so"))
        assertFalse(NativeLibPolicy.isBlacklisted("danMugo_v7.so.tmp"))
        for (n in NativeLibPolicy.PRESEED_NAMES) assertTrue(NativeLibPolicy.isBlacklisted(n), n)
    }

    @Test
    fun shouldBlockOnRealArm() {
        // 真 ARM：只挡黑名单
        assertTrue(NativeLibPolicy.shouldBlock("danMugo_v7.so", nativeBridge = false, allowJarNative = false))
        assertFalse(NativeLibPolicy.shouldBlock("libfoo.so", nativeBridge = false, allowJarNative = false))
        assertFalse(NativeLibPolicy.shouldBlock("wexguard_v7.so", nativeBridge = false, allowJarNative = false))
    }

    @Test
    fun shouldBlockOnNativeBridge() {
        assertTrue(NativeLibPolicy.shouldBlock("danMugo_v7.so", nativeBridge = true, allowJarNative = false))
        assertTrue(NativeLibPolicy.shouldBlock("libfoo.so", nativeBridge = true, allowJarNative = false))
        // Guard 解密库是 jar 能跑的前提，不挡
        assertFalse(NativeLibPolicy.shouldBlock("ftyguard_v8.so", nativeBridge = true, allowJarNative = false))
        assertFalse(NativeLibPolicy.shouldBlock("abcd1234_wexguard_v7.so", nativeBridge = true, allowJarNative = false))
        // 不是 .so 不管
        assertFalse(NativeLibPolicy.shouldBlock("cookie.txt", nativeBridge = true, allowJarNative = false))
    }

    @Test
    fun allowSwitchReleasesEverything() {
        assertFalse(NativeLibPolicy.shouldBlock("danMugo_v7.so", nativeBridge = true, allowJarNative = true))
        assertFalse(NativeLibPolicy.shouldBlock("libfoo.so", nativeBridge = true, allowJarNative = true))
    }

    @Test
    fun nativeBridgeDetection() {
        // 蓝叠 7.1.1：首选 x86，APK 只带 ARM → 进程跑在 arm 目录
        assertTrue(NativeLibPolicy.isNativeBridge(listOf("x86", "armeabi-v7a", "armeabi"), "arm", "0"))
        assertTrue(NativeLibPolicy.isNativeBridge(listOf("x86_64", "x86", "arm64-v8a"), "arm64", null))
        // 属性非 0
        assertTrue(NativeLibPolicy.isNativeBridge(listOf("x86_64", "x86"), "x86_64", "libhoudini.so"))
        assertTrue(NativeLibPolicy.isNativeBridge(listOf("x86_64"), "x86_64", "", hasTranslatorLib = true))
        // 真 ARM 盒子 / 手机
        assertFalse(NativeLibPolicy.isNativeBridge(listOf("armeabi-v7a", "armeabi"), "arm", "0"))
        assertFalse(NativeLibPolicy.isNativeBridge(listOf("arm64-v8a", "armeabi-v7a"), "arm64", ""))
        assertFalse(NativeLibPolicy.isNativeBridge(listOf("arm64-v8a"), "arm64", null, hasTranslatorLib = true))
        // 纯 x86 进程、没转译
        assertFalse(NativeLibPolicy.isNativeBridge(listOf("x86_64", "x86"), "x86_64", "0"))
    }

    @Test
    fun elfMachine() {
        val h = ByteArray(20)
        h[0] = 0x7F; h[1] = 'E'.code.toByte(); h[2] = 'L'.code.toByte(); h[3] = 'F'.code.toByte(); h[5] = 1
        h[18] = 40
        assertEquals(40, NativeLibPolicy.elfMachine(h))
        assertTrue(NativeLibPolicy.isArmMachine(NativeLibPolicy.elfMachine(h)))
        h[18] = 3
        assertFalse(NativeLibPolicy.isArmMachine(NativeLibPolicy.elfMachine(h)))
        assertNull(NativeLibPolicy.elfMachine(ByteArray(20)))
    }

    @Test
    fun findCulpritFromLogcat() {
        val log = listOf(
            "12-11 12:00:00.100  4321  4400 I ZXYS    : Playing",
            "12-11 12:00:00.500  4321  4450 D linker  : Added shared library /data/app/com.linas.tvplayer.next-1/lib/arm/libvlc.so for ClassLoader",
            "12-11 12:00:01.200  4321  4460 D linker  : Added shared library /data/user/0/com.linas.tvplayer.next/cache/danMugo_v7.so for ClassLoader",
            "12-11 12:00:01.900  4321  4460 F libc    : Fatal signal 4 (SIGILL), code 2, fault addr 0xdead0000 in tid 4460 (Thread-27)",
        )
        assertEquals("/data/user/0/com.linas.tvplayer.next/cache/danMugo_v7.so", NativeLibPolicy.findCulprit(log))
        assertNull(NativeLibPolicy.findCulprit(log.dropLast(1)))
    }
}
