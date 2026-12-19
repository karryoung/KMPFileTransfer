package com.kmp.filetransfer.ui

import android.graphics.BitmapFactory
import android.media.ExifInterface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

actual fun readLocalImageInfo(path: String): LocalImageInfo? {
    val file = File(path)
    if (!file.isFile) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    runCatching { BitmapFactory.decodeFile(path, bounds) }
    val exif = runCatching { ExifInterface(path) }.getOrNull()
    val takenText = exif?.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.takeIf { it.isNotBlank() }
        ?: exif?.getAttribute(ExifInterface.TAG_DATETIME)?.takeIf { it.isNotBlank() }
    val location = exif?.let { e ->
        val hasLat = !e.getAttribute(ExifInterface.TAG_GPS_LATITUDE).isNullOrBlank()
        val hasLon = !e.getAttribute(ExifInterface.TAG_GPS_LONGITUDE).isNullOrBlank()
        val latLong = FloatArray(2)
        val ok = hasLat && hasLon &&
            runCatching { e.getLatLong(latLong) }.getOrDefault(false) &&
            (latLong[0] != 0f || latLong[1] != 0f)
        if (ok) ImageGeoPoint(latLong[0].toDouble(), latLong[1].toDouble()) else null
    }
    return LocalImageInfo(
        path = file.absolutePath,
        name = file.name,
        sizeBytes = file.length(),
        modifiedAt = file.lastModified(),
        width = bounds.outWidth.takeIf { it > 0 },
        height = bounds.outHeight.takeIf { it > 0 },
        takenAt = takenText?.let { exifDateTimeToMillis(it) },
        location = location,
    )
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
