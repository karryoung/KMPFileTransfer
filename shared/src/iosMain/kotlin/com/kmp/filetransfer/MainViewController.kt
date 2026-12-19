package com.kmp.filetransfer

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
 */
fun MainViewController(): UIViewController {
    return ComposeUIViewController {
        App()
    }
}
