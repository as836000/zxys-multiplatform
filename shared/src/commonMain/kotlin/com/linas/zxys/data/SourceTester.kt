package com.linas.zxys.data

import com.linas.zxys.platform.SpiderEngine
import com.linas.zxys.platform.createSpiderEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 一键测试源 / 订阅的状态。来源 android data/SourceTester.kt。 */
enum class SourceTestStatus { IDLE, TESTING, OK, FAILED, SKIPPED }

data class SourceTestState(val status: SourceTestStatus, val reason: String = "")

/** 行内显示的状态文案。 */
fun SourceTestState.statusText(): String = when (status) {
    SourceTestStatus.IDLE -> ""
    SourceTestStatus.TESTING -> "测试中…"
    SourceTestStatus.OK -> "✓ 可用"
    SourceTestStatus.FAILED -> "✗ 不可用：$reason"
    SourceTestStatus.SKIPPED -> "无法测试：$reason"
}

/**
 * 一键测试（点播源 + 直播订阅）：多路并行、每源 15 秒硬超时（审查第 3 条：等待与执行分离），随到随回调。
 * 来源 android data/SourceTester.kt；jar/py 走平台 [SpiderEngine]（非安卓直接 SKIPPED「仅安卓可用」）。
 */
class SourceTester(private val spider: SpiderEngine = createSpiderEngine()) {
    companion object {
        private const val TIMEOUT_MS = 15_000L
        private const val MAX_SUB_BYTES = 32 * 1024 * 1024
    }

    private val testScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private suspend fun <T : Any> withHardTimeout(block: suspend () -> T): T? {
        val deferred = testScope.async { block() }
        return try {
            withTimeoutOrNull(TIMEOUT_MS) { deferred.await() } ?: run {
                deferred.cancel()
                null
            }
        } catch (e: CancellationException) {
            deferred.cancel()
            throw e
        }
    }

    suspend fun testVodSource(source: VodSource): SourceTestState = testVodSourceInner(source)

    private suspend fun testVodSourceInner(source: VodSource): SourceTestState { return try {
        when (source.kind) {
            "api" -> {
                val r = withHardTimeout { VodClient.browse(source.api, source.name, "", 1, xml = source.isXmlCms) }
                    ?: return SourceTestState(SourceTestStatus.FAILED, "连接超时")
                r.fold({ SourceTestState(SourceTestStatus.OK) }, { SourceTestState(SourceTestStatus.FAILED, VodClient.describeFailure(it)) })
            }
            "website" -> {
                val r = withHardTimeout { VodClient.fetchTextResult(source.api) }
                    ?: return SourceTestState(SourceTestStatus.FAILED, "连接超时")
                r.fold({ SourceTestState(SourceTestStatus.OK) }, { SourceTestState(SourceTestStatus.FAILED, VodClient.describeFailure(it)) })
            }
            "spider", "jar" -> {
                // 12.51：jar 源没有 spider 地址——直接标不可用。
                if (source.kind == "jar" && source.jarUrl.isBlank()) {
                    return SourceTestState(SourceTestStatus.FAILED, "配置缺 spider 地址（这个源没有 spider 地址，重新导入配置）")
                }
                if (!spider.canRun(source)) return SourceTestState(SourceTestStatus.SKIPPED, spider.unavailableReason)
                // x86 设备没有 jar 的 native 库：先判 ABI，直接跳过不算失败。
                if (source.kind == "jar" && !hasArmAbi()) {
                    return SourceTestState(SourceTestStatus.SKIPPED, "当前设备跑不了 jar 爬虫（需要 ARM 设备）")
                }
                val r = withHardTimeout { spider.home(source) } ?: return SourceTestState(SourceTestStatus.FAILED, "连接超时")
                r.fold(
                    onSuccess = { SourceTestState(SourceTestStatus.OK) },
                    onFailure = { e ->
                        if (e is JarUnavailableException) SourceTestState(SourceTestStatus.SKIPPED, e.message)
                        else SourceTestState(SourceTestStatus.FAILED, VodClient.describeFailure(e))
                    }
                )
            }
            else -> SourceTestState(SourceTestStatus.SKIPPED, "这种源测不了")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SourceTestState(SourceTestStatus.FAILED, VodClient.describeFailure(e))
    } }

    /** 12.5：只拉到文件不算可用，必须解析出 ≥1 个台。 */
    suspend fun testLiveSub(sub: LiveSubscription): SourceTestState {
        val r = withHardTimeout { fetchSubText(sub.url, sub.ua) } ?: return SourceTestState(SourceTestStatus.FAILED, "连接超时")
        return r.fold(
            onSuccess = { text ->
                if (PlaylistParser.parse(text, sub.name).isNotEmpty()) SourceTestState(SourceTestStatus.OK)
                else SourceTestState(SourceTestStatus.FAILED, "拉到了但不是台单（0 个台）")
            },
            onFailure = { SourceTestState(SourceTestStatus.FAILED, VodClient.describeFailure(it)) }
        )
    }

    suspend fun testVodSources(sources: List<VodSource>, onUpdate: (String, SourceTestState) -> Unit) =
        runParallel(sources, { it.id }, ::testVodSource, onUpdate)

    suspend fun testLiveSubs(subs: List<LiveSubscription>, onUpdate: (String, SourceTestState) -> Unit) =
        runParallel(subs, { it.url }, ::testLiveSub, onUpdate)

    private suspend fun <T> runParallel(
        items: List<T>,
        keyOf: (T) -> String,
        testOne: suspend (T) -> SourceTestState,
        onUpdate: (String, SourceTestState) -> Unit
    ) = coroutineScope {
        items.map { item ->
            async {
                val state = withContext(ioDispatcher) { testOne(item) }
                onUpdate(keyOf(item), state)
            }
        }.awaitAll()
        Unit
    }

    /** 直播订阅单条 GET（订阅自带 ua；没填用默认 UA）。 */
    private suspend fun fetchSubText(url: String, ua: String): Result<String> =
        Http.fetchBytesResult(url, ua, MAX_SUB_BYTES, TIMEOUT_MS).mapCatching { bytes ->
            val text = decodeText(bytes)
            if (text.isBlank()) throw FetchException(FetchError.Empty)
            text
        }
}
