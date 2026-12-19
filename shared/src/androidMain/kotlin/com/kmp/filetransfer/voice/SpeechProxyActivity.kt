package com.kmp.filetransfer.voice

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import android.os.Handler
import android.os.Looper

/**
 * 透明代理 Activity：由 [AndroidSpeechToText] 用应用上下文启动，
 * 转发到系统语音识别界面（ACTION_RECOGNIZE_SPEECH）并把识别结果回传给挂起协程。
 *
 * 单独包一层 Activity 的原因是：系统识别界面需要 startActivityForResult，
 * 而 commonMain 的语音接口手里只有 application context，没有 Activity。
 */
class SpeechProxyActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SpeechRecognitionBridge.attachProxy(this)
        if (!SpeechRecognitionBridge.isPending()) {
            finish()
            return
        }
        if (savedInstanceState != null) {
            SpeechRecognitionBridge.fail("语音识别界面已中断，请重试")
            finish()
            return
        }
        val intent = SpeechRecognitionBridge.createRecognizerIntent()
        if (intent.resolveActivity(packageManager) == null) {
            SpeechRecognitionBridge.fail("未找到可用的系统语音识别界面")
            finish()
            return
        }
        try {
            startActivityForResult(intent, REQUEST_CODE)
        } catch (e: Exception) {
            SpeechRecognitionBridge.fail("启动系统语音识别失败：${e.message ?: "未知错误"}")
            finish()
        }
    }

    @Deprecated("Activity API 兼容旧机型")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CODE) return
        val text = data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
            ?.trim()
        when {
            resultCode == RESULT_OK && !text.isNullOrEmpty() ->
                SpeechRecognitionBridge.succeed(text)
            resultCode == RESULT_CANCELED ->
                SpeechRecognitionBridge.fail("已取消语音识别")
            else ->
                SpeechRecognitionBridge.fail("没有识别到内容，请再说一次")
        }
        finish()
    }

    override fun onDestroy() {
        SpeechRecognitionBridge.detachProxy(this)
        super.onDestroy()
    }

    companion object {
        const val REQUEST_CODE = 4107
    }
}

/**
 * 连接 [SpeechProxyActivity] 与挂起中的 listenAndTranscribe 协程的桥。
 * 所有方法都在主线程调用（或通过主线程 Handler 切换）。
 */
internal object SpeechRecognitionBridge {
    private const val TIMEOUT_MS = 60_000L

    private val handler = Handler(Looper.getMainLooper())
    private var continuation: CancellableContinuation<String>? = null
    private var activeLanguage: String = "zh-CN"
    private var proxyRef: WeakReference<Activity>? = null
    private var timeoutTask: Runnable? = null

    suspend fun recognize(ctx: android.content.Context, lang: String): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                // 理论上同一时刻只有一次识别；若上次未收尾，先结束它避免桥状态串台
                continuation?.takeIf { it.isActive }?.let {
                    continuation = null
                    clearTimeout()
                    it.resumeWithException(SpeechToTextException("已开始新的语音识别"))
                }
                continuation = cont
                activeLanguage = lang
                val timeout = Runnable {
                    if (continuation === cont) {
                        continuation = null
                        clearTimeout()
                        finishProxy()
                        if (cont.isActive) {
                            cont.resumeWithException(SpeechToTextException("语音识别超时，请重试"))
                        }
                    }
                }
                timeoutTask = timeout
                handler.postDelayed(timeout, TIMEOUT_MS)

                cont.invokeOnCancellation {
                    if (continuation === cont) {
                        continuation = null
                        clearTimeout()
                        finishProxy()
                    }
                }

                try {
                    val launch = Intent(ctx, SpeechProxyActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    }
                    ctx.startActivity(launch)
                } catch (e: Exception) {
                    if (continuation === cont) {
                        continuation = null
                        clearTimeout()
                    }
                    if (cont.isActive) {
                        cont.resumeWithException(
                            SpeechToTextException("启动系统语音识别失败：${e.message ?: "未知错误"}")
                        )
                    }
                }
            }
        }

    fun createRecognizerIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, activeLanguage)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出指令")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }

    fun isPending(): Boolean = continuation?.isActive == true

    fun attachProxy(activity: Activity) {
        proxyRef = WeakReference(activity)
    }

    fun detachProxy(activity: Activity) {
        if (proxyRef?.get() === activity) proxyRef = null
    }

    fun succeed(text: String) = complete(text = text, error = null)

    fun fail(message: String) = complete(text = null, error = message)

    private fun complete(text: String?, error: String?) {
        val cont = continuation ?: return
        continuation = null
        clearTimeout()
        if (!cont.isActive) return
        if (error != null) cont.resumeWithException(SpeechToTextException(error)) else cont.resume(text.orEmpty())
    }

    private fun finishProxy() {
        proxyRef?.get()?.let { activity ->
            runCatching { activity.finishActivity(SpeechProxyActivity.REQUEST_CODE) }
            if (!activity.isFinishing) runCatching { activity.finish() }
        }
        proxyRef = null
    }

    private fun clearTimeout() {
        timeoutTask?.let(handler::removeCallbacks)
        timeoutTask = null
    }
}
