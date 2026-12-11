package com.linas.zxys.data

import io.ktor.client.HttpClient
import okio.FileSystem
import okio.Path

/*
 * 数据层需要的少量平台能力（expect）。
 * 安卓/桌面的 actual 在 src/jvmShared（两边共用一份 JVM 代码）+ 各自的 Platform 文件；iOS 在 iosMain。
 */

/** 本机文件系统（okio FileSystem.SYSTEM）。 */
expect fun platformFileSystem(): FileSystem

/** 持久数据目录（安卓 filesDir，与旧版 Stores 同一处）。 */
expect fun platformFilesDir(): Path

/** 缓存目录（安卓 cacheDir；AdFilter 的 adfree_*.m3u8 写这里）。 */
expect fun platformCacheDir(): Path

/** 按字符集名解码；平台不支持该字符集时返回 null（iOS 目前只认 UTF-8 / ISO-8859-1）。 */
expect fun decodeWithCharset(bytes: ByteArray, charset: String): String?

/** 单个字符的 GBK 编码（拼音首字母用）；平台不支持 GBK 返回 null（iOS 降级：汉字取不到首字母）。 */
expect fun gbkBytesOf(ch: Char): ByteArray?

/**
 * 平台网络异常 → 一句话原因（证书 / 超时 / 找不到地址）；不认识返回 null，由调用方给“类名：message”。
 * 来源 VodClient.mapNetworkError / certCauseSuffix。
 */
expect fun describePlatformNetworkError(e: Throwable): String?

/** 平台 Ktor 引擎（安卓/桌面 OkHttp，安卓接 TlsTrust；iOS Darwin）。公共插件在 [Http] 里装。 */
expect fun createPlatformHttpClient(): HttpClient

/** 当前设备有没有 ARM ABI（jar/Guard 只有 ARM .so）；非安卓一律 false。来源 SourceTester.hasArmAbi。 */
expect fun hasArmAbi(): Boolean

/** IO 调度器（JVM / iOS 都是 Dispatchers.IO；commonMain 里不直接引用以免元数据编译不认）。 */
expect val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher

/** 服务器没标 Content-Encoding 却直接给 gzip（EPG / 台单常见）：按魔数 1f8b 自己解；不是 gzip 原样返回。iOS 原样返回（旧 iOS 也不解）。 */
expect fun maybeGunzip(bytes: ByteArray): ByteArray
