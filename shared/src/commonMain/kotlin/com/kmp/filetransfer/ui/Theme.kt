package com.kmp.filetransfer.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

/**
 * 应用主题配置
 *
 * 使用 Material3 设计系统，支持亮色/暗色主题自动切换。
 * 所有平台共享同一套主题配置。
 *
 * ## 扩展指南
 * - 修改品牌色：调整 primary/secondary 等颜色值
 * - 添加自定义主题：创建新的 ColorScheme 并通过参数传入
 */

// 品牌色定义
private val PrimaryColor = androidx.compose.ui.graphics.Color(0xFF2563EB)    // 蓝色主色调
private val SecondaryColor = androidx.compose.ui.graphics.Color(0xFF7C3AED)  // 紫色辅助色

/** 亮色主题配色方案 */
private val LightColorScheme = lightColorScheme(
    primary = PrimaryColor,
    secondary = SecondaryColor,
    background = androidx.compose.ui.graphics.Color(0xFFF8FAFC),
    surface = androidx.compose.ui.graphics.Color(0xFFFFFFFF),
    onPrimary = androidx.compose.ui.graphics.Color(0xFFFFFFFF),
    onSecondary = androidx.compose.ui.graphics.Color(0xFFFFFFFF),
    onBackground = androidx.compose.ui.graphics.Color(0xFF1E293B),
    onSurface = androidx.compose.ui.graphics.Color(0xFF334155),
)

/** 暗色主题配色方案 */
private val DarkColorScheme = darkColorScheme(
    primary = androidx.compose.ui.graphics.Color(0xFF60A5FA),
    secondary = androidx.compose.ui.graphics.Color(0xFFA78BFA),
    background = androidx.compose.ui.graphics.Color(0xFF0F172A),
    surface = androidx.compose.ui.graphics.Color(0xFF1E293B),
    onPrimary = androidx.compose.ui.graphics.Color(0xFF0F172A),
    onSecondary = androidx.compose.ui.graphics.Color(0xFF0F172A),
    onBackground = androidx.compose.ui.graphics.Color(0xFFF1F5F9),
    onSurface = androidx.compose.ui.graphics.Color(0xFFCBD5E1),
)

/**
 * 应用主题包装器
 *
 * 自动根据系统设置切换亮色/暗色主题。
 * 所有 Composable 都应在此主题下渲染。
 */
@Composable
fun FileTransferTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
