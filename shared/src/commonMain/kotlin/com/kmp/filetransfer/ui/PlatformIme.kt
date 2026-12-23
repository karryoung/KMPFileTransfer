package com.kmp.filetransfer.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.Modifier

/**
 * 软键盘（IME）避让修饰符，按平台显式隔离：
 * - iOS：Compose 场景不再整体上移（见 MainViewController 的 OnFocusBehavior.DoNothing），
 *   由本修饰符在内容底部预留键盘高度（imePadding）；同时先消费 Scaffold 已给出的内边距，
 *   避免底部安全区（如 34pt Home 指示条区域）与键盘高度重复叠加。
 * - Android：Activity 为非 edge-to-edge + adjustResize，窗口本身随键盘收缩，保持 no-op。
 * - Desktop：无软键盘，保持 no-op。
 *
 * @param scaffoldPadding Scaffold 传给内容区的内容内边距（iOS 上先消费再计算剩余 ime）
 */
expect fun Modifier.platformImePadding(scaffoldPadding: PaddingValues): Modifier
