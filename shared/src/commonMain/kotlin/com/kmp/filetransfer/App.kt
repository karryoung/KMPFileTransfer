package com.kmp.filetransfer

import androidx.compose.runtime.*
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kmp.filetransfer.agent.AgentViewModel
import com.kmp.filetransfer.agent.AppViewModelDataSource
import com.kmp.filetransfer.ui.AgentScreen
import com.kmp.filetransfer.ui.FileTransferTheme
import com.kmp.filetransfer.ui.FileListScreen
import com.kmp.filetransfer.ui.HomeScreen

/**
 * 应用导航路由
 * 简单的页面枚举，避免引入 Navigation 库的额外复杂度
 */
enum class Screen {
    HOME,       // 主页：设备列表 + 文件发送
    FILE_LIST,  // 已接收文件列表
    AGENT       // 智能模式：自然语言驱动 Agent
}

/**
 * 应用根 Composable
 *
 * 所有平台共享的 UI 入口。通过 [FileTransferTheme] 统一主题，
 * 使用简单的状态管理实现页面导航。
 *
 * ## 架构说明
 * - ViewModel: [AppViewModel] 管理所有业务逻辑和状态
 * - 导航: 使用枚举 + when 表达式实现轻量导航
 * - 主题: Material3 + 自动亮暗色切换
 *
 * ## 扩展指南
 * - 添加新页面：在 [Screen] 枚举中添加值，在 when 中添加分支
 * - 使用 Navigation 库：替换为 NavHost + composable() 声明式路由
 * - 添加全局状态：在 [AppViewModel] 中添加新的 StateFlow
 */
@Composable
fun App(
    onNavigateToDeviceImport: (() -> Unit)? = null
) {
    FileTransferTheme {
        val viewModel = viewModel { AppViewModel() }
        val agentViewModel = viewModel(key = "agent") {
            AgentViewModel(AppViewModelDataSource(viewModel))
        }
        var currentScreen by remember { mutableStateOf(Screen.HOME) }

        // 根据当前路由渲染对应页面
        when (currentScreen) {
            Screen.HOME -> {
                HomeScreen(
                    viewModel = viewModel,
                    onNavigateToFileList = { currentScreen = Screen.FILE_LIST },
                    onNavigateToDeviceImport = onNavigateToDeviceImport,
                    onNavigateToAgent = { currentScreen = Screen.AGENT }
                )
            }
            Screen.FILE_LIST -> {
                FileListScreen(
                    viewModel = viewModel,
                    onBack = { currentScreen = Screen.HOME }
                )
            }
            Screen.AGENT -> {
                AgentScreen(
                    viewModel = agentViewModel,
                    onBack = { currentScreen = Screen.HOME }
                )
            }
        }
    }
}
