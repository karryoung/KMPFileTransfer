package com.kmp.filetransfer.voice

/**
 * Desktop 端无系统原生 STT（macOS/Windows 均不提供跨平台 API），
 * 保持 isSupported = false 让 UI 隐藏入口；用户可继续使用系统听写（V0 链路）。
 */
private class DesktopSpeechToText : SpeechToText {

    override val isSupported: Boolean = false

    override suspend fun listenAndTranscribe(lang: String): String =
        throw SpeechToTextException("Desktop 端暂不支持内置语音识别，请使用系统听写（macOS 连按 Fn / Windows Win+H）")
}

actual fun createSpeechToText(): SpeechToText = DesktopSpeechToText()