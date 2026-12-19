package com.kmp.filetransfer.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.kmp.filetransfer.model.DevicePhoto
import com.kmp.filetransfer.network.ConnectedDevice
import com.kmp.filetransfer.network.DeviceConnectionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image as SkiaImage
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO

/**
 * 将设备照片原始字节解码为缩略图：
 * - 按 EXIF Orientation 纠正方向（手机竖拍照片通常为 Orientation=6）
 * - 使用 ImageIO 源端降采样（subsampling）到约 [maxDim] 像素，避免整张 4000x3000 解码进内存
 * - ImageIO 不支持的格式（如 webp）回退到 Skia 解码
 */
internal fun decodeDevicePhotoThumbnail(bytes: ByteArray, maxDim: Int = 320): ImageBitmap? {
    if (bytes.isEmpty()) return null
    val limit = maxDim.coerceAtLeast(1)
    val orientation = ExifParser.parseJpeg(bytes).orientation

    val awt = runCatching {
        ImageIO.createImageInputStream(ByteArrayInputStream(bytes))?.use { input ->
            val readers = ImageIO.getImageReaders(input)
            if (!readers.hasNext()) return@use null
            val reader = readers.next()
            try {
                reader.input = input
                val w = reader.getWidth(0)
                val h = reader.getHeight(0)
                if (w <= 0 || h <= 0) return@use null
                val subsampling = maxOf(1, maxOf(w, h) / limit)
                val param = reader.defaultReadParam.apply {
                    setSourceSubsampling(subsampling, subsampling, 0, 0)
                }
                applyExifOrientation(reader.read(0, param), orientation)
            } finally {
                reader.dispose()
            }
        }
    }.getOrNull()

    val bitmap = awt?.toComposeImageBitmap()
    if (bitmap != null) return bitmap

    return runCatching {
        SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap()
    }.getOrNull()
}

/** 按 EXIF Orientation 1..8 重排像素（方向非法或为 1 时原样返回） */
private fun applyExifOrientation(src: BufferedImage, orientation: Int): BufferedImage {
    if (orientation !in 2..8) return src
    val w = src.width
    val h = src.height
    val swap = orientation in 5..8
    val outW = if (swap) h else w
    val outH = if (swap) w else h
    val out = BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB)
    for (dy in 0 until outH) {
        for (dx in 0 until outW) {
            val sx: Int
            val sy: Int
            when (orientation) {
                2 -> { sx = w - 1 - dx; sy = dy }
                3 -> { sx = w - 1 - dx; sy = h - 1 - dy }
                4 -> { sx = dx; sy = h - 1 - dy }
                5 -> { sx = dy; sy = dx }
                6 -> { sx = dy; sy = h - 1 - dx }
                7 -> { sx = w - 1 - dy; sy = h - 1 - dx }
                8 -> { sx = w - 1 - dy; sy = dx }
                else -> { sx = dx; sy = dy }
            }
            out.setRGB(dx, dy, src.getRGB(sx, sy))
        }
    }
    return out
}

/**
 * 设备照片缩略图加载器（Desktop 专用）：
 * - 内存缓存已解码缩略图 / 记录失败项，避免列表滚动时重复通过 ADB 拉取
 * - 信号量限制并发（默认 4），避免同时启动大量 `adb exec-out` 进程
 */
internal class DevicePhotoThumbnailLoader(
    private val connectionManager: DeviceConnectionManager,
    private val maxDim: Int = 320,
    concurrency: Int = 4,
) {
    private val cache = ConcurrentHashMap<String, ImageBitmap>()
    private val failed = ConcurrentHashMap.newKeySet<String>()
    private val semaphore = Semaphore(concurrency)

    private fun cacheKey(device: ConnectedDevice, photo: DevicePhoto): String =
        "${device.id}:${photo.devicePath}"

    /** 同步读取已缓存的缩略图（未加载返回 null） */
    fun peek(device: ConnectedDevice, photo: DevicePhoto): ImageBitmap? =
        cache[cacheKey(device, photo)]

    /** 异步加载缩略图；读取或解码失败返回 null（并记录，不再重试） */
    suspend fun load(device: ConnectedDevice, photo: DevicePhoto): ImageBitmap? {
        val key = cacheKey(device, photo)
        cache[key]?.let { return it }
        if (key in failed) return null
        return semaphore.withPermit {
            cache[key]?.let { return@withPermit it }
            if (key in failed) return@withPermit null
            val bytes = runCatching { connectionManager.readPhotoBytes(device, photo) }.getOrNull()
            val bitmap = bytes?.let { raw ->
                withContext(Dispatchers.Default) { decodeDevicePhotoThumbnail(raw, maxDim) }
            }
            if (bitmap != null) cache[key] = bitmap else failed.add(key)
            bitmap
        }
    }
}
