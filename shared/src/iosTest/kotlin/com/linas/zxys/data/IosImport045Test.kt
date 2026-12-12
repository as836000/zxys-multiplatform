package com.linas.zxys.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test

/**
 * 0.4.5：iOS 模拟器（K/N + Ktor Darwin）真网络导入冒烟——用户的 m3u 台单（不带后缀、text/plain）和一个采集接口，
 * 带 / 不带结尾 /、不写 http://。只打印结果（IOS045 …），不判失败：GitHub 的美国机房连国内 IP 可能不通。
 */
class IosImport045Test {
    @Test
    fun importLivePlaylistAndCmsOnDarwin() = runTest {
        withContext(Dispatchers.Default) {
            PlatformProfile.flavor = Flavor.Apple
            for (input in listOf("http://8.137.121.66:20241/", "http://8.137.121.66:20241", "8.137.121.66:20241", "https://cj.lziapi.com/api.php/provide/vod", "cj.lziapi.com")) {
                val st = Stores(("/t/" + randomId()).toPath(), FakeFileSystem())
                val r = try { ImportStore.importSourceText(st, input) } catch (e: Throwable) { ImportOutcome.Fail("异常 " + e) }
                println("IOS045 「$input」→ ${r::class.simpleName} ${r.message} | 直播订阅 ${st.loadLiveSubs().map { it.url }} 点播源 ${st.loadVodSources().map { it.api }}")
                val sub = st.loadLiveSubs().firstOrNull()
                if (sub != null) {
                    val lr = LiveRepository(st).loadAll()
                    println("IOS045 台单 ${lr.channels.size} 个台，前三：${lr.channels.take(3).map { it.name + " " + it.url }} 失败：${lr.failed}")
                }
            }
        }
    }
}
