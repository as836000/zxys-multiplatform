package com.linas.zxys.desktop

import com.linas.zxys.engine.VlcjPlayerEngine
import com.linas.zxys.engine.VlcjProfile
import com.linas.zxys.engine.VlcjRuntime
import com.linas.zxys.platform.PlayRequest
import com.linas.zxys.platform.PlayerEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.system.exitProcess

/**
 * 3期 headless 冒烟：gradle :desktopApp:smoke -PsmokeUrl=… [-PsmokeLive=true]
 * 用 VlcjPlayerEngine（含去广告、看门狗）打开一个流，等首帧 + 进度前进，打印结果；退出码 0 = 通过，2 = 没有 libvlc（跳过），1 = 失败。
 */
fun main(args: Array<String>) {
    val url = args.getOrNull(0) ?: "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
    val live = args.getOrNull(1) == "true"
    // 第三个参数 headers=true：带 Cookie/Origin（VLC 塞不进去的头）→ 走本地代理 HeaderProxy
    val withHeaders = args.getOrNull(2) == "true"
    if (!VlcjRuntime.discover()) {
        println("SMOKE SKIP: ${VlcjRuntime.lastError}")
        exitProcess(2)
    }
    println("libvlc ${VlcjRuntime.version()} @ ${VlcjRuntime.foundDir}")
    val code = runBlocking {
        withContext(Dispatchers.Main) {
            val eng = VlcjPlayerEngine(if (live) VlcjProfile.LIVE else VlcjProfile.VOD)
            val events = ArrayList<String>()
            val job = launch { eng.events.collect { e -> events += when (e) { is PlayerEvent.Error -> "Error(${e.detail})"; is PlayerEvent.Guard -> "Guard(${e.action})"; else -> e.toString() } } }
            val hdr = if (withHeaders) mapOf("Cookie" to "zxys=smoke", "Origin" to "https://example.com", "Referer" to "https://example.com/") else emptyMap()
            eng.play(PlayRequest(url = url, headers = hdr, vod = !live, adFilter = !live, startMs = if (live) 0 else 60_000))
            var firstPos = -1L
            var ok = false
            for (i in 0 until 60) {
                delay(500)
                val f = eng.frames.frameCount
                val img = eng.frames.image
                if (i % 4 == 0) println("t=${i / 2}s state=${eng.state.value} pos=${eng.positionMs} dur=${eng.durationMs} frames=$f img=${img?.width}x${img?.height} buffering=${eng.isBuffering}")
                if (firstPos < 0 && eng.positionMs > 0) { firstPos = eng.positionMs; println("first pos=$firstPos (start 60000 requested) url=${eng.currentPlayUrl()}") }
                if (f > 20 && img != null && eng.positionMs > 0) { ok = true; break }
            }
            if (ok) {
                // 0.4.5：出画面后再看 8 秒：引擎的 isBuffering 是否一直挂着（播放页转圈的来源之一）、画面比例
                var bufTicks = 0
                for (k in 0 until 16) {
                    delay(500)
                    if (eng.isBuffering) bufTicks++
                    if (k % 4 == 0) println("after-first-frame t=${k / 2}s pos=${eng.positionMs} frames=${eng.frames.frameCount} isBuffering=${eng.isBuffering} looksStalled=${eng.looksStalled()} img=${eng.frames.image?.width}x${eng.frames.image?.height} sar=${eng.frames.sampleAspect} aspect=${eng.frames.displayAspect} visible=${eng.frames.visibleW}x${eng.frames.visibleH}")
                }
                println("BUFFERING_AFTER_PLAY $bufTicks/16")
                // 控制：暂停/继续/拖动/倍速
                eng.togglePause(); delay(600); val p1 = eng.positionMs; delay(800); val p2 = eng.positionMs
                println("pause: userPaused=${eng.userPaused} pos $p1 -> $p2")
                eng.togglePause(); eng.setSpeed(1.5f); eng.seekTo(if (live) 0 else 30_000); delay(2500)
                println("after seek/speed: pos=${eng.positionMs} frames=${eng.frames.frameCount} aspect=${eng.frames.displayAspect}")
            }
            println("events: $events")
            eng.release()
            job.cancel()
            if (ok) 0 else 1
        }
    }
    println(if (code == 0) "SMOKE OK" else "SMOKE FAIL")
    Thread.sleep(500)
    exitProcess(code)
}
