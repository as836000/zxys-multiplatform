package com.linas.zxys.adb

import com.linas.zxys.data.CrashLog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 给电视装桌面：HOME 解析（相对类名展开、dumpsys 段内找包）、不兼容拦截、以及 Windows OpenGL 崩溃降级判据。
 */
class ToolboxDesktopTest {

    @Test
    fun shortComponentAndSafePackage() {
        // 0.4.24：全名 → 短名（用户研究的两写法都试）；短名本身不变；别的包组件原样
        assertEquals("com.zxys.tvdesktop/.DesktopActivity",
            AdbText.shortComponent("com.zxys.tvdesktop/com.zxys.tvdesktop.DesktopActivity"))
        assertEquals("com.zxys.tvdesktop/.DesktopActivity",
            AdbText.shortComponent("com.zxys.tvdesktop/.DesktopActivity"))
        assertEquals("com.example.other/com.other.Main",
            AdbText.shortComponent("com.example.other/com.other.Main"))
        assertTrue(AdbText.isSafeComponent("com.zxys.tvdesktop/.DesktopActivity"))
        // 冻结包名校验：只许包名字符，带空格/引号/命令拼接的一律拒
        assertTrue(AdbText.isSafePackage("com.yunos.launcher"))
        assertFalse(AdbText.isSafePackage("com.yunos.launcher; rm -rf /"))
        assertFalse(AdbText.isSafePackage("no dot"))
        assertFalse(AdbText.isSafePackage(""))
    }

    @Test
    fun subtitlePrefOffsetRoundTrip() {
        // 0.4.24：字幕延迟按集存档往返；老存档缺字段默认 0（同步）
        val pref = com.linas.zxys.data.Stores.SubtitlePref(fontScale = 1.25f, subtitleOffsetMs = 1500L)
        val back = com.linas.zxys.data.Stores.SubtitlePref.fromJson(pref.toJson())
        assertEquals(1500L, back.subtitleOffsetMs)
        assertEquals(1.25f, back.fontScale)
        val legacy = com.linas.zxys.data.Stores.SubtitlePref.fromJson(
            kotlinx.serialization.json.JsonObject(pref.toJson().filterKeys { it != "subtitleOffsetMs" }))
        assertEquals(0L, legacy.subtitleOffsetMs)
    }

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
    fun parseHomeComponentOldFormat() {
        // 安卓 6 dumpsys：按 Action 分组，组件行后面跟 Action/Category 明细行，中间还有空行，没有 category 段头
        val dumpsys = """
            Activity Resolver Table:
              Non-Data Actions:
                android.intent.action.MAIN:
                  abc111 com.example.other/.OtherMain filter 111
                    Action: "android.intent.action.MAIN"
                    Category: "android.intent.category.LAUNCHER"

                  def222 com.zxys.tvdesktop/.DesktopActivity filter 222
                    Action: "android.intent.action.MAIN"
                    Category: "android.intent.category.HOME"
                    Category: "android.intent.category.DEFAULT"
                    Category: "android.intent.category.LEANBACK_LAUNCHER"
        """.trimIndent()
        assertEquals("com.zxys.tvdesktop/com.zxys.tvdesktop.DesktopActivity",
            AdbText.parseHomeComponent(dumpsys, "com.zxys.tvdesktop"))
        assertNull(AdbText.parseHomeComponent(dumpsys, "com.example.other"))
    }

    @Test
    fun parseHomeComponentBlankLineInHomeSegment() {
        val dumpsys = """
            Activity Resolver Table:
              Non-Data Actions:
                android.intent.action.MAIN:
                  android.intent.category.LAUNCHER:
                    abc111 com.zxys.tvdesktop/.DesktopActivity filter 111

                  android.intent.category.HOME:
                    def222 com.zxys.tvdesktop/.DesktopActivity filter 222
                      Categories:
                        android.intent.category.HOME
        """.trimIndent()
        assertEquals("com.zxys.tvdesktop/com.zxys.tvdesktop.DesktopActivity",
            AdbText.parseHomeComponent(dumpsys, "com.zxys.tvdesktop"))
    }

