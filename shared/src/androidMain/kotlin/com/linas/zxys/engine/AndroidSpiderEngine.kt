package com.linas.zxys.engine

import com.linas.zxys.data.FetchError
import com.linas.zxys.data.FetchException
import com.linas.zxys.data.SpiderEngineApi
import com.linas.zxys.data.VodDetail
import com.linas.zxys.data.VodItem
import com.linas.zxys.data.VodSource
import com.linas.zxys.platform.SpiderEngine

/**
 * 安卓平台的 SpiderEngine：按源 kind 分发——jar → [JarEngine]（DexClassLoader + Guard .so），
 * spider(.py) → [ZxysAndroid.pyEngine]（androidApp 里的 Chaquopy PyEngine）。
 * 来源 VodScreens.kt engineFor()。
 */
object AndroidSpiderEngine : SpiderEngine {
    override val supportsJar: Boolean = true
    override val supportsPy: Boolean get() = ZxysAndroid.pyEngine != null
    override val unavailableReason: String = "py 引擎未接入"

    override fun canRun(source: VodSource): Boolean = when (source.kind) {
        "jar" -> true
        "spider" -> ZxysAndroid.pyEngine != null
        else -> false
    }

    private fun engineOf(source: VodSource): SpiderEngineApi? = when (source.kind) {
        "jar" -> JarEngine
        "spider" -> ZxysAndroid.pyEngine
        else -> null
    }

    private fun <T> none(source: VodSource): Result<T> =
        Result.failure(FetchException(FetchError.Unsupported, if (source.kind == "spider") unavailableReason else "这个源不是爬虫源"))

    override suspend fun home(source: VodSource): Result<List<Pair<String, String>>> =
        engineOf(source)?.home(source) ?: none(source)

    override suspend fun browse(source: VodSource, tid: String, pg: Int): Result<Pair<List<VodItem>, Int>> =
        engineOf(source)?.browse(source, tid, pg) ?: none(source)

    override suspend fun search(source: VodSource, wd: String): Result<List<VodItem>> =
        engineOf(source)?.search(source, wd) ?: none(source)

    override suspend fun detail(source: VodSource, vodId: String): Result<VodDetail> =
        engineOf(source)?.detail(source, vodId) ?: none(source)

    override suspend fun resolvePlay(source: VodSource, flag: String, playId: String): Result<Pair<String, Map<String, String>>> =
        engineOf(source)?.resolvePlay(source, flag, playId) ?: none(source)
}
