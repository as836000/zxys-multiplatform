package com.linas.zxys.adb

import com.linas.zxys.data.CrashLog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 给电视装桌面：HOME 解析（相对类名展开、dumpsys 段内找包）、不兼容拦截、以及 Windows OpenGL 崩溃降级判据。
 */
class ToolboxDesktopTest {

    @Test
    fun parseHomeResolveExpandsRelative() {
        val out = "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\ncom.android.tvlauncher/.TvLauncher\n"
        assertEquals("com.android.tvlauncher/com.android.tvlauncher.TvLauncher", AdbText.parseHomeResolve(out))
    }

    @Test
    fun parseHomeResolveFullNameAndGarbage() {
        assertEquals("me.efesser.flauncher/.MainActivity".replace("/.", "/me.efesser.flauncher."),
            AdbText.parseHomeResolve("me.efesser.flauncher/.MainActivity"))
        assertNull(AdbText.parseHomeResolve("No activity found"))
        assertNull(AdbText.parseHomeResolve(""))
    }

    @Test
    fun parseHomeComponentFromDumpsys() {
        val dumpsys = """
            Activity Resolver Table:
              Non-Data Actions:
                android.intent.action.MAIN:
                  android.intent.category.LAUNCHER:
                    abc123 com.example.other/.OtherMain filter 111
                android.intent.category.HOME:
                  def456 me.efesser.flauncher/.MainActivity filter 222
                  Categories:
                    android.intent.category.HOME
        """.trimIndent()
        assertEquals("me.efesser.flauncher/me.efesser.flauncher.MainActivity",
            AdbText.parseHomeComponent(dumpsys, "me.efesser.flauncher"))
        assertNull(AdbText.parseHomeComponent(dumpsys, "com.example.other"))
        assertNull(AdbText.parseHomeComponent("", "me.efesser.flauncher"))
    }

    @Test
    fun safeComponentRejectsShellJunk() {
        assertTrue(AdbText.isSafeComponent("me.efesser.flauncher/me.efesser.flauncher.MainActivity"))
        assertFalse(AdbText.isSafeComponent("a.b/.C; rm -rf /"))
        assertFalse(AdbText.isSafeComponent("a.b/C D"))
        assertFalse(AdbText.isSafeComponent(""))
    }

    private fun tv(sdk: Int, vararg abis: String) = TvInfo(sdk, "", abis.toList(), null, null)

    @Test
    fun desktopIncompatible() {
        // 系统太老
        assertTrue(TvToolbox.desktopIncompatibleReason(tv(19, "armeabi-v7a"), "flauncher.apk") != null)
        // 64 位包给纯 32 位盒子
        assertTrue(TvToolbox.desktopIncompatibleReason(tv(28, "armeabi-v7a", "armeabi"), "flauncher-arm64-v8a-release.apk") != null)
        // x86 包
        assertTrue(TvToolbox.desktopIncompatibleReason(tv(28, "arm64-v8a"), "flauncher-x86_64-release.apk") != null)
        // 非 ARM CPU
        assertTrue(TvToolbox.desktopIncompatibleReason(tv(28, "x86_64"), "desktop.apk") != null)
        // 通用包 / 对版包 / 读不到系统时不拦
        assertNull(TvToolbox.desktopIncompatibleReason(tv(28, "arm64-v8a"), "flauncher-universal-release.apk"))
        assertNull(TvToolbox.desktopIncompatibleReason(tv(28, "arm64-v8a", "armeabi-v7a"), "flauncher-armeabi-v7a-release.apk"))
        assertNull(TvToolbox.desktopIncompatibleReason(tv(0), "desktop.apk"))
    }

    @Test
    fun openGlCrashDowngradePredicate() {
        // 截图那种：会话标记还在，渲染 OPENGL 是最后一步
        assertTrue(CrashLog.openGlCrashDowngrade(true, "12-18 12:07:32 渲染 OPENGL"))
        // 后面还有播放足迹也认（崩溃可能发生在开播后）
        assertTrue(CrashLog.openGlCrashDowngrade(true, "12-18 12:07:32 渲染 OPENGL\n12-18 12:07:40 播放中"))
        // 正常退出过（会话标记已删）不降级
        assertFalse(CrashLog.openGlCrashDowngrade(false, "12-18 12:07:32 渲染 OPENGL"))
        // 实际是 Direct3D / 软件渲染的不降级
        assertFalse(CrashLog.openGlCrashDowngrade(true, "12-18 12:07:32 渲染 DIRECT3D"))
        assertFalse(CrashLog.openGlCrashDowngrade(true, "12-18 12:07:32 渲染 SOFTWARE"))
        // 没有足迹不降级
        assertFalse(CrashLog.openGlCrashDowngrade(true, "（无）"))
    }
}
