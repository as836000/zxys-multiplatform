package com.linas.zxys.engine

/** jvmShared 代码的日志（桌面打到 stderr；不写完整播放地址）。 */
internal fun jvmLog(tag: String, msg: String) {
    System.err.println("[$tag] $msg")
}
