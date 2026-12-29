package com.linas.zxys.ui

import com.linas.zxys.data.LIBRARY_KIND
import com.linas.zxys.data.VodSource
import com.linas.zxys.data.library.LibKind
import com.linas.zxys.data.library.LibNative
import com.linas.zxys.data.library.LibServer
import com.linas.zxys.data.library.Library
import com.linas.zxys.platform.AppInfo
import com.linas.zxys.ui.library.sizeLabel
import com.linas.zxys.ui.library.validate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 0.4.34：导航「收藏」入口换「资源库」；资源库第一步（WebDAV/SMB/FTP/Emby/Jellyfin）。 */
class Release0434Test {
    @Test
    fun versionIs0434() {
        assertEquals("0.4.34", AppInfo.VERSION_NAME)
        assertEquals(47, AppInfo.VERSION_CODE)
    }

    @Test
    fun libraryTabExistsAndFavoritesKept() {
        assertEquals("资源库", HomeTab.Library.label)
        // 收藏页与数据保留（只是不再作为导航入口）
        assertEquals("收藏", HomeTab.Fav.label)
    }

    @Test
    fun plusMenuOnlyFirstStepKinds() {
        val kinds = Library.supportedKinds()
        assertTrue(LibKind.WebDav in kinds && LibKind.Emby in kinds && LibKind.Jellyfin in kinds)
        assertEquals(LibNative.supportsSmb, LibKind.Smb in kinds)
        assertEquals(LibNative.supportsFtp, LibKind.Ftp in kinds)
        // 第一步只有这 5 种（Plex、网盘等不做假入口）
        assertEquals(setOf("webdav", "smb", "ftp", "emby", "jellyfin"), LibKind.entries.map { it.id }.toSet())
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
