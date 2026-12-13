package com.linas.zxys.engine

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PriorityTaskManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.PriorityDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.linas.zxys.data.CacheKeys
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/**
 * 0.4.11 段落磁盘缓存（安卓，Media3 SimpleCache + LRU）。
 * - 只缓存点播的 http(s) 分片 / 文件（[CacheKeys.cacheable]）：m3u8 列表、去广告写的本地列表（file://）、直播一律直连不进缓存，
 *   所以去广告、请求头（OkHttp 数据源照旧带全部头）都不受影响；键 = [CacheKeys.of]（完整地址 + Cookie/Authorization 短哈希）。
 * - 上限 = 可用空间 10%，夹在 64MB–1GB（低内存盒子 256MB）；可用空间不到 500MB 不开（直连，跟 0.4.10 一样）。
 * - 写盘在 ExoPlayer 的加载线程（不是播放 / 渲染线程）；缓存出错自动绕过（FLAG_IGNORE_CACHE_ON_ERROR）。
 * - 预缓存 / 下集预载用 [prefetchSource]：上游套 PriorityDataSource（优先级低于播放），播放器在加载时预取自动让路
 *  （ExoPlayer 挂同一个 [priority]），只在播放器缓冲攒满、停下加载的空档里跑——不抢播放带宽（丝滑优先）。
 */
@OptIn(UnstableApi::class)
object MediaCache {
    val priority = PriorityTaskManager()

    @Volatile private var cache: SimpleCache? = null
    @Volatile private var tried = false
    @Volatile var capBytes: Long = 0L
        private set

