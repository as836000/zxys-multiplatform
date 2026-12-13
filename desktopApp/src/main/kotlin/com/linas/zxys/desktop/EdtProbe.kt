package com.linas.zxys.desktop

import java.awt.EventQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 0.4.9 CI 帧时 / 卡顿冒烟用（只在冒烟时启动）：
 *  - 界面线程（EDT）响应延迟：每 5ms 投一个空任务，量它多久后才被执行（= 界面线程被占住的时间）；
 *  - 界面线程采样：每 10ms 抓一次 EDT 的调用栈，统计最常见的栈顶（看是在画画、在读文件、还是在解析配置）；
 *  - 进程 CPU：ProcessHandle 的累计 CPU 时间差 / 墙钟 = 占了几个核。
 */
internal class EdtProbe(private val tag: String) {
    private val running = AtomicBoolean(true)
    private val lags = ArrayList<Double>()
    private val tops = HashMap<String, Int>()
    private var samples = 0
    private val t0 = System.nanoTime()
    private val cpu0 = cpuNanos()

    init {
        thread(isDaemon = true, name = "edt-lag-$tag") {
            while (running.get()) {
                val sent = System.nanoTime()
                val done = java.util.concurrent.CountDownLatch(1)
                EventQueue.invokeLater { synchronized(lags) { lags += (System.nanoTime() - sent) / 1e6 }; done.countDown() }
                done.await(5, java.util.concurrent.TimeUnit.SECONDS)
                Thread.sleep(5)
            }
        }
        thread(isDaemon = true, name = "edt-sample-$tag") {
            while (running.get()) {
                val edt = Thread.getAllStackTraces().entries.firstOrNull { it.key.name.startsWith("AWT-EventQueue") }
                if (edt != null) {
                    val st = edt.value
                    val key = describe(st)
                    synchronized(tops) { tops[key] = (tops[key] ?: 0) + 1; samples++ }
                }
                Thread.sleep(10)
            }
        }
    }

    /** 栈顶：跳过 JDK / 协程调度框架，取前 3 个有意义的帧。空闲（等事件）单独归一类。 */
    private fun describe(st: Array<StackTraceElement>): String {
        if (st.isEmpty()) return "(空)"
        val top = st[0]
        if (top.className.startsWith("jdk.internal.misc.Unsafe") || (top.methodName == "park") ||
            st.take(6).any { it.className.contains("EventQueue") && it.methodName == "getNextEvent" }) return "(空闲·等事件)"
        val useful = st.filter { e ->
            val c = e.className
            !(c.startsWith("java.lang.Thread") || c.startsWith("kotlin.coroutines") || c.startsWith("kotlinx.coroutines.DispatchedTask"))
        }.take(3)
        return useful.joinToString(" < ") { it.className.substringAfterLast('.') + "." + it.methodName }
    }

    fun finish(log: (String) -> Unit, label: String = tag) {
        running.set(false)
        val wall = (System.nanoTime() - t0) / 1e9
        val cores = (cpuNanos() - cpu0) / 1e9 / wall.coerceAtLeast(0.001)
        val l = synchronized(lags) { lags.sorted() }
        val busy = synchronized(tops) { samples - (tops["(空闲·等事件)"] ?: 0) }
        val n = synchronized(tops) { samples }
        fun q(p: Double) = if (l.isEmpty()) 0.0 else l[((l.size - 1) * p).toInt()]
        log(String.format(
            "EDT_PROBE[%s] wall=%.1fs cpu=%.2fcores edtLag p50=%.1fms p95=%.1fms max=%.1fms over50ms=%d over200ms=%d edtBusy=%d%%",
            label, wall, cores, q(0.5), q(0.95), l.lastOrNull() ?: 0.0, l.count { it > 50 }, l.count { it > 200 }, if (n > 0) busy * 100 / n else 0
        ))
        synchronized(tops) {
            tops.entries.sortedByDescending { it.value }.take(6).forEach { (k, v) ->
                log(String.format("EDT_TOP[%s] %d%% %s", label, if (n > 0) v * 100 / n else 0, k))
            }
        }
    }

    companion object {
        fun cpuNanos(): Long = ProcessHandle.current().info().totalCpuDuration().map { it.toNanos() }.orElse(0L)
    }
}
