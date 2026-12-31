package com.linas.zxys.ui

import com.linas.zxys.data.LIBRARY_KIND
import com.linas.zxys.data.VodSource
import com.linas.zxys.data.library.LibKind
import com.linas.zxys.data.library.LibNative
import com.linas.zxys.data.library.LibServer
import com.linas.zxys.data.library.Library
import com.linas.zxys.ui.library.sizeLabel
import com.linas.zxys.ui.library.validate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 0.4.34：导航「收藏」入口换「资源库」；资源库第一步（WebDAV/SMB/FTP/Emby/Jellyfin）。 */
class Release0434Test {
    @Test
    fun libraryTabExistsAndFavoritesGone() {
        assertEquals("资源库", HomeTab.Library.label)
        // 2026-12-31 Lin 令收藏全删：导航里不再有收藏入口
        assertTrue(HomeTab.entries.none { it.label == "收藏" })
    }

    @Test
    fun plusMenuOnlyFirstStepKinds() {
        val kinds = Library.supportedKinds()
        assertTrue(LibKind.WebDav in kinds && LibKind.Emby in kinds && LibKind.Jellyfin in kinds)
        assertEquals(LibNative.supportsSmb, LibKind.Smb in kinds)
        assertEquals(LibNative.supportsFtp, LibKind.Ftp in kinds)
        // 0.4.37 起另有 Plex / 123云盘 / PikPak（见 Release0437Test）；旧版没实现的飞牛 / 115 / 光鸭 / 百度不做假入口
        assertFalse(LibKind.entries.any { it.id in setOf("feiniu", "pan115", "guangya", "baidu") })
    }

    @Test
    fun libraryVirtualSourceSkipsResolve() {
        val s = VodSource(id = "lib:x", name = "NAS", api = "lib:x", kind = LIBRARY_KIND)
        assertTrue(s.isLibraryKind)
        assertFalse(s.isEngineKind)
    }

    @Test
    fun formValidation() {
        fun srv(k: LibKind, host: String = "nas", path: String = "", user: String = "") =
            LibServer("1", k, "", host, path = path, user = user)
        assertEquals("请填地址", validate(srv(LibKind.WebDav, host = "")))
        assertTrue(validate(srv(LibKind.Smb)).contains("共享名"))
        assertEquals("", validate(srv(LibKind.Smb, path = "movies")))
        assertTrue(validate(srv(LibKind.Emby)).contains("用户名"))
        assertEquals("", validate(srv(LibKind.Jellyfin, user = "me")))
        assertEquals("", validate(srv(LibKind.Ftp)))
    }

    @Test
    fun sizeLabels() {
        assertEquals("512 B", sizeLabel(512))
        assertEquals("1.5 KB", sizeLabel(1536))
        assertEquals("2.0 MB", sizeLabel(2L * 1024 * 1024))
        assertEquals("4.37 GB", sizeLabel((4.37 * 1024 * 1024 * 1024).toLong() + 1))
    }
}
