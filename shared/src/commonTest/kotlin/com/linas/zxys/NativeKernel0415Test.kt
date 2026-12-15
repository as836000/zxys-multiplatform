package com.linas.zxys

import com.linas.zxys.platform.NativeKernelProbe
import com.linas.zxys.platform.NativePlayers
import com.linas.zxys.platform.PlayerEngines
import com.linas.zxys.platform.PlayerKernel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 0.4.15：天猫魔盒 YunOS 旧 Guava → 系统原生内核（Media3）判不可用、固定 libVLC；运行时链接类错误识别。 */
class NativeKernel0415Test {
    // 名字与 JVM 的链接类错误一样（common 里没有这些类，判定按类名走）
    private class NoSuchMethodError(m: String) : Throwable(m)
    private class ExceptionInInitializerError(c: Throwable) : Throwable(c)

    private val savedFactory = NativePlayers.factory
    private val savedPreferred = NativePlayers.preferred
    private val savedReason = NativePlayers.unavailableReason

    @AfterTest fun restore() {
        NativePlayers.factory = savedFactory
        NativePlayers.preferred = savedPreferred
        NativePlayers.unavailableReason = savedReason
    }

    @Test fun normalApkGuavaIsUsable() {
        assertNull(NativeKernelProbe.decide(hasBuildOrThrow = true, guavaFromSystem = false))
    }

    @Test fun yunosOldSystemGuavaIsUnusable() {
        // 闪退日志：ImmutableMap$Builder 来自 /system/framework/libyunosfw.jar，没有 buildOrThrow()
        assertNotNull(NativeKernelProbe.decide(hasBuildOrThrow = false, guavaFromSystem = true))
        assertNotNull(NativeKernelProbe.decide(hasBuildOrThrow = false, guavaFromSystem = false))
    }

    @Test fun systemGuavaShadowingIsTreatedAsUnusable() {
        assertNotNull(NativeKernelProbe.decide(hasBuildOrThrow = true, guavaFromSystem = true))
    }

    @Test fun probeFailureFallsBackToVlc() {
        assertNotNull(NativeKernelProbe.decide(hasBuildOrThrow = true, guavaFromSystem = false, probeFailed = true))
    }

    @Test fun linkageErrorsRecognisedThroughCauses() {
        assertTrue(NativeKernelProbe.isLinkageFailure(NoSuchMethodError("buildOrThrow")))
        assertTrue(NativeKernelProbe.isLinkageFailure(RuntimeException("wrap", ExceptionInInitializerError(NoSuchMethodError("x")))))
        assertFalse(NativeKernelProbe.isLinkageFailure(IllegalStateException("404")))
    }

    @Test fun disableRemovesNativeFactorySoOnlyBackupIsCreated() {
        NativePlayers.factory = { _ -> error("不该建系统原生内核") }
        NativePlayers.disable("测试")
        assertNull(NativePlayers.factory)
        assertEquals(PlayerKernel.Backup, NativePlayers.preferred)
        assertEquals("测试", NativePlayers.unavailableReason)
        // 没有系统原生工厂时 PlayerEngines.create 直接给备用（不包双内核）
        val made = runCatching { PlayerEngines.create(false) }
        assertFalse(made.exceptionOrNull()?.message == "不该建系统原生内核")
    }
}