    @Test
    fun parsePreferredHomeAlwaysOnly() {
        val always = """
            Preferred Activities User 0:
              Non-Data Actions:
                android.intent.action.MAIN:
                  PreferredActivity{0x11 com.youku.taitan.tv/.TvHome}
                    mMatch=0x100000 mAlways=true
                    Selected from:
                      com.youku.taitan.tv/.TvHome
                    Action: "android.intent.action.MAIN"
                    Category: "android.intent.category.HOME"
        """.trimIndent()
        assertEquals("com.youku.taitan.tv/com.youku.taitan.tv.TvHome", AdbText.parsePreferredHome(always, true))
        assertEquals("com.youku.taitan.tv/com.youku.taitan.tv.TvHome", AdbText.parsePreferredHome(always, false))

        // 只「上次选过」不是「始终」：alwaysOnly=true 必须认不出（设默认轮询靠它，防误报已设好）
        val lastChosen = always.replace("mAlways=true", "mAlways=false")
        assertNull(AdbText.parsePreferredHome(lastChosen, true))
        assertEquals("com.youku.taitan.tv/com.youku.taitan.tv.TvHome", AdbText.parsePreferredHome(lastChosen, false))
        assertNull(AdbText.parsePreferredHome("", true))
    }

    @Test
    fun parsePreferredHomeSkipsNonHomeEntry() {
        // 前面一条 MAIN+LAUNCHER 的首选记录不能被认成本条 HOME 记录的组件
        val out = """
            Preferred Activities User 0:
              Non-Data Actions:
                android.intent.action.MAIN:
                  PreferredActivity{0x11 com.example.other/.OtherMain}
                    mMatch=0x100000 mAlways=true
                    Action: "android.intent.action.MAIN"
                    Category: "android.intent.category.LAUNCHER"
                  PreferredActivity{0x22 com.zxys.tvdesktop/.DesktopActivity}
                    mMatch=0x100000 mAlways=true
                    Action: "android.intent.action.MAIN"
                    Category: "android.intent.category.HOME"
        """.trimIndent()
        assertEquals("com.zxys.tvdesktop/com.zxys.tvdesktop.DesktopActivity", AdbText.parsePreferredHome(out, true))
    }

    @Test
    fun ourDesktopBuiltin() {
        assertEquals("https://github.com/as836000/zxys-tv-desktop/releases/download/v0.1.2/zxys-tv-desktop-0.1.2-universal.apk",
            TvToolbox.OUR_DESKTOP_URL)
        assertEquals("zxys-tv-desktop-0.1.2-universal.apk", TvToolbox.OUR_DESKTOP_NAME)
        assertEquals(11828173L, TvToolbox.OUR_DESKTOP_SIZE)
        assertTrue(AdbText.isSafeComponent(TvToolbox.OUR_DESKTOP_COMPONENT))
        // 作者自有 MagicBox_M17：安卓 6.1（SDK 23）32 位电视不能被通用包误拦
        assertNull(TvToolbox.desktopIncompatibleReason(tv(23, "armeabi-v7a"), TvToolbox.OUR_DESKTOP_NAME))
        assertNull(TvToolbox.desktopIncompatibleReason(tv(23, "armeabi-v7a"), "zxys-tv-desktop-0.1.2-universal.apk"))
    }

