@file:OptIn(ExperimentalForeignApi::class)

package com.kmp.filetransfer.ui

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.refTo
import org.jetbrains.skia.Image as SkiaImage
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
        val bytes = ByteArray(length)
        memcpy(bytes.refTo(0), data.bytes, data.length)
        runCatching { SkiaImage.makeFromEncoded(bytes) }.getOrNull()?.let {
            width = it.width
            height = it.height
        }
        exif = ExifParser.parseJpeg(bytes)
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
