package com.linas.zxys.cast

/** iOS：发组播要 com.apple.developer.networking.multicast 权限（侧载包拿不到），DLNA 发现不做。 */
actual suspend fun ssdpSearch(timeoutMs: Long): List<String> = emptyList()