    @Test
    fun ourDesktopCacheNameKeepsOriginalName() {
        // 0.4.23 回归：内置桌面直链是 zxys-tv-desktop 仓库的，缓存名不能再被加哈希前缀（加了就跟入口核对对不上）
        assertEquals(TvToolbox.OUR_DESKTOP_NAME, TvToolbox.cacheFileName(TvToolbox.OUR_DESKTOP_URL, TvToolbox.OUR_DESKTOP_NAME))
        // 壳自己的发布页直链同样保留原名
        assertEquals("zxys-next-0.4.23-a7.apk",
            TvToolbox.cacheFileName("https://github.com/${TvToolbox.REPO}/releases/download/v0.4.23/zxys-next-0.4.23-a7.apk", "zxys-next-0.4.23-a7.apk"))
        // 别的链接：仍加哈希前缀防同名拿错缓存
        val other = TvToolbox.cacheFileName("https://example.com/some/desktop.apk", "desktop.apk")
        assertFalse(other == "desktop.apk")
        assertTrue(other.endsWith("_desktop.apk"))
    }

    @Test
    fun ourDesktopNameSuffixMatch() {
        // 0.4.23 回归：带哈希前缀的缓存名、工具箱里选的同名包，都要认成「我们的桌面」
        assertTrue(TvToolbox.isOurDesktopApk(TvToolbox.OUR_DESKTOP_NAME))
        assertTrue(TvToolbox.isOurDesktopApk("1a2b3c4_" + TvToolbox.OUR_DESKTOP_NAME))
        assertFalse(TvToolbox.isOurDesktopApk("other-desktop.apk"))
        assertFalse(TvToolbox.isOurDesktopApk(TvToolbox.OUR_DESKTOP_NAME + "x"))
        assertFalse(TvToolbox.isOurDesktopApk(""))
    }

