@file:OptIn(ExperimentalForeignApi::class)

package com.kmp.filetransfer

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.*
import platform.UIKit.*
import platform.UniformTypeIdentifiers.UTTypeItem
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume

/**
 * iOS 系统文档选择器桥接（对齐 Android 的 SAF 文档选择器）：
 * 通过 UIDocumentPickerViewController 让用户明确挑选要发送的文件，
 * 取消或未找到宿主视图控制器时返回空列表，不会自动读取应用 Documents 目录。
 */
internal object IosDocumentPicker {
    private var pending: CancellableContinuation<List<NSURL>>? = null
    private var delegate: DocumentPickerDelegate? = null

    suspend fun pick(): List<NSURL> = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine<List<NSURL>> { cont ->
            val presenter = topViewController()
            if (presenter == null) {
                cont.resume(emptyList())
                return@suspendCancellableCoroutine
            }
            pending?.let { previous ->
                if (previous.isActive) previous.resume(emptyList())
            }
            pending = cont

            val picker = UIDocumentPickerViewController(
                forOpeningContentTypes = listOf(UTTypeItem),
                asCopy = true,
            )
            picker.allowsMultipleSelection = true

            val pickerDelegate = DocumentPickerDelegate { urls ->
                if (pending === cont) pending = null
                delegate = null
                if (cont.isActive) cont.resume(urls)
            }
            delegate = pickerDelegate
            picker.delegate = pickerDelegate

            cont.invokeOnCancellation {
                if (pending === cont) {
                    pending = null
                    delegate = null
                    dispatch_async(dispatch_get_main_queue()) {
                        picker.dismissViewControllerAnimated(true, null)
                    }
                }
            }
            presenter.presentViewController(picker, animated = true, completion = null)
        }
    }

    private fun topViewController(): UIViewController? {
        val app = UIApplication.sharedApplication
        var controller: UIViewController? = app.keyWindow?.rootViewController
            ?: (app.windows.firstOrNull() as? UIWindow)?.rootViewController
        if (controller == null) {
            // SwiftUI App 生命周期下 keyWindow/windows 可能为空，回退到 scene 的窗口
            val windows = app.connectedScenes
                .filterIsInstance<UIWindowScene>()
                .flatMap { scene -> scene.windows.filterIsInstance<UIWindow>() }
            controller = windows.firstOrNull { it.isKeyWindow() }?.rootViewController
                ?: windows.firstOrNull()?.rootViewController
        }
        while (controller?.presentedViewController != null) {
            controller = controller.presentedViewController
        }
        return controller
    }
}

private class DocumentPickerDelegate(
    private val onResult: (List<NSURL>) -> Unit,
) : NSObject(), UIDocumentPickerDelegateProtocol {
    override fun documentPicker(
        controller: UIDocumentPickerViewController,
        didPickDocumentsAtURLs: List<*>,
    ) {
        onResult(didPickDocumentsAtURLs.filterIsInstance<NSURL>())
    }

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
        onResult(emptyList())
    }
}
