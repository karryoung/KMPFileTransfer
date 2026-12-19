package com.kmp.filetransfer.voice

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.kmp.filetransfer.requireAndroidAppContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

actual fun createSpeechToText(): SpeechToText = AndroidSpeechToText()

/**
 * Android 端 STT：系统语音识别。
 *
 * 两条路径：
 * 1) 优先走系统语音识别界面（[RecognizerIntent.ACTION_RECOGNIZE_SPEECH]）：
 *    由透明代理 Activity 调起系统 AsrActivity 并回传文本。系统界面由系统应用
 *    自己录音，不依赖本应用绑定 RecognitionService；在 MIUI 上可绕开
 *    「AutoStart 拦截第三方应用 bindService」导致的识别无响应问题，且不需要
 *    本应用持有录音权限（权限仍保留用于兜底路径）。
 * 2) 设备没有可用的识别界面时，回落到应用内 SpeechRecognizer 服务，并通过
 *    PackageManager 校验/resolve 真实存在的 RecognitionService 组件，兼容
 *    MIUI 的 Settings.Secure.voice_recognition_service 指向过期组件的情况；
 *    同时带启动看门狗，服务绑定失败时给出可读错误而不是永久挂起。
 */
private class AndroidSpeechToText : SpeechToText {

    override val isSupported: Boolean
        get() = runCatching {
            val ctx = requireAndroidAppContext()
            resolveRecognizerActivity(ctx) != null ||
                resolveRecognitionComponent(ctx) != null ||
                SpeechRecognizer.isRecognitionAvailable(ctx)
        }.getOrDefault(false)

    override suspend fun listenAndTranscribe(lang: String): String {
        val ctx = requireAndroidAppContext()
        if (resolveRecognizerActivity(ctx) != null) {
            return SpeechRecognitionBridge.recognize(ctx, lang)
        }
        return listenWithInAppService(ctx, lang)
    }

    private suspend fun listenWithInAppService(ctx: Context, lang: String): String = withContext(Dispatchers.Main) {
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SpeechToTextException("缺少麦克风权限，请在系统设置中允许录音")
        }
        val component = resolveRecognitionComponent(ctx)
        if (component == null && !SpeechRecognizer.isRecognitionAvailable(ctx)) {
            throw SpeechToTextException("当前设备不支持语音识别")
        }

        suspendCancellableCoroutine { cont ->
            val recognizer = if (component != null) {
                runCatching { SpeechRecognizer.createSpeechRecognizer(ctx, component) }
                    .getOrElse { SpeechRecognizer.createSpeechRecognizer(ctx) }
            } else {
                SpeechRecognizer.createSpeechRecognizer(ctx)
            }
            val mainHandler = Handler(Looper.getMainLooper())
            var settled = false
            var ready = false

            lateinit var startWatchdog: Runnable
            fun finish(text: String? = null, error: Throwable? = null) {
                if (settled) return
                settled = true
                mainHandler.removeCallbacks(startWatchdog)
                runCatching { recognizer.cancel() }
                runCatching { recognizer.destroy() }
                if (error != null) cont.resumeWithException(error) else cont.resume(text.orEmpty())
            }

            startWatchdog = Runnable {
                if (!settled && !ready) {
                    finish(error = SpeechToTextException("语音识别服务未响应，请检查系统语音服务后重试"))
                }
            }
            mainHandler.postDelayed(startWatchdog, START_TIMEOUT_MS)

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    ready = true
                    mainHandler.removeCallbacks(startWatchdog)
                }

                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                    if (text.isNullOrEmpty()) {
                        finish(error = SpeechToTextException("没有识别到内容，请再说一次"))
                    } else {
                        finish(text = text)
                    }
                }

                override fun onError(error: Int) =
                    finish(error = SpeechToTextException(describeError(error)))

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            try {
                recognizer.startListening(
                    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    }
                )
            } catch (e: Exception) {
                finish(error = SpeechToTextException("启动语音识别失败：${e.message ?: "未知错误"}"))
            }

            cont.invokeOnCancellation {
                mainHandler.post {
                    if (!settled) {
                        settled = true
                        mainHandler.removeCallbacks(startWatchdog)
                        runCatching { recognizer.cancel() }
                        runCatching { recognizer.destroy() }
                    }
                }
            }
        }
    }

    private companion object {
        const val START_TIMEOUT_MS = 8_000L
    }
}

/** 是否存在可处理 ACTION_RECOGNIZE_SPEECH 的系统界面（排除本应用的透明代理） */
internal fun resolveRecognizerActivity(ctx: Context): ComponentName? = runCatching {
    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    ctx.packageManager.queryIntentActivities(intent, 0)
        .asSequence()
        .mapNotNull { it.activityInfo }
        .filter { it.enabled && it.name != SpeechProxyActivity::class.java.name }
        .map { ComponentName(it.packageName, it.name) }
        .firstOrNull()
}.getOrNull()

/**
 * 解析可用的系统语音识别服务组件：
 * 1) 系统 Settings.Secure 中配置的组件若真实存在且启用则沿用；
 * 2) 否则从 PackageManager 查询声明了 RecognitionService 的服务（修复 MIUI 等
 *    机型配置指向过期组件导致 bind 失败的问题）；
 * 3) 都找不到返回 null，由 SpeechRecognizer 按系统默认方式尝试。
 */
internal fun resolveRecognitionComponent(ctx: Context): ComponentName? {
    val configured = runCatching {
        Settings.Secure.getString(ctx.contentResolver, "voice_recognition_service")
    }.getOrNull()
    val configuredComponent = configured?.takeIf { it.isNotBlank() }?.let(ComponentName::unflattenFromString)
    if (configuredComponent != null && isServiceUsable(ctx, configuredComponent)) {
        return configuredComponent
    }
    val services = runCatching {
        ctx.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
    }.getOrDefault(emptyList())
    return services
        .asSequence()
        .mapNotNull { it.serviceInfo }
        .filter { it.enabled }
        .map { ComponentName(it.packageName, it.name) }
        .firstOrNull { isServiceUsable(ctx, it) }
}

private fun isServiceUsable(ctx: Context, component: ComponentName): Boolean = runCatching {
    val info = ctx.packageManager.getServiceInfo(component, 0)
    if (!info.enabled) return false
    val appInfo = ctx.packageManager.getApplicationInfo(component.packageName, 0)
    appInfo.enabled
}.getOrDefault(false)

@Suppress("DEPRECATION")
private fun describeError(code: Int): String = when (code) {
    SpeechRecognizer.ERROR_AUDIO -> "录音失败，请检查麦克风"
    SpeechRecognizer.ERROR_CLIENT -> "语音识别客户端出错，请重试"
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "缺少麦克风权限，请在系统设置中允许录音"
    SpeechRecognizer.ERROR_NETWORK -> "语音识别网络异常，可检查网络或下载离线语音包"
    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "语音识别网络超时"
    SpeechRecognizer.ERROR_NO_MATCH -> "没有识别到内容，请再说一次"
    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "识别器正忙，请稍后再试"
    SpeechRecognizer.ERROR_SERVER -> "语音识别服务出错，请稍后再试"
    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没有检测到语音输入"
    else -> "语音识别失败（错误码 $code）"
}
