package com.kmp.filetransfer

import androidx.compose.runtime.*
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.unit.dp
import com.kmp.filetransfer.ui.DeviceImportScreen

/**
 * Desktop 应用入口
 *
 * 使用 Compose for Desktop 创建原生桌面窗口。
 * 支持 macOS、Windows、Linux 三个桌面平台。
 *
 * Desktop 端额外支持 USB 设备照片导入功能：
 * - 通过 USB 连接 Android/iOS 设备
 * - 将设备相册照片按时间顺序复制到电脑指定目录
 *
 * ## 运行方式
 * ```bash
 * # 开发运行
 * ./gradlew :desktopApp:run
 *
 * # 打包为原生安装包
 * ./gradlew :desktopApp:packageDmg    # macOS DMG
 * ./gradlew :desktopApp:packageMsi    # Windows MSI
 * ./gradlew :desktopApp:packageDeb    # Linux DEB
 * ```
 */
fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "KMP 文件传输",
        state = rememberWindowState(width = 420.dp, height = 720.dp)
    ) {
        // Desktop 导航：主界面 ↔ 设备照片导入
        var showDeviceImport by remember { mutableStateOf(false) }

        if (showDeviceImport) {
            DeviceImportScreen(
                onBack = { showDeviceImport = false }
            )
        } else {
            App(
                onNavigateToDeviceImport = { showDeviceImport = true }
            )
        }
    }
}
