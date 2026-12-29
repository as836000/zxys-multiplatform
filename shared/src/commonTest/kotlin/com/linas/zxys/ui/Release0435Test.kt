package com.linas.zxys.ui

import com.linas.zxys.platform.AppInfo
import com.linas.zxys.platform.NativePlayers
import com.linas.zxys.platform.PlayerKernel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 0.4.35：只修电视盒子（天猫魔盒）ExoPlayer2 盒子内核起播 VerifyError；盒子内核字节码静态核对见 androidUnitTest Exo2BoxPathTest。 */
class Release0435Test {
    @Test
    fun versionIs0435() {
        assertEquals("0.4.35", AppInfo.VERSION_NAME)
        assertEquals(48, AppInfo.VERSION_CODE)
    }

    /** 盒子内核自检没过 / 运行中撞链接错误时走的 disable：工厂置空、只用备用 libVLC，并留原因。 */
    @Test
    fun disableFallsBackToBackupKernel() {
        val f = NativePlayers.factory
        val p = NativePlayers.preferred
        val r = NativePlayers.unavailableReason
        try {
            NativePlayers.disable("盒子内核 ExoPlayer2 自检未过")
            assertNull(NativePlayers.factory)
            assertEquals(PlayerKernel.Backup, NativePlayers.preferred)
            assertEquals("盒子内核 ExoPlayer2 自检未过", NativePlayers.unavailableReason)
        } finally {
            NativePlayers.factory = f; NativePlayers.preferred = p; NativePlayers.unavailableReason = r
        }
    }
}
