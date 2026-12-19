package com.kmp.filetransfer

import android.net.Uri
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Android 系统文档选择器桥接。
 *
 * MainActivity 创建并注册 ActivityResultLauncher（OpenMultipleDocuments），
 * 共享层 PlatformFileManager.pickFiles() 通过 [pick] 拉起系统文件选择器，
 * 只有用户明确选中的文件 URI 才会返回并进入发送流程，避免自动读取整个下载目录。
 */
object AndroidDocumentPicker {
    private var launcher: ((Array<String>) -> Unit)? = null
    private var pending: CancellableContinuation<List<Uri>>? = null

    /** 由 MainActivity 在 onCreate 中注册；launch 必须在主线程调用 */
    fun registerLauncher(launch: (Array<String>) -> Unit) {
        launcher = launch
    }

    /** 由 ActivityResult 回调调用 */
    fun onResult(uris: List<Uri>) {
        val continuation = pending
        pending = null
        if (continuation?.isActive == true) continuation.resume(uris)
    }

    /** 拉起系统文件选择器并挂起等待用户选择；取消/未注册时返回空列表 */
    suspend fun pick(mimeTypes: Array<String> = arrayOf("*/*")): List<Uri> =
        suspendCancellableCoroutine { continuation ->
            val launch = launcher
            if (launch == null) {
                continuation.resume(emptyList())
                return@suspendCancellableCoroutine
            }
            pending?.let { previous ->
                if (previous.isActive) previous.resume(emptyList())
            }
            pending = continuation
            continuation.invokeOnCancellation {
                if (pending === continuation) pending = null
            }
            launch(mimeTypes)
        }
}
