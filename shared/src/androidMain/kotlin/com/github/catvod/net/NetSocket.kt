package com.github.catvod.net

/**
 * 12.9：宿主提供的 TVBox jar 爬虫 WebSocket 层。
 * jar（DexClassLoader 加载）链接时需要这个类存在，包名类名必须一字不差。
 * 形状按 Dex 的 method/field 表：send(ByteArray) -> Boolean；
 * 内嵌 Listener 接口（accept(NetSocket, Event)）与 Event 类（type/error/binary 三个字段）。
 * Dex 里没有任何地方构造 NetSocket（method 表里没有 <init>），
 * 它只作为 Listener 回调的参数出现、再调 send——所以这里是最小占位实现：
 * send 恒返回 false（没有真实连接可发）。Event 的字段用 @JvmField，
 * jar 的代码是按 JVM 字段直接读的（getfield），不用 getter。
 */
class NetSocket {
    fun interface Listener {
        fun accept(socket: NetSocket, event: Event)
    }

    class Event {
        @JvmField var type: String = ""
        @JvmField var error: String = ""
        @JvmField var binary: Boolean = false
    }

    fun send(data: ByteArray): Boolean = false
}