    /** 单线程、低优先级的预取执行器（预缓存 + 下集预载共用，同一时间只下一个分片）。 */
    val prefetchExecutor = Executors.newSingleThreadExecutor(ThreadFactory { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "zxys-prefetch").apply { isDaemon = true }
    })

    val lowRam: Boolean by lazy {
        try { (ZxysAndroid.appContext.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice } catch (_: Throwable) { false }
    }

    @Synchronized
    fun get(): SimpleCache? {
        if (tried) return cache
        tried = true
        cache = try {
            val ctx = ZxysAndroid.appContext
            val dir = File(ctx.cacheDir, "zxys-seg")
            dir.mkdirs()
            val free = try { ctx.cacheDir.usableSpace } catch (_: Throwable) { -1L }
            // 已有的缓存也算进可用空间（不然缓存自己占满后下次启动算出来的上限越来越小）
            val have = try { dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } } catch (_: Throwable) { 0L }
            val cap = CacheKeys.capBytes(if (free < 0) free else free + have, lowRam)
            capBytes = cap
            if (cap <= 0L) null else SimpleCache(dir, LeastRecentlyUsedCacheEvictor(cap), StandaloneDatabaseProvider(ctx))
        } catch (t: Throwable) {
            com.linas.zxys.data.CrashLog.trail("段落缓存没开：" + (t.message ?: t.javaClass.simpleName))
            null
        }
        return cache
    }

    fun keyFactory(headers: Map<String, String>): CacheKeyFactory = CacheKeyFactory { spec ->
        spec.key ?: CacheKeys.of(spec.uri.toString(), headers)
    }

    /**
     * 播放用的数据源：可缓存的（点播分片 / 文件）走 CacheDataSource，其余（列表、本地文件、直播）直连。
     */
    fun playbackFactory(ctx: Context, http: DataSource.Factory, headers: Map<String, String>, live: Boolean): DataSource.Factory {
        val direct = DefaultDataSource.Factory(ctx, http)
        val c = if (live) null else get()
        if (c == null) return direct
        val cached = CacheDataSource.Factory()
            .setCache(c)
            .setCacheKeyFactory(keyFactory(headers))
            .setUpstreamDataSourceFactory(http)
            .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(c).setBufferSize(128 * 1024))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        return DataSource.Factory { RoutingDataSource(direct.createDataSource(), { cached.createDataSource() }, live) }
    }

    /** 预取用的 CacheDataSource：上游优先级 = 下载（低于播放）。 */
    fun prefetchSource(http: DataSource.Factory, headers: Map<String, String>): CacheDataSource? {
        val c = get() ?: return null
        return CacheDataSource.Factory()
            .setCache(c)
            .setCacheKeyFactory(keyFactory(headers))
            .setUpstreamDataSourceFactory(http)
            .setUpstreamPriorityTaskManager(priority)
            .setUpstreamPriority(C.PRIORITY_DOWNLOAD)
            .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(c).setBufferSize(128 * 1024))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .createDataSource()
    }

    /** 已完整缓存。 */
    fun isCached(headers: Map<String, String>, url: String, pos: Long = 0, len: Long = C.LENGTH_UNSET.toLong()): Boolean {
        val c = get() ?: return false
        val key = CacheKeys.of(url, headers)
        return try {
            if (len > 0) c.isCached(key, pos, len) else {
                val total = androidx.media3.datasource.cache.ContentMetadata.getContentLength(c.getContentMetadata(key))
                total > 0 && c.isCached(key, 0, total)
            }
        } catch (_: Throwable) { false }
    }

    /**
     * 把一个分片 / 文件开头写进缓存（阻塞，在 [prefetchExecutor] 里调）。播放器在加载时上游抛 PriorityTooLowException → 等一会儿再试，
     * [shouldStop] 返回 true 就放弃。返回写进去的字节数（-1 = 失败 / 放弃）。
     */
    fun cacheBlocking(http: DataSource.Factory, headers: Map<String, String>, url: String, pos: Long, len: Long, shouldStop: () -> Boolean): Long {
        val src = prefetchSource(http, headers) ?: return -1
        val spec = DataSpec.Builder().setUri(Uri.parse(url)).setPosition(pos).setLength(len).build()
        var tries = 0
        while (!shouldStop()) {
            val w = CacheWriter(src, spec, ByteArray(128 * 1024), null)
            try {
                w.cache()
                return 1
            } catch (e: PriorityTaskManager.PriorityTooLowException) {
                // 播放器正在加载：让路，1.5 秒后再看
                try { Thread.sleep(1500) } catch (_: InterruptedException) { return -1 }
            } catch (e: InterruptedException) {
                return -1
            } catch (t: Throwable) {
                if (hasCause<PriorityTaskManager.PriorityTooLowException>(t)) {
                    try { Thread.sleep(1500) } catch (_: InterruptedException) { return -1 }
                } else if (++tries >= 2) return -1
            }
        }
        return -1
    }

    private inline fun <reified T : Throwable> hasCause(e: Throwable): Boolean {
        var c: Throwable? = e
        var n = 0
        while (c != null && n < 8) { if (c is T) return true; c = c.cause; n++ }
        return false
    }

    fun usedBytes(): Long = try { get()?.cacheSpace ?: 0L } catch (_: Throwable) { 0L }

    fun clear(): Long {
        val c = get() ?: return 0L
        val before = usedBytes()
        try { c.keys.toList().forEach { k -> try { c.removeResource(k) } catch (_: Throwable) { } } } catch (_: Throwable) { }
        return before - usedBytes()
    }
}

/**
 * 按地址分流：可缓存的（点播 http 分片 / 文件）走缓存数据源，其余直连。在 open() 时决定，之后读 / 关闭都转给选中的那个。
 */
@OptIn(UnstableApi::class)
internal class RoutingDataSource(
    private val direct: DataSource,
    private val cachedFactory: () -> DataSource,
    private val live: Boolean,
) : DataSource {
    private var cached: DataSource? = null
    private var active: DataSource? = null
    private val listeners = mutableListOf<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        direct.addTransferListener(transferListener)
        cached?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val useCache = CacheKeys.cacheable(dataSpec.uri.toString(), live)
        val ds = if (useCache) (cached ?: cachedFactory().also { c -> cached = c; listeners.forEach { c.addTransferListener(it) } }) else direct
        active = ds
        return ds.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
    override fun getUri(): Uri? = active?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()
    override fun close() {
        val a = active
        active = null
        a?.close()
    }
}
