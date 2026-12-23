package com.kmp.filetransfer.voice

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * iOS SpeechToText 支持性测试（模拟器执行）：
 * isSupported 应基于系统支持的语言列表（与 Android 对齐），不能依赖 recognizer.available——
 * 未授权/无网络时 available 为 false，会导致语音按钮被隐藏、用户无法触发系统授权弹窗。
 */
class SpeechToTextIosTest {

    @Test
    fun isSupported_whenChineseLocaleAvailable_doesNotRequireAuthorization() {
        assertTrue(createSpeechToText().isSupported)
    }
}
