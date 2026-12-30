package com.linas.zxys.music

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.atomicfu.locks.withLock

/**
 * 0.4.37 洛雪 / MusicFree 脚本运行时。
 *
 * 旧版：iOS 用 JavaScriptCore（LXEngine.swift / MFEngine.swift），Windows 用 Jint（LX.cs / MF.cs）。
 * 新版四端一份 Kotlin：引擎用 QuickJS（io.github.dokar3:quickjs-kt，安卓 / Windows / Mac 走 JNI 自带的 .so/.dll/.dylib，iOS 走 cinterop 静态库）。
 * 选它而不是 iOS JSC：Mac 版是 JVM 程序用不了 JSC；一份代码在沙箱 JVM 上就能跑单测，iOS 不用另写一套没法在沙箱编译的桥接。
 *
 * 宿主与脚本只传字符串 / 数字 / 布尔：脚本要回调的（定时器、HTTP 回包、调用结果）都由 JS 侧先登记，宿主事后再 [post] 一段代码去触发——
 * 宿主函数里绝不反过来调 evaluate（会死锁）。
 */
class JsBox(private val tag: String) {
    private val js: QuickJs = QuickJs.create(Dispatchers.Default).apply {
        memoryLimit = 256L * 1024 * 1024
        maxStackSize = 1024L * 1024
    }
    private val mutex = Mutex()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val timers = HashMap<Long, Job>()
    @kotlin.concurrent.Volatile var closed = false
        private set
    var lastError: String = ""
        private set

    init {
        // 定时器：JS 侧登记回调，宿主只负责到点 post 一句 __host_fire(id)
        js.function("__host_timer") { a ->
            val id = num(a, 0).toLong()
            val ms = num(a, 1).toLong().coerceIn(0, 600_000)
            synchronizedTimers { timers.remove(id)?.cancel() }
            val job = scope.launch {
                delay(ms)
                synchronizedTimers { timers.remove(id) }
                post("__host_fire($id)")
            }
            synchronizedTimers { timers[id] = job }
            null
        }
        js.function("__host_timer_clear") { a ->
            val id = num(a, 0).toLong()
            synchronizedTimers { timers.remove(id)?.cancel() }
            null
        }
        js.function("__host_log") { a -> lastError = str(a, 1).take(300).takeIf { str(a, 0) == "error" } ?: lastError; null }
    }

    private val timerLock = kotlinx.atomicfu.locks.reentrantLock()
    private inline fun <T> synchronizedTimers(block: () -> T): T = timerLock.withLock(block)

    fun define(name: String, block: (Array<Any?>) -> Any?) {
        js.function(name) { a -> block(a) }
    }

    /** 跑一段代码；结果转成字符串（undefined / null → null）。 */
    suspend fun evalString(code: String): String? = mutex.withLock {
        if (closed) throw MusicException("脚本已卸载")
        try {
            js.evaluate<String?>("(function(){var __r=(function(){ return ($code); })(); return __r===undefined||__r===null?null:String(__r);})()", "$tag.js")
        } catch (e: Throwable) {
            throw MusicException(jsMessage(e))
        }
    }

    /** 跑语句（不要结果）。 */
    suspend fun exec(code: String, file: String = "$tag.js") {
        mutex.withLock {
            if (closed) throw MusicException("脚本已卸载")
            try {
                js.evaluate<Any?>("$code\n;void 0;", file)
            } catch (e: Throwable) {
                throw MusicException(jsMessage(e))
            }
        }
    }

    /** 异步投递（定时器到点、HTTP 回包）。失败只记最后错误。 */
    fun post(code: String) {
        if (closed) return
        scope.launch {
            try { exec(code) } catch (e: Throwable) { lastError = e.message.orEmpty().take(300) }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        scope.cancel()
        try { js.close() } catch (_: Throwable) { }
    }

    companion object {
        /** JS 字符串字面量（JSON 转义）。 */
        fun lit(s: String?): String = if (s == null) "null" else JsonPrimitive(s).toString()

        fun str(a: Array<Any?>, i: Int): String = a.getOrNull(i)?.let { if (it is Double && it == kotlin.math.floor(it) && kotlin.math.abs(it) < 1e15) it.toLong().toString() else it.toString() } ?: ""
        fun num(a: Array<Any?>, i: Int): Double = when (val v = a.getOrNull(i)) {
            is Number -> v.toDouble()
            is String -> v.toDoubleOrNull() ?: 0.0
            else -> 0.0
        }.let { if (it.isNaN()) 0.0 else it }
        fun bool(a: Array<Any?>, i: Int): Boolean = when (val v = a.getOrNull(i)) {
            is Boolean -> v
            is Number -> v.toDouble() != 0.0
            is String -> v == "true"
            else -> false
        }

        fun jsMessage(e: Throwable): String = (e.message ?: e::class.simpleName ?: "脚本出错").lineSequence().first().take(300)

        /** 定时器 + console 的 JS 侧（两种脚本共用）。setInterval 最多重复 200 次，免得一个忘了清的定时器拖住运行时。 */
        const val PRELUDE = """
(function (g) {
  var T = {}, n = 0;
  function add(fn, ms, rep, args) { var id = ++n; T[id] = { fn: fn, ms: +ms || 0, rep: rep, args: args, left: 200 }; __host_timer(id, +ms || 0); return id; }
  g.setTimeout = function (fn, ms) { return add(fn, ms, false, Array.prototype.slice.call(arguments, 2)); };
  g.setInterval = function (fn, ms) { return add(fn, Math.max(10, +ms || 0), true, Array.prototype.slice.call(arguments, 2)); };
  g.clearTimeout = g.clearInterval = function (id) { if (T[id]) { delete T[id]; __host_timer_clear(id); } };
  g.__host_fire = function (id) {
    var t = T[id]; if (!t) return;
    if (t.rep && --t.left > 0) __host_timer(id, t.ms); else delete T[id];
    try { if (typeof t.fn === 'function') t.fn.apply(null, t.args); } catch (e) { __host_log('error', String(e && e.message || e)); }
  };
  if (typeof g.console === 'undefined') {
    var mk = function (lv) { return function () { var s = []; for (var i = 0; i < arguments.length; i++) { try { s.push(typeof arguments[i] === 'string' ? arguments[i] : JSON.stringify(arguments[i])); } catch (e) { s.push(String(arguments[i])); } } __host_log(lv, s.join(' ')); }; };
    g.console = { log: mk('log'), info: mk('info'), debug: mk('debug'), warn: mk('warn'), error: mk('error') };
  }
})(globalThis);
"""
    }
}

class MusicException(msg: String) : Exception(msg)

/** 本机能不能跑脚本（QuickJS 原生库加载失败就不显示音乐入口——不留假入口）。 */
object MusicJs {
    val available: Boolean by lazy {
        try {
            val q = QuickJs.create(Dispatchers.Default)
            q.close()
            true
        } catch (_: Throwable) {
            false
        }
    }
}
