package com.kmp.filetransfer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 图片详情页（全屏）：完整展示一张图（ContentScale.Fit 不裁切），底部展示文件元信息 + EXIF 拍摄时间/地点。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ImageViewerPage(
    path: String,
    onBack: () -> Unit,
    imageInfoProvider: (String) -> LocalImageInfo? = { readLocalImageInfo(it) },
) {
    var info by remember(path) { mutableStateOf<LocalImageInfo?>(null) }
    LaunchedEffect(path) {
        info = withContext(Dispatchers.Default) {
            runCatching { imageInfoProvider(path) }.getOrNull()
        }
    }
    val name = info?.name ?: path.substringAfterLast('/')
    val takenText = info?.takenAt?.let { formatLocalDateTime(it) } ?: "未知（无 EXIF 拍摄时间）"
    val locationText = info?.location?.displayText ?: "未知（无 GPS 信息）"
    val modifiedText = info?.modifiedAt?.takeIf { it > 0 }?.let { formatLocalDateTime(it) } ?: "未知"

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("图片详情") },
                navigationIcon = { TextButton(onClick = onBack) { Text("返回") } },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                LocalImageThumb(
                    path = path,
                    modifier = Modifier.fillMaxSize(),
                    maxDim = 2048,
                    contentScale = ContentScale.Fit,
                    description = "大图 $name",
                )
            }
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 300.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    InfoRow("文件名", name)
                    InfoRow("路径", info?.path ?: path)
                    InfoRow("格式", info?.format ?: "未知")
                    InfoRow("大小", info?.formattedSize ?: "未知")
                    InfoRow("尺寸", info?.dimensionText ?: "未知")
                    InfoRow("拍摄时间", takenText)
                    InfoRow("地点", locationText)
                    InfoRow("修改时间", modifiedText)
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            modifier = Modifier.width(72.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
    }
}
