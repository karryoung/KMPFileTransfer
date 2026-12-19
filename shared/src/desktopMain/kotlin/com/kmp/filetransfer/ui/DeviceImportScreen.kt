package com.kmp.filetransfer.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kmp.filetransfer.model.DevicePhoto
import com.kmp.filetransfer.network.ConnectedDevice
import com.kmp.filetransfer.network.DeviceConnectionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame

/**
 * 设备照片导入页面 - Desktop 专用
 *
 * 当 Android/iOS 设备通过 USB 连接到电脑时，用户可以：
 * 1. 查看已连接的设备列表
 * 2. 选择目标目录
 * 3. 浏览设备相册中的照片（异步加载缩略图）
 * 4. 点选要导入的照片（支持全选/取消全选）
 * 5. 将选中的照片按时间顺序复制到指定目录
 *
 * ## 工作原理
 * - Android: 通过 ADB 访问设备 DCIM 目录，缩略图由 `adb exec-out cat` 读取后在本地降采样解码
 * - iOS: 通过 libimobiledevice + pymobiledevice3 AFC 服务访问（缩略图暂以占位图展示）
 * - 照片按日期分文件夹组织: 目标目录/yyyy-MM-dd/文件名
 *
 * ## 前置条件
 * - Android: 安装 ADB，设备开启 USB 调试并授权
 * - iOS: 安装 `brew install libimobiledevice ifuse`，设备信任此电脑
 */
