package com.linas.zxys.engine

/** jvmShared 代码的日志（安卓走 logcat）。 */
internal fun jvmLog(tag: String, msg: String) {
    android.util.Log.i(tag, msg)
}
