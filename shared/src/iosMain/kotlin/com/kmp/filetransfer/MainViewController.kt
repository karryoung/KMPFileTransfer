package com.kmp.filetransfer

import androidx.compose.ui.uikit.OnFocusBehavior
import androidx.compose.ui.window.ComposeUIViewController
import platform.UIKit.UIViewController

/**
 * iOS Compose UI 入口
 *
 * 为 iOS 平台提供 ComposeUIViewController，
 * 供 Swift 端通过 UIViewControllerRepresentable 桥接使用。
 *
 * ## 调用链
 * iOSApp.swift → ContentView → ComposeView → MainViewController() → App()
 *
 * ## 说明
 * 此函数在 ContentView.swift 中被调用：
 * ```swift
 * MainViewControllerKt.MainViewController()
 * ```
 * Kotlin/Native 会将此函数导出为 `MainViewControllerKt.MainViewController()`
 *
 * ## 键盘行为（OnFocusBehavior.DoNothing）
 * Compose Multiplatform 默认的 FocusableAboveKeyboard 会在软键盘弹出时把整个 Compose 场景上移
 * （让聚焦输入框露在键盘上方）。本应用聊天输入框位于页面最底部，场景上移会把顶部栏
 * （返回/清空/设置）顶出屏幕，导致无法回到上一页。
 * 因此改为 DoNothing：场景保持不动，由页面自身通过 `Modifier.platformImePadding()`
 * （iOS actual = imePadding）在底部预留键盘高度，效果与 Android adjustResize 一致：
 * 顶部栏始终可见、输入栏贴着键盘上方。
 */
fun MainViewController(): UIViewController {
    return ComposeUIViewController(
        configure = { onFocusBehavior = OnFocusBehavior.DoNothing },
    ) {
        App()
    }
}
