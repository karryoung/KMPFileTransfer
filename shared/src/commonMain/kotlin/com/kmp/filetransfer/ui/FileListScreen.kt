package com.kmp.filetransfer.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kmp.filetransfer.AppViewModel
import com.kmp.filetransfer.model.TransferFile

/**
 * 文件列表页面
 *
 * 展示所有已接收的文件，图片文件按创建时间排序。
 *
 * ## 排序规则
 * 1. 图片文件优先显示（按创建时间降序）
 * 2. 非图片文件在后（按创建时间降序）
 *
 * ## 扩展指南
 * - 添加文件预览：在 FileListItem 中添加缩略图组件
 * - 添加文件操作：长按菜单（分享、删除、打开方式等）
 * - 添加分类筛选：按文件类型/日期范围过滤
 */
@Composable
fun FileListScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit
) {
    val receivedFiles by viewModel.receivedFiles.collectAsState()

    // 分离图片文件和非图片文件，各自按创建时间降序排列
    val imageFiles = remember(receivedFiles) {
        receivedFiles.filter { it.isImage }.sortedByDescending { it.createdAt }
    }
    val otherFiles = remember(receivedFiles) {
        receivedFiles.filter { !it.isImage }.sortedByDescending { it.createdAt }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // ===== 顶部标题栏 =====
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shadowElevation = 2.dp
        ) {
            Row(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                TextButton(onClick = onBack) {
                    Text("← 返回")
                }
                Text(
                    text = "已接收文件",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "${receivedFiles.size} 个",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                )
            }
        }

        // ===== 文件列表 =====
        if (receivedFiles.isEmpty()) {
            EmptyState(
                icon = "📂",
                title = "暂无接收文件",
                subtitle = "从其他设备发送文件后将在此显示",
                modifier = Modifier.weight(1f)
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(vertical = 8.dp)
            ) {
                // 图片文件区域
                if (imageFiles.isNotEmpty()) {
                    item {
                        Text(
                            text = "图片 (${imageFiles.size})",
                            modifier = Modifier.padding(
                                horizontal = 16.dp,
                                vertical = 8.dp
                            ),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    items(imageFiles, key = { "img_${it.path}" }) { file ->
                        FileListItem(file = file)
                    }
                }

                // 其他文件区域
                if (otherFiles.isNotEmpty()) {
                    item {
                        Text(
                            text = "其他文件 (${otherFiles.size})",
                            modifier = Modifier.padding(
                                horizontal = 16.dp,
                                vertical = 8.dp
                            ),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.secondary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    items(otherFiles, key = { "file_${it.path}" }) { file ->
                        FileListItem(file = file)
                    }
                }
            }
        }
    }
}