    @Test
    fun packageOfKnownComponent() {
        // 0.4.23 回归：已知入口先拿包名加进候选查 dumpsys（桌面早装过、不在安装差集里时靠它）
        assertEquals("com.zxys.tvdesktop", AdbText.packageOfComponent(TvToolbox.OUR_DESKTOP_COMPONENT))
        assertEquals("me.efesser.flauncher", AdbText.packageOfComponent("me.efesser.flauncher/me.efesser.flauncher.MainActivity"))
        assertNull(AdbText.packageOfComponent(""))
        assertNull(AdbText.packageOfComponent("no slash here"))
        assertNull(AdbText.packageOfComponent("DesktopActivity"))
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
    fun deviceOwnerParseNoneAndUnknown() {
        // 明说无所有者才认 NONE；空、报错文案、无关组件都必须 UNKNOWN（读不到绝不能当无所有者往下设）
        assertEquals(DeviceOwnerKind.NONE, AdbText.parseDeviceOwner("No device owner.").kind)
        assertEquals(DeviceOwnerKind.NONE, AdbText.parseDeviceOwner("Device owner: null").kind)
        assertEquals(DeviceOwnerKind.UNKNOWN, AdbText.parseDeviceOwner("").kind)
        assertEquals(DeviceOwnerKind.UNKNOWN, AdbText.parseDeviceOwner("Error: Unknown command: get-device-owner").kind)
        assertEquals(DeviceOwnerKind.UNKNOWN, AdbText.parseDeviceOwner("Unknown command 'get-device-owner'").kind)
        assertEquals(DeviceOwnerKind.UNKNOWN, AdbText.parseDeviceOwner("com.example.other/.Main filter 1").kind)
    }

    @Test
    fun deviceOwnerParseHomeownerAndOther() {
        val full = AdbText.parseDeviceOwner("Device owner: com.zxys.homeowner/com.zxys.homeowner.AdminReceiver")
        assertEquals(DeviceOwnerKind.HOMEOWNER, full.kind)
        assertEquals("com.zxys.homeowner", full.pkg)
        assertEquals("com.zxys.homeowner/com.zxys.homeowner.AdminReceiver", full.component)
        // 短名写法展开全名
        val short = AdbText.parseDeviceOwner("Device owner: com.zxys.homeowner/.AdminReceiver")
        assertEquals(DeviceOwnerKind.HOMEOWNER, short.kind)
        assertEquals(full.component, short.component)
        // 别人家的所有者
        val other = AdbText.parseDeviceOwner("Device owner: com.example.mdm/.Admin")
        assertEquals(DeviceOwnerKind.OTHER, other.kind)
        assertEquals("com.example.mdm", other.pkg)
        assertEquals("com.example.mdm/com.example.mdm.Admin", other.component)
        // 单行裸组件也认
        assertEquals(DeviceOwnerKind.HOMEOWNER, AdbText.parseDeviceOwner("com.zxys.homeowner/.AdminReceiver").kind)
        assertEquals(DeviceOwnerKind.OTHER, AdbText.parseDeviceOwner("com.example.mdm/.Admin").kind)
    }

    @Test
    fun deviceOwnerParseDumpsysStyle() {
        // dumpsys device_policy：所有者头下面跟 info（packageName=）；同级下个段头（Policies）里的组件不能冒充所有者
        val byPkg = """
            Current Device Policy Manager state:
                Device Owner:
                  packageName=com.example.otherowner
                  userId=0
                Policies:
                  com.zxys.homeowner/.AdminReceiver
        """.trimIndent()
        val r = AdbText.parseDeviceOwner(byPkg)
        assertEquals(DeviceOwnerKind.OTHER, r.kind)
        assertEquals("com.example.otherowner", r.pkg)
        val homePkg = byPkg.replace("com.example.otherowner", "com.zxys.homeowner")
        assertEquals(DeviceOwnerKind.HOMEOWNER, AdbText.parseDeviceOwner(homePkg).kind)
        assertEquals("com.zxys.homeowner", AdbText.parseDeviceOwner(homePkg).pkg)
        val byComp = """
            mDeviceOwner:
              com.zxys.homeowner/.AdminReceiver
        """.trimIndent()
        val rc = AdbText.parseDeviceOwner(byComp)
        assertEquals(DeviceOwnerKind.HOMEOWNER, rc.kind)
        assertEquals("com.zxys.homeowner/com.zxys.homeowner.AdminReceiver", rc.component)
    }

    @Test
    fun deviceOwnerSetCommandConstruction() {
        assertEquals("dpm set-device-owner com.zxys.homeowner/com.zxys.homeowner.AdminReceiver",
            AdbText.deviceOwnerSetCommand(TvToolbox.HOMEOWNER_COMPONENT))
        assertEquals("dpm set-device-owner com.zxys.homeowner/.AdminReceiver",
            AdbText.deviceOwnerSetCommand(AdbText.shortComponent(TvToolbox.HOMEOWNER_COMPONENT)))
        // 带命令拼接符、空格的绝不拼进 shell
        assertFailsWith<IllegalArgumentException> { AdbText.deviceOwnerSetCommand("a.b/.C; rm -rf /") }
        assertFailsWith<IllegalArgumentException> { AdbText.deviceOwnerSetCommand("a.b/C D") }
        assertFailsWith<IllegalArgumentException> { AdbText.deviceOwnerSetCommand("") }
    }

    @Test
    fun homeownerAndOtaConstantsSafe() {
        assertTrue(AdbText.isSafeComponent(TvToolbox.HOMEOWNER_COMPONENT))
        assertTrue(AdbText.isSafePackage(TvToolbox.HOMEOWNER_PACKAGE))
        assertEquals("com.zxys.homeowner", TvToolbox.HOMEOWNER_COMPONENT.substringBefore('/'))
        // 自动更新目标包：公开教程核实的云OS 系统升级包，且绝不是咱们桌面、也不是泰坦桌面
        assertEquals("com.yunos.osupdate", TvToolbox.OTA_UPDATE_PACKAGE)
        assertTrue(AdbText.isSafePackage(TvToolbox.OTA_UPDATE_PACKAGE))
        assertFalse(TvToolbox.OTA_UPDATE_PACKAGE == TvToolbox.OUR_DESKTOP_COMPONENT.substringBefore('/'))
        assertFalse(TvToolbox.OTA_UPDATE_PACKAGE == "com.youku.taitan.tv")
        assertFalse(TvToolbox.HOMEOWNER_PACKAGE == TvToolbox.OUR_DESKTOP_COMPONENT.substringBefore('/'))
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
