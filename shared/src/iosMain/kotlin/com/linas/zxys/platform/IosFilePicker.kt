package com.linas.zxys.platform

import com.linas.zxys.data.decodeText
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIViewController
import platform.UniformTypeIdentifiers.UTType
import platform.UniformTypeIdentifiers.UTTypeData
import platform.UniformTypeIdentifiers.UTTypeZIP
import platform.darwin.NSObject

/**
 * 0.4.9：iOS 工具箱「安装本机 APK」——「文件」App 选择器（UIDocumentPickerViewController，按副本打开，
 * 类型 = .apk（动态 UTType）/ zip / 任意数据）。选中的文件是拷进本应用沙盒的副本，直接按路径读即可，
 * 不需要安全作用域（asCopy=true 时 startAccessing 是多余的，已清掉）。
 * 本地文件导入音源脚本走同一座桥多选（老版 DocumentPickerBridge 的路子，绝不用 SwiftUI 文件导入器，
 * 自签安装上点文件没反应）。
 */
@OptIn(ExperimentalForeignApi::class)
object IosFilePicker {
    private var delegate: PickerDelegate? = null

    private class PickerDelegate(val done: CompletableDeferred<List<NSURL>?>) : NSObject(), UIDocumentPickerDelegateProtocol {
        override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
            done.complete(didPickDocumentsAtURLs.filterIsInstance<NSURL>())
        }

        override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
            done.complete(null)
        }
    }

    private fun topController(): UIViewController? {
        var vc = UIApplication.sharedApplication.keyWindow?.rootViewController
        while (vc?.presentedViewController != null) vc = vc.presentedViewController
        return vc
    }

    fun install() {
        FilePicker.pickApk = {
            pickDocument(listOfNotNull(UTType.typeWithFilenameExtension("apk"), UTTypeZIP, UTTypeData))
        }
        // 0.4.29：选壁纸（图片或 mp4）推到电视桌面壁纸目录，类型在工具箱里按扩展名+文件头双校验
        FilePicker.pickWallpaperFile = {
            pickDocument(
                listOfNotNull(
                    UTType.typeWithFilenameExtension("jpg"),
                    UTType.typeWithFilenameExtension("jpeg"),
                    UTType.typeWithFilenameExtension("png"),
                    UTType.typeWithFilenameExtension("webp"),
                    UTType.typeWithFilenameExtension("gif"),
                    UTType.typeWithFilenameExtension("mp4"),
                    UTTypeData,
                )
            )
        }
        // 本地文件导入音源脚本：多选 .js / .json，逐个读成文本；取消回 null
        FilePicker.pickScriptFiles = {
            pickScriptFiles()
        }
    }

    private suspend fun presentPicker(types: List<UTType>, multiple: Boolean): List<NSURL>? {
        val done = CompletableDeferred<List<NSURL>?>()
        withContext(Dispatchers.Main) {
            val picker = UIDocumentPickerViewController(forOpeningContentTypes = types, asCopy = true)
            val d = PickerDelegate(done)
            delegate = d
            picker.delegate = d
            picker.allowsMultipleSelection = multiple
            val top = topController()
            if (top == null) done.complete(null) else top.presentViewController(picker, animated = true, completion = null)
        }
        val urls = done.await()
        delegate = null
        return urls
    }

    private suspend fun pickDocument(types: List<UTType>): com.linas.zxys.adb.ApkSource? {
        val url = presentPicker(types, multiple = false)?.firstOrNull() ?: return null
        val path = url.path ?: return null
        return withContext(Dispatchers.Default) {
            com.linas.zxys.adb.TvToolbox.fromFile(path.toPath())
        }
    }

    private suspend fun pickScriptFiles(): List<PickedScriptFile>? {
        val urls = presentPicker(
            listOfNotNull(
                UTType.typeWithFilenameExtension("js"),
                UTType.typeWithFilenameExtension("json"),
                UTTypeData,
            ),
            multiple = true,
        ) ?: return null
        if (urls.isEmpty()) return null
        return withContext(Dispatchers.Default) {
            urls.map { url ->
                val path = url.path.orEmpty()
                val name = path.substringAfterLast('/').ifBlank { "未命名文件" }
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext != "js" && ext != "json") {
                    return@map PickedScriptFile(name, error = "跳过，不是 .js / .json 文件")
                }
                try {
                    val p = path.toPath()
                    val size = FileSystem.SYSTEM.metadata(p).size ?: -1L
                    if (size > 10L * 1024 * 1024) {
                        PickedScriptFile(name, error = "文件太大（超过 10MB），不像音源脚本")
                    } else {
                        val bytes = FileSystem.SYSTEM.read(p) { readByteArray() }
                        PickedScriptFile(name, decodeText(bytes))
                    }
                } catch (e: Throwable) {
                    PickedScriptFile(name, error = "读不出来：${(e.message ?: "").take(60)}")
                }
            }
        }
    }
}
