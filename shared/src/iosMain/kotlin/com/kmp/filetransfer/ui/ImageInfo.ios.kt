@file:OptIn(ExperimentalForeignApi::class)

package com.kmp.filetransfer.ui

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.refTo
import org.jetbrains.skia.Image as SkiaImage
import platform.CoreImage.CIImage
import platform.Foundation.*
import platform.posix.memcpy

actual fun readLocalImageInfo(path: String): LocalImageInfo? {
    val attrs = NSFileManager.defaultManager.attributesOfItemAtPath(path, null) ?: return null
    if ((attrs["NSFileType"] as? String) != "NSFileTypeRegular") return null
    val size = (attrs["NSFileSize"] as? NSNumber)?.longValue ?: 0L
    val modified = (attrs["NSFileModificationDate"] as? NSDate)
        ?.timeIntervalSince1970?.times(1000)?.toLong() ?: 0L

    var width: Int? = null
    var height: Int? = null
    var exif = ExifSummary()
    runCatching {
        val data = NSData.dataWithContentsOfFile(path) ?: return@runCatching
        val length = data.length.toInt()
        if (length <= 0) return@runCatching

        // 1) 优先用 CoreImage（底层为 ImageIO）读取元数据：同时覆盖 JPEG 与 HEIC（iPhone 相册默认格式）
        val meta = runCatching { parseImageMeta(data) }.getOrNull()
        if (meta != null) {
            width = meta.width
            height = meta.height
            exif = meta.exif
        }

        // 2) 兜底：Skia 解码宽高 + 纯 Kotlin JPEG EXIF 解析（仅补 CoreImage 缺失的字段）
        if (meta == null || width == null || height == null || exif.dateTimeText == null || exif.latitude == null) {
            val bytes = ByteArray(length)
            memcpy(bytes.refTo(0), data.bytes, data.length)
            if (width == null || height == null) {
                runCatching { SkiaImage.makeFromEncoded(bytes) }.getOrNull()?.let {
                    width = width ?: it.width
                    height = height ?: it.height
                }
            }
            val parsed = ExifParser.parseJpeg(bytes)
            exif = ExifSummary(
                dateTimeText = exif.dateTimeText ?: parsed.dateTimeText,
                latitude = exif.latitude ?: parsed.latitude,
                longitude = exif.longitude ?: parsed.longitude,
                orientation = if (exif.orientation != 0) exif.orientation else parsed.orientation,
            )
        }
    }

    return LocalImageInfo(
        path = path,
        name = path.substringAfterLast('/'),
        sizeBytes = size,
        modifiedAt = modified,
        width = width,
        height = height,
        takenAt = exif.dateTimeText?.let { exifDateTimeToMillis(it) },
        location = if (exif.latitude != null && exif.longitude != null) {
            ImageGeoPoint(exif.latitude!!, exif.longitude!!)
        } else {
            null
        },
    )
}

private class ImageMeta(val width: Int?, val height: Int?, val exif: ExifSummary)

/**
 * 用 CoreImage/ImageIO 读取图片属性（支持 JPEG / HEIC / PNG 等，与 Android 的 ExifInterface 对齐）。
 * 属性字典的 key 与 CGImageProperties 一致：PixelWidth / Orientation / "{Exif}" / "{TIFF}" / "{GPS}"。
 */
private fun parseImageMeta(data: NSData): ImageMeta? {
    val image = CIImage.imageWithData(data) ?: return null
    val props = image.properties as? Map<*, *> ?: return null

    val width = props["PixelWidth"].asMetaInt()?.takeIf { it > 0 }
    val height = props["PixelHeight"].asMetaInt()?.takeIf { it > 0 }
    val exifDict = props["{Exif}"] as? Map<*, *>
    val tiffDict = props["{TIFF}"] as? Map<*, *>
    val gpsDict = props["{GPS}"] as? Map<*, *>

    // 与 Android 对齐：DateTimeOriginal 优先，回退 DateTime（TIFF/IFD0）
    val dateTimeText = exifDict?.get("DateTimeOriginal").asMetaString()?.takeIf { it.isNotBlank() }
        ?: tiffDict?.get("DateTime").asMetaString()?.takeIf { it.isNotBlank() }

    val rawLat = gpsDict?.get("Latitude").asMetaDouble()
    val latRef = gpsDict?.get("LatitudeRef").asMetaString()
    val rawLon = gpsDict?.get("Longitude").asMetaDouble()
    val lonRef = gpsDict?.get("LongitudeRef").asMetaString()
    val latitude = rawLat?.let { if (latRef.equals("S", ignoreCase = true)) -it else it }
    val longitude = rawLon?.let { if (lonRef.equals("W", ignoreCase = true)) -it else it }
    // (0, 0) 视为无效坐标（与 Android 端一致）
    val hasLocation = latitude != null && longitude != null && (latitude != 0.0 || longitude != 0.0)

    val orientation = props["Orientation"].asMetaInt()?.takeIf { it in 1..8 } ?: 0

    return ImageMeta(
        width = width,
        height = height,
        exif = ExifSummary(
            dateTimeText = dateTimeText,
            latitude = if (hasLocation) latitude else null,
            longitude = if (hasLocation) longitude else null,
            orientation = orientation,
        ),
    )
}

private fun Any?.asMetaString(): String? = when (this) {
    is String -> this
    is NSString -> this.toString()
    else -> null
}

private fun Any?.asMetaInt(): Int? = when (this) {
    is NSNumber -> this.intValue
    is Int -> this
    is Long -> this.toInt()
    else -> asMetaString()?.toIntOrNull()
}

private fun Any?.asMetaDouble(): Double? = when (this) {
    is NSNumber -> this.doubleValue
    is Double -> this
    is Float -> this.toDouble()
    is Int -> this.toDouble()
    is Long -> this.toDouble()
    else -> asMetaString()?.toDoubleOrNull()
}

actual fun formatLocalDateTime(millis: Long): String {
    val formatter = NSDateFormatter()
    formatter.dateFormat = "yyyy-MM-dd HH:mm"
    return formatter.stringFromDate(NSDate.dateWithTimeIntervalSince1970(millis / 1000.0))
}

internal actual fun exifDateTimeToMillis(text: String): Long? {
    val raw = text.trim()
    if (raw.isEmpty()) return null
    val formatter = NSDateFormatter()
    formatter.locale = NSLocale(localeIdentifier = "en_US_POSIX")
    formatter.dateFormat = "yyyy:MM:dd HH:mm:ss"
    val date = formatter.dateFromString(raw) ?: return null
    return (date.timeIntervalSince1970 * 1000).toLong()
}
