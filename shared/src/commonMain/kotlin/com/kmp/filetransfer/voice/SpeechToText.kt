package com.kmp.filetransfer.voice

/**
 * 语音识别（STT）抽象：录音 → 转文字，作为 AgentEngine 前的输入适配器，
 * 识别结果在模型已配置且空闲时自动合并草稿后走正常的 send() 流程，否则回填输入框等待手动发送。
 *
 * 各平台实现：
 * - Android：系统 SpeechRecognizer（有离线模型时优先离线）
 * - iOS：SFSpeechRecognizer + AVAudioEngine（iOS 13+ 支持 on-device）
 * - Desktop：无系统原生能力，[SpeechToText.isSupported] 为 false，UI 隐藏入口
 *
 * 注：录音与识别合并在一个调用里（两端原生 API 都是边录边识别），
 * 若后续 Desktop 接 Whisper，可再拆出独立的录音层。
 */
interface SpeechToText {

    /** 当前平台/设备是否具备原生语音识别能力；false 时 UI 不展示麦克风入口 */
    val isSupported: Boolean

    /**
     * 录音并识别一段语音，直到识别出最终结果。
     * 取消协程即停止录音并废弃本次识别。
     *
     * @param lang BCP-47 语言标签，如 "zh-CN"
     * @return 识别文本（非空；空结果应以异常形式反馈）
     * @throws SpeechToTextException 权限缺失 / 无可识别内容 / 平台不支持
     */
    suspend fun listenAndTranscribe(lang: String = "zh-CN"): String
}

/** 语音识别的可展示错误（message 直接用于 UI 提示） */
class SpeechToTextException(message: String) : Exception(message)

expect fun createSpeechToText(): SpeechToText