package com.kmp.filetransfer.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kmp.filetransfer.AppViewModel
import com.kmp.filetransfer.model.TransferState

/**
 * 主页 - 设备列表与文件传输
 *
 * 展示已发现的局域网设备列表，用户点击设备即可发送文件。
 * 同时显示传输状态和进度信息。
 *
 * ## 页面结构
 * - 顶部：本机信息（设备名、IP、服务器状态）
 * - 中部：发现的设备列表
 * - 底部：传输进度/状态消息
 */
@Composable
fun HomeScreen(
    viewModel: AppViewModel,
    onNavigateToFileList: () -> Unit,
    onNavigateToDeviceImport: (() -> Unit)? = null,
    onNavigateToAgent: (() -> Unit)? = null
) {
    val discoveredPeers by viewModel.discoveredPeers.collectAsState()
    val transferState by viewModel.transferState.collectAsState()
    val transferProgress by viewModel.transferProgress.collectAsState()
    val serverRunning by viewModel.serverRunning.collectAsState()
    val statusMessage by viewModel.statusMessage.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 16.dp)
    ) {
        // ===== 本机信息卡片 =====
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "本机信息",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = viewModel.deviceName,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "IP: ${viewModel.localIp}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                )
                Spacer(modifier = Modifier.height(4.dp))
                // 服务器状态指示
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        modifier = Modifier.size(8.dp),
                        shape = androidx.compose.foundation.shape.CircleShape,
                        color = if (serverRunning)
                            androidx.compose.ui.graphics.Color(0xFF22C55E)
                        else
                            androidx.compose.ui.graphics.Color(0xFFEF4444)
                    ) {}
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (serverRunning) "文件服务器运行中" else "服务器未启动",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (serverRunning)
                            androidx.compose.ui.graphics.Color(0xFF22C55E)
                        else
                            androidx.compose.ui.graphics.Color(0xFFEF4444)
                    )
                }
            }
        }

        // ===== 传输进度 =====
        TransferProgressBar(
            progress = transferProgress,
            state = transferState
        )

        // ===== 设备列表标题 =====
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "发现的设备",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "${discoveredPeers.size} 台设备",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
            )
        }

        // ===== 设备列表 =====
        if (discoveredPeers.isEmpty()) {
            EmptyState(
                icon = "📡",
                title = "正在搜索设备...",
                subtitle = "确保其他设备在同一 WiFi 网络下",
                modifier = Modifier.weight(1f)
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(bottom = 16.dp)
            ) {
                items(discoveredPeers, key = { it.id }) { peer ->
                    DevicePeerItem(
                        peer = peer,
                        onClick = { viewModel.pickAndSendFile(peer) }
                    )
                }
            }
        }

        // ===== 智能模式入口 =====
        if (onNavigateToAgent != null) {
            Button(
                onClick = onNavigateToAgent,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text("开启智能模式")
            }
        }

        // ===== 底部操作栏 =====
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shadowElevation = 8.dp
        ) {
            Row(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                // 查看文件列表按钮
                OutlinedButton(
                    onClick = onNavigateToFileList,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("已接收文件")
                }

                Spacer(modifier = Modifier.width(12.dp))

                // 导入设备照片按钮（仅 Desktop 平台可用）
                if (onNavigateToDeviceImport != null) {
                    OutlinedButton(
                        onClick = onNavigateToDeviceImport,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("导入照片")
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                }

                // 刷新发现按钮
                Button(
                    onClick = {
                        viewModel.refreshDiscovery()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("刷新设备")
                }
            }
        }

        // ===== 状态消息 Snackbar =====
        statusMessage?.let { message ->
            Snackbar(
                modifier = Modifier.padding(16.dp),
                action = {
                    TextButton(onClick = { viewModel.clearStatusMessage() }) {
                        Text("关闭")
                    }
                }
            ) {
                Text(message)
            }
            // 自动清除消息
            LaunchedEffect(message) {
                kotlinx.coroutines.delay(3000)
                viewModel.clearStatusMessage()
            }
        }
    }
}
