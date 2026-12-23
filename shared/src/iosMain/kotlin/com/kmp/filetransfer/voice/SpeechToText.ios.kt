@file:OptIn(ExperimentalForeignApi::class)

package com.kmp.filetransfer.voice

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryRecord
import platform.AVFAudio.AVAudioSessionRecordPermissionDenied
import platform.AVFAudio.AVAudioSessionRecordPermissionGranted
// setActive 在 AVFAudio 中映射为 category 扩展函数，必须显式导入
import platform.AVFAudio.setActive
import platform.Foundation.NSLocale
import platform.Foundation.localeIdentifier
import platform.Speech.SFSpeechAudioBufferRecognitionRequest
import platform.Speech.SFSpeechRecognitionResult
import platform.Speech.SFSpeechRecognitionTask
import platform.Speech.SFSpeechRecognizer
import platform.Speech.SFSpeechRecognizerAuthorizationStatus
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

actual fun createSpeechToText(): SpeechToText = IosSpeechToText()

/**
 * iOS 端 STT：SFSpeechRecognizer 负责识别，AVAudioEngine 采集麦克风缓冲。
 *
 * 需要 Info.plist 声明 NSSpeechRecognitionUsageDescription 与
 * NSMicrophoneUsageDescription，否则系统会在授权时直接终止 App。
 * iOS 13+ 在下载离线模型后支持 on-device 识别（requiresOnDeviceRecognition）。
 */
private class IosSpeechToText : SpeechToText {

    override val isSupported: Boolean
        get() = runCatching {
            // 与 Android 对齐：只要系统语音框架支持中文识别就显示语音按钮。
            // 不能用 recognizer.available 判断：首次尚未授权 / 无网络时它为 false，
            // 会导致按钮被隐藏、用户根本没有机会触发系统授权弹窗。
            // 真正的可用性检查放在 listenAndTranscribe 授权之后。
            SFSpeechRecognizer.supportedLocales().any { locale ->
                (locale as? NSLocale)?.localeIdentifier?.startsWith("zh") == true
            }
        }.getOrDefault(false)

    override suspend fun listenAndTranscribe(lang: String): String = withContext(Dispatchers.Main) {
        // 先申请权限：未授权时 recognizer.available 可能为 false，必须先授权再判断可用性
        ensureSpeechAuthorization()
        ensureRecordPermission()

        val recognizer = SFSpeechRecognizer(locale = NSLocale(localeIdentifier = lang))
            ?: throw SpeechToTextException("系统语音识别不可用")
        // 刚授权后 available 可能稍有延迟才变为 true，最多等待约 1.5 秒
        var waited = 0
        while (!recognizer.available && waited < 6) {
            delay(250)
            waited++
        }
        if (!recognizer.available) {
            throw SpeechToTextException("语音识别暂不可用（可能无网络且未下载离线模型）")
        }

        suspendCancellableCoroutine { cont ->
            val session = AVAudioSession.sharedInstance()
            session.setCategory(AVAudioSessionCategoryRecord, error = null)
            session.setActive(true, error = null)

            val request = SFSpeechAudioBufferRecognitionRequest()
            request.shouldReportPartialResults = false

            val engine = AVAudioEngine()
            val input = engine.inputNode
            val format = input.outputFormatForBus(0u)
            var task: SFSpeechRecognitionTask? = null
            var settled = false

            fun cleanup() {
                runCatching { engine.stop() }
                runCatching { input.removeTapOnBus(0u) }
                runCatching { request.endAudio() }
                runCatching { task?.cancel() }
                runCatching { session.setActive(false, error = null) }
            }

            fun finish(text: String? = null, error: Throwable? = null) {
                if (settled) return
                settled = true
                cleanup()
                if (error != null) cont.resumeWithException(error) else cont.resume(text.orEmpty())
            }

            task = recognizer.recognitionTaskWithRequest(request) { result, error ->
                // 回调线程不保证在主线程，统一回主线程收敛结果（AVAudioEngine 也要求主线程收尾）
                dispatch_async(dispatch_get_main_queue()) {
                    when {
                        error != null -> finish(
                            error = SpeechToTextException("语音识别失败：${error.localizedDescription}")
                        )
                        result != null && result.`final` -> finish(
                            text = result.bestTranscription.formattedString
                        )
                    }
                }
            }

            input.installTapOnBus(0u, 1024u, format) { buffer, _ ->
                if (buffer != null) request.appendAudioPCMBuffer(buffer)
            }
            engine.prepare()
            if (!engine.startAndReturnError(null)) {
                finish(error = SpeechToTextException("麦克风启动失败，请检查录音权限"))
                return@suspendCancellableCoroutine
            }

            cont.invokeOnCancellation {
                dispatch_async(dispatch_get_main_queue()) {
                    if (!settled) {
                        settled = true
                        cleanup()
                    }
                }
            }
        }
    }

    private suspend fun ensureSpeechAuthorization() {
        when (SFSpeechRecognizer.authorizationStatus()) {
            SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusAuthorized -> return
            SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusDenied,
            SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusRestricted ->
                throw SpeechToTextException("未获得语音识别权限，请在系统设置中允许")
            else -> Unit
        }
        suspendCancellableCoroutine<Unit> { cont ->
            SFSpeechRecognizer.requestAuthorization { status ->
                if (status == SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusAuthorized) {
                    cont.resume(Unit)
                } else {
                    cont.resumeWithException(SpeechToTextException("未获得语音识别权限，请在系统设置中允许"))
                }
            }
        }
    }

    private suspend fun ensureRecordPermission() {
        val session = AVAudioSession.sharedInstance()
        when (session.recordPermission) {
            AVAudioSessionRecordPermissionGranted -> return
            AVAudioSessionRecordPermissionDenied ->
                throw SpeechToTextException("未获得麦克风权限，请在系统设置中允许")
        }
        suspendCancellableCoroutine<Unit> { cont ->
            session.requestRecordPermission { granted ->
                if (granted) {
                    cont.resume(Unit)
                } else {
                    cont.resumeWithException(SpeechToTextException("未获得麦克风权限，请在系统设置中允许"))
                }
            }
        }
    }
}