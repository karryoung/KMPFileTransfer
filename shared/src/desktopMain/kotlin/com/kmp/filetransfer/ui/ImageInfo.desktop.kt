package com.kmp.filetransfer.ui

import org.jetbrains.skia.Image as SkiaImage
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.imageio.ImageIO

actual fun readLocalImageInfo(path: String): LocalImageInfo? {
    val file = File(path)
    if (!file.isFile) return null
    val bytes = runCatching { file.readBytes() }.getOrNull()
    val dims = bytes?.let { readDimensions(it) }
    val exif = bytes?.let { ExifParser.parseJpeg(it) } ?: ExifSummary()
    return LocalImageInfo(
        path = file.absolutePath,
        name = file.name,
        sizeBytes = file.length(),
        modifiedAt = file.lastModified(),
        width = dims?.first,
        height = dims?.second,
        takenAt = exif.dateTimeText?.let { exifDateTimeToMillis(it) },
        location = if (exif.latitude != null && exif.longitude != null) {
            ImageGeoPoint(exif.latitude!!, exif.longitude!!)
        } else {
            null
        },
    )
}

private fun readDimensions(bytes: ByteArray): Pair<Int, Int>? {
    val fromImageIo = runCatching {
        ImageIO.createImageInputStream(ByteArrayInputStream(bytes))?.use { input ->
            val readers = ImageIO.getImageReaders(input)
            if (!readers.hasNext()) return@use null
            val reader = readers.next()
            try {
                reader.input = input
                reader.getWidth(0) to reader.getHeight(0)
            } finally {
                reader.dispose()
            }
        }
    }.getOrNull()
    if (fromImageIo != null) return fromImageIo
    return runCatching {
        val image = SkiaImage.makeFromEncoded(bytes)
        image.width to image.height
    }.getOrNull()
}

actual fun formatLocalDateTime(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))

internal actual fun exifDateTimeToMillis(text: String): Long? {
    val raw = text.trim()
    if (raw.isEmpty()) return null
    return runCatching {
        SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).apply { isLenient = false }.parse(raw)?.time
    }.getOrNull()
}
