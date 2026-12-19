package com.kmp.filetransfer.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 解码本机图片为缩略图 ImageBitmap（按 maxDim 降采样；失败返回 null） */
expect fun decodeLocalImage(path: String, maxDim: Int): ImageBitmap?

/**
 * 本地图片缩略图：异步解码，加载失败时显示占位图标。
 * 外层始终带 contentDescription（默认「图片 文件名」），便于无障碍与 UI 测试定位。
 *
 * @param contentScale 默认 Crop 裁切填充；大图详情页传 Fit 完整展示
 * @param description 无障碍描述，默认「图片 文件名」
 */
@Composable
fun LocalImageThumb(
    path: String,
    modifier: Modifier = Modifier,
    maxDim: Int = 512,
    contentScale: ContentScale = ContentScale.Crop,
    description: String? = null,
) {
    val bitmap by produceState<ImageBitmap?>(initialValue = null, path, maxDim) {
        value = withContext(Dispatchers.Default) {
            runCatching { decodeLocalImage(path, maxDim) }.getOrNull()
        }
    }
    val name = path.substringAfterLast('/')
    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .semantics { contentDescription = description ?: "图片 $name" },
        contentAlignment = Alignment.Center,
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = null,
                contentScale = contentScale,
                modifier = Modifier.matchParentSize(),
            )
        } else {
            Text("🖼", style = MaterialTheme.typography.titleMedium)
        }
    }
}
