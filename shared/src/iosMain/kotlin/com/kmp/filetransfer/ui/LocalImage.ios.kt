@file:OptIn(ExperimentalForeignApi::class)

package com.kmp.filetransfer.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.refTo
import kotlinx.cinterop.useContents
import org.jetbrains.skia.Image as SkiaImage
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.*
import platform.UIKit.*
import platform.posix.memcpy

/**
 * 解码本机图片为缩略图：用 UIImage 解码头信息与 EXIF 方向，
 * 按 maxDim 等比缩小并绘制到 UIKit 位图上下文（drawInRect 会自动归一化 EXIF 旋转/镜像），
 * 再交给 Skia 解码为 Compose ImageBitmap。与 Android 的降采样 + EXIF 旋转行为对齐。
 */
actual fun decodeLocalImage(path: String, maxDim: Int): ImageBitmap? = runCatching {
    val data = NSData.dataWithContentsOfFile(path) ?: return null
    if (data.length == 0UL) return null
    val image = UIImage.imageWithData(data) ?: return null

    val limit = maxDim.coerceAtLeast(64).toDouble()
    val (pixelWidth, pixelHeight) = image.size.useContents { width to height }
    if (pixelWidth <= 0.0 || pixelHeight <= 0.0) return null
    val scale = minOf(1.0, limit / maxOf(pixelWidth, pixelHeight))
    val targetWidth = (pixelWidth * scale).coerceAtLeast(1.0)
    val targetHeight = (pixelHeight * scale).coerceAtLeast(1.0)

    UIGraphicsBeginImageContextWithOptions(CGSizeMake(targetWidth, targetHeight), false, 1.0)
    val rendered: UIImage? = try {
        image.drawInRect(CGRectMake(0.0, 0.0, targetWidth, targetHeight))
        UIGraphicsGetImageFromCurrentImageContext()
    } finally {
        UIGraphicsEndImageContext()
    }
    val png = rendered?.let { UIImagePNGRepresentation(it) } ?: return null
    val size = png.length.toInt()
    if (size <= 0) return null
    val bytes = ByteArray(size)
    memcpy(bytes.refTo(0), png.bytes, png.length)
    SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap()
}.getOrNull()
