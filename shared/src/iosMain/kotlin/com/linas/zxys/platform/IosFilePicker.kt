package com.linas.zxys.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
 * 类型 = .apk（动态 UTType）/ zip / 任意数据）。选中的文件用安全作用域读，交给 TvToolbox.fromFile（zip 里解出 apk）。
 */
@OptIn(ExperimentalForeignApi::class)
object IosFilePicker {
    private var delegate: PickerDelegate? = null

    private class PickerDelegate(val done: CompletableDeferred<NSURL?>) : NSObject(), UIDocumentPickerDelegateProtocol {
        override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
            done.complete(didPickDocumentsAtURLs.firstOrNull() as? NSURL)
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
        FilePicker.pickApk = pick@{
            val done = CompletableDeferred<NSURL?>()
            withContext(Dispatchers.Main) {
                val types = listOfNotNull(UTType.typeWithFilenameExtension("apk"), UTTypeZIP, UTTypeData)
                val picker = UIDocumentPickerViewController(forOpeningContentTypes = types, asCopy = true)
                val d = PickerDelegate(done)
                delegate = d
                picker.delegate = d
                picker.allowsMultipleSelection = false
                val top = topController()
                if (top == null) done.complete(null) else top.presentViewController(picker, animated = true, completion = null)
            }
            val url = done.await()
            delegate = null
            if (url == null) return@pick null
            val path = url.path ?: return@pick null
            withContext(Dispatchers.Default) {
                url.startAccessingSecurityScopedResource()
                try {
                    com.linas.zxys.adb.TvToolbox.fromFile(path.toPath())
                } catch (e: Throwable) {
                    url.stopAccessingSecurityScopedResource()
                    throw e
                }
            }
        }
    }
}
