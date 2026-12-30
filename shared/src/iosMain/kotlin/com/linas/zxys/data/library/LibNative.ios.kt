package com.linas.zxys.data.library

/**
 * 0.4.34：iOS 没有 JVM 的 smbj / 本地代理，SMB、FTP 这版不显示（＋ 菜单只列 WebDAV、Emby、Jellyfin）。
 */
actual object LibNative {
    actual val supportsSmb: Boolean = false
    actual val supportsFtp: Boolean = false
    actual fun list(s: LibServer, loc: String): List<LibEntry> = throw LibException("iOS 版暂不支持 ${s.kind.label}")
    actual fun streamUrl(s: LibServer, loc: String): String? = null
}

/** iOS：空 = 不设 UA，NSURLSession 用系统默认（旧 iOS URLSession.shared 同款，CFNetwork/Darwin）。 */
actual fun libClientUa(): String = ""
