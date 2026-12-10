package com.linas.zxys.desktop

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.linas.zxys.AppRoot
import com.linas.zxys.data.ImportStore
import com.linas.zxys.data.Stores
import com.linas.zxys.ui.AppModel
import com.linas.zxys.ui.HomeTab
import com.linas.zxys.ui.kit.Toaster
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.nio.file.Files

/**
 * 0.2.1 热修复现：headless 跑「导入配置 → 影视页 → 直播页（真拉订阅）」，任何异常打印堆栈。
 * gradle :desktopApp:repro -PreproCfg=<配置 json 文件> -PreproOut=<截图目录>
 */
fun main(args: Array<String>) {
    val cfg = File(args[0]).readText()
    val out = File(args.getOrElse(1) { "repro" }).apply { mkdirs() }
    System.setProperty("user.home", Files.createTempDirectory("zxrepro").toString())
    val stores = Stores()
    val r = runBlocking { ImportStore.importSourceText(stores, cfg) }
    println("import: ${r.message}")
    println("sources=${stores.loadVodSources().size} subs=${stores.loadLiveSubs().size}")
    val errors = ArrayList<Throwable>()
    val handler = CoroutineExceptionHandler { _, e -> errors += e; println("COROUTINE CRASH: $e"); e.printStackTrace() }
    val only = System.getProperty("repro.tabs")?.split(',')?.map { HomeTab.valueOf(it) }
    for ((tv, w, h) in listOf(Triple(true, 1920, 1080), Triple(false, 400, 860))) {
        for (tab in only ?: listOf(HomeTab.Home, HomeTab.Vod, HomeTab.Live, HomeTab.Fav, HomeTab.Mine)) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
            val app = AppModel(isTv = tv, scope = scope, toaster = Toaster(scope))
            app.tab = tab
            val scene = ImageComposeScene(w, h, Density(1f)) { AppRoot(app) }
            var t = 0L
            try {
                var n = 0
                while (n < 40 || (tab == HomeTab.Live && n < 900 && (app.liveState().loading || app.liveState().all.isEmpty() && n < 300))) {
                    n++
                    Snapshot.sendApplyNotifications()
                    scene.render(t)
                    t += 100_000_000L
                    Thread.sleep(100)
                }
                Snapshot.sendApplyNotifications()
                val img = scene.render(t + 1_000_000_000L)
                File(out, "${if (tv) "tv" else "w$w"}_${tab.name}.png").writeBytes(img.encodeToData(EncodedImageFormat.PNG)!!.bytes)
                println("OK tv=$tab $w x $h  live=${if (tab == HomeTab.Live) app.liveState().all.size.toString() + " 台, err=" + app.liveState().error else "-"}  vodErr=${app.vod.error}")
            } catch (e: Throwable) {
                errors += e
                println("RENDER CRASH tv=$tv tab=$tab: $e")
                e.printStackTrace()
            } finally {
                scene.close()
            }
        }
    }
    println(if (errors.isEmpty()) "REPRO: no crash" else "REPRO: ${errors.size} crash(es)")
    kotlin.system.exitProcess(0)
}