@Composable
fun DeviceImportScreen(
    onBack: () -> Unit,
    connectionManagerOverride: DeviceConnectionManager? = null,
    directoryPicker: suspend () -> String? = { pickDirectoryDialog() },
) {
    val connectionManager = connectionManagerOverride ?: remember { DeviceConnectionManager() }
    val thumbnailLoader = remember(connectionManager) { DevicePhotoThumbnailLoader(connectionManager) }
    val scope = rememberCoroutineScope()

    var connectedDevices by remember { mutableStateOf<List<ConnectedDevice>>(emptyList()) }
    var selectedDevice by remember { mutableStateOf<ConnectedDevice?>(null) }
    var targetDirectory by remember { mutableStateOf<String?>(null) }
    var photos by remember { mutableStateOf<List<DevicePhoto>>(emptyList()) }
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    var isScanning by remember { mutableStateOf(false) }
    var isLoadingPhotos by remember { mutableStateOf(false) }
    var isImporting by remember { mutableStateOf(false) }
    var importProgress by remember { mutableStateOf(0) }
    var importTotal by remember { mutableStateOf(0) }
    var importCurrentFile by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    val selectedPhotos = remember(photos, selectedPaths) {
        photos.filter { it.devicePath in selectedPaths }
    }

    // 页面加载时自动扫描设备
    LaunchedEffect(Unit) {
        isScanning = true
        try {
            connectedDevices = connectionManager.detectDevices()
            if (connectedDevices.size == 1) {
                selectedDevice = connectedDevices.first()
            }
        } catch (e: Exception) {
            statusMessage = "扫描失败: ${e.message}"
        }
        isScanning = false
    }

    // 选中设备后自动加载照片列表，并清空上一次的照片选择
    LaunchedEffect(selectedDevice) {
        val device = selectedDevice ?: return@LaunchedEffect
        selectedPaths = emptySet()
        isLoadingPhotos = true
        photos = emptyList()
        try {
            photos = connectionManager.listPhotos(device)
            selectedPaths = emptySet()
            if (photos.isEmpty()) {
                statusMessage = "未在设备相册中找到照片"
            }
        } catch (e: Exception) {
            statusMessage = "加载照片列表失败: ${e.message}"
        }
        isLoadingPhotos = false
    }

    Column(
        modifier = Modifier.fillMaxSize()
    ) {
        // ===== 顶部导航栏 =====
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 2.dp
        ) {
            Row(
                modifier = Modifier
                    .padding(horizontal = 8.dp, vertical = 12.dp)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onBack) {
                    Text("← 返回")
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "导入设备照片",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.weight(1f))
                // 重新扫描按钮
                IconButton(
                    onClick = {
                        scope.launch {
                            isScanning = true
                            try {
                                connectedDevices = connectionManager.detectDevices()
                            } catch (e: Exception) {
                                statusMessage = "扫描失败: ${e.message}"
                            }
                            isScanning = false
                        }
                    },
                    enabled = !isScanning
                ) {
                    Text("↻", fontSize = 20.sp)
                }
            }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // ===== 已连接设备列表 =====
            item {
                Text(
                    text = "已连接设备",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(8.dp))

                if (isScanning) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(16.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text("正在扫描 USB 设备...")
                    }
                } else if (connectedDevices.isEmpty()) {
                    EmptyState(
                        icon = "🔌",
                        title = "未检测到设备",
                        subtitle = "请通过 USB 连接 Android 或 iOS 设备\nAndroid 需开启 USB 调试\niOS 需信任此电脑"
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                isScanning = true
                                connectedDevices = connectionManager.detectDevices()
                                isScanning = false
                            }
                        }
                    ) {
                        Text("重新扫描")
                    }
                } else {
                    connectedDevices.forEach { device ->
                        DeviceItem(
                            device = device,
                            isSelected = selectedDevice?.id == device.id,
                            onClick = { selectedDevice = device }
                        )
                    }
                }
            }

            // ===== 目标目录选择 =====
            item {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "目标目录",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(8.dp))

                Card(
                    shape = RoundedCornerShape(12.dp),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        if (targetDirectory != null) {
                            Text(
                                text = targetDirectory!!,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val dir = directoryPicker()
                                    if (dir != null) {
                                        targetDirectory = dir
                                    }
                                }
                            },
                            enabled = !isImporting
                        ) {
                            Text(if (targetDirectory != null) "更改目录" else "选择目录")
                        }
                    }
                }
            }

            // ===== 照片预览网格 =====
            if (selectedDevice != null) {
                item {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "设备照片",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (photos.isEmpty()) "0 张照片" else "已选 ${selectedPaths.size} / ${photos.size} 张",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                            )
                            if (photos.isNotEmpty()) {
                                TextButton(
                                    onClick = {
                                        selectedPaths = if (selectedPaths.size == photos.size) {
                                            emptySet()
                                        } else {
                                            photos.map { it.devicePath }.toSet()
                                        }
                                    },
                                    enabled = !isImporting,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Text(if (selectedPaths.size == photos.size) "取消全选" else "全选")
                                }
                            }
                        }
                    }
                }

                if (isLoadingPhotos) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(modifier = Modifier.size(32.dp))
                                Spacer(modifier = Modifier.height(12.dp))
                                Text("正在加载照片列表...")
                            }
                        }
                    }
                } else if (photos.isNotEmpty()) {
                    // 按日期分组展示
                    val grouped = photos.groupBy { DevicePhoto.formatDate(it.captureTime) }
                    val sortedDates = grouped.keys.sortedDescending()

                    sortedDates.forEach { date ->
                        val datePhotos = grouped[date] ?: emptyList()

                        item {
                            Text(
                                text = "$date  (${datePhotos.size} 张)",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }

                        // 每行 4 张照片的网格
                        val rows = datePhotos.chunked(4)
                        rows.forEach { rowPhotos ->
                            item {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    rowPhotos.forEach { photo ->
                                        val path = photo.devicePath
                                        PhotoItem(
                                            device = selectedDevice!!,
                                            photo = photo,
                                            selected = path in selectedPaths,
                                            onClick = {
                                                selectedPaths = if (path in selectedPaths) {
                                                    selectedPaths - path
                                                } else {
                                                    selectedPaths + path
                                                }
                                            },
                                            thumbnailLoader = thumbnailLoader,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    // 填充空位以保持网格对齐
                                    repeat(4 - rowPhotos.size) {
                                        Spacer(
                                            modifier = Modifier
                                                .weight(1f)
                                                .aspectRatio(1f)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // ===== 底部操作栏 =====
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shadowElevation = 8.dp
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // 导入进度
                if (isImporting) {
                    Text(
                        text = "正在导入 $importProgress / $importTotal: $importCurrentFile",
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = {
                            if (importTotal > 0) importProgress.toFloat() / importTotal else 0f
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }

                // 导入按钮（仅导入已选中的照片）
                Button(
                    onClick = {
                        val device = selectedDevice
                        val dir = targetDirectory
                        val toImport = selectedPhotos
                        if (device != null && dir != null && toImport.isNotEmpty()) {
                            isImporting = true
                            importProgress = 0
                            importTotal = toImport.size
                            scope.launch {
                                try {
                                    val count = connectionManager.importPhotos(
                                        device = device,
                                        photos = toImport,
                                        targetDir = dir,
                                        onProgress = { imported, total, file ->
                                            importProgress = imported
                                            importTotal = total
                                            importCurrentFile = file
                                        }
                                    )
                                    statusMessage = "成功导入 $count 张照片到 $dir"
                                } catch (e: Exception) {
                                    statusMessage = "导入失败: ${e.message}"
                                }
                                isImporting = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = selectedDevice != null
                            && targetDirectory != null
                            && selectedPhotos.isNotEmpty()
                            && !isImporting
                ) {
                    Text(
                        when {
                            selectedDevice == null -> "请先选择设备"
                            targetDirectory == null -> "请先选择目标目录"
                            photos.isEmpty() -> "暂无照片可导入"
                            isImporting -> "导入中..."
                            selectedPhotos.isEmpty() -> "请先点选要导入的照片"
                            else -> "导入已选 ${selectedPhotos.size} 张照片"
                        }
                    )
                }
            }
        }

        // ===== 状态消息 Snackbar =====
        statusMessage?.let { message ->
            Snackbar(
                modifier = Modifier.padding(16.dp),
                action = {
                    TextButton(onClick = { statusMessage = null }) {
                        Text("关闭")
                    }
                }
            ) {
                Text(message)
            }
            LaunchedEffect(message) {
                kotlinx.coroutines.delay(4000)
                statusMessage = null
            }
        }
    }
}

/**
 * 设备列表项组件
 *
 * 展示一个通过 USB 连接的设备，包含名称、平台和序列号。
 */
@Composable
private fun DeviceItem(
    device: ConnectedDevice,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected)
                MaterialTheme.colorScheme.primaryContainer
            else
                MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.cardElevation(
            defaultElevation = if (isSelected) 4.dp else 1.dp
        )
    ) {
        Row(
            modifier = Modifier
                .padding(16.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 平台图标
            Surface(
                modifier = Modifier.size(40.dp),
                shape = CircleShape,
                color = if (isSelected)
                    MaterialTheme.colorScheme.primary
                else
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = if (device.platform == com.kmp.filetransfer.network.DevicePlatform.ANDROID) "A" else "I",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isSelected)
                            MaterialTheme.colorScheme.onPrimary
                        else
                            MaterialTheme.colorScheme.primary
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = device.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = device.displayInfo,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (isSelected) {
                Text(
                    text = "✓",
                    fontSize = 20.sp,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

/**
 * 照片缩略图组件
 *
 * - 点击切换选中/取消选中，右上角显示勾选标记，选中时高亮边框
 * - 缩略图通过 [thumbnailLoader] 异步加载（ADB 读取 + 本地降采样解码）
 * - 加载中或加载失败时回退为文字占位（📷 + 文件名 + 日期）
 */
@Composable
private fun PhotoItem(
    device: ConnectedDevice,
    photo: DevicePhoto,
    selected: Boolean,
    onClick: () -> Unit,
    thumbnailLoader: DevicePhotoThumbnailLoader,
    modifier: Modifier = Modifier
) {
    val bitmap by produceState<ImageBitmap?>(
        initialValue = thumbnailLoader.peek(device, photo),
        device.id,
        photo.devicePath,
    ) {
        if (value == null) {
            value = thumbnailLoader.load(device, photo)
        }
    }

    val shape = RoundedCornerShape(8.dp)
    Card(
        modifier = modifier
            .aspectRatio(1f)
            .testTag("devicePhoto_${photo.name}")
            .selectable(selected = selected, role = Role.Checkbox, onClick = onClick)
            .semantics { contentDescription = "照片 ${photo.name}" },
        shape = shape,
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
            },
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (selected) 3.dp else 1.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
        ) {
            val bmp = bitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(4.dp)
                ) {
                    Text(
                        text = "📷",
                        fontSize = 20.sp
                    )
                    Text(
                        text = photo.name,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (photo.captureTime > 0) {
                        Text(
                            text = DevicePhoto.formatDate(photo.captureTime),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            fontSize = 9.sp
                        )
                    }
                }
            }

            // 右上角勾选标记
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(
                        if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.8f)
                        }
                    )
                    .border(
                        width = 1.dp,
                        color = if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
                        },
                        shape = CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (selected) {
                    Text(
                        text = "✓",
                        color = MaterialTheme.colorScheme.onPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

/**
 * 打开系统目录选择对话框（必须在 EDT 上调用，并挂到当前活动窗口）
 *
 * @return 选中的目录路径，取消返回 null
 */
private suspend fun pickDirectoryDialog(): String? = withContext(Dispatchers.Swing) {
    val owner = Frame.getFrames().firstOrNull { it.isVisible && it.isActive }
        ?: Frame.getFrames().firstOrNull { it.isVisible }
    // 保存并设置系统属性以启用目录选择模式（仅 macOS 生效）
    val prevMode = System.getProperty("apple.awt.fileDialogForDirectories")
    System.setProperty("apple.awt.fileDialogForDirectories", "true")
    val dialog = FileDialog(owner, "选择目标目录", FileDialog.LOAD)
    try {
        dialog.isVisible = true
        val directory = dialog.directory
        val file = dialog.file
        if (directory != null && !file.isNullOrBlank()) "$directory$file" else null
    } finally {
        dialog.dispose()
        if (prevMode != null) {
            System.setProperty("apple.awt.fileDialogForDirectories", prevMode)
        } else {
            System.clearProperty("apple.awt.fileDialogForDirectories")
        }
    }
}
