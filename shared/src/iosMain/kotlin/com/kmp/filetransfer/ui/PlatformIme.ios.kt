package com.kmp.filetransfer.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.Modifier

/**
 * iOS：场景不随键盘平移，由内容自己预留键盘高度。
 * 先消费 Scaffold 内边距（底部安全区已由 Scaffold 留出），imePadding 只补差值，
 * 键盘弹出时输入栏正好贴在键盘上沿，不会多出一条安全区空隙。
 */
actual fun Modifier.platformImePadding(scaffoldPadding: PaddingValues): Modifier =
    consumeWindowInsets(scaffoldPadding).imePadding()
