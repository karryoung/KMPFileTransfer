package com.kmp.filetransfer.ui

import kotlin.math.abs
import kotlin.math.round

/** 图片 GPS 坐标（十进制度） */
data class ImageGeoPoint(
    val latitude: Double,
    val longitude: Double,
) {
    /** 可读坐标，如 31.2304°N, 121.4737°E */
    val displayText: String
        get() {
            val ns = if (latitude >= 0) "N" else "S"
            val ew = if (longitude >= 0) "E" else "W"
            return "${formatCoordinate(latitude)}°$ns, ${formatCoordinate(longitude)}°$ew"
        }

    private fun formatCoordinate(value: Double): String {
        val scaled = round(abs(value) * 10_000).toLong()
        val whole = scaled / 10_000
        val frac = (scaled % 10_000).toString().padStart(4, '0')
        return "$whole.$frac"
    }
}

/**
 * 本地图片完整信息（详情页底部展示 + 图片列表排序使用）。
 *
 * @property takenAt 拍摄时间（EXIF DateTimeOriginal；无 EXIF 时为 null）
 * @property modifiedAt 文件修改时间（毫秒）
 * @property location EXIF GPS 坐标；无 GPS 时为 null
 */
data class LocalImageInfo(
    val path: String,
    val name: String,
    val sizeBytes: Long,
    val modifiedAt: Long,
    val width: Int? = null,
    val height: Int? = null,
    val takenAt: Long? = null,
    val location: ImageGeoPoint? = null,
) {
    val format: String
        get() = name.substringAfterLast('.', "").uppercase().ifEmpty { "未知" }

    val formattedSize: String
        get() = when {
            sizeBytes < 1024 -> "$sizeBytes B"
            sizeBytes < 1024 * 1024 -> "${sizeBytes / 1024} KB"
            sizeBytes < 1024L * 1024 * 1024 -> "${sizeBytes / (1024 * 1024)} MB"
            else -> {
                val tenths = sizeBytes * 10 / (1024L * 1024 * 1024)
                "${tenths / 10}.${tenths % 10} GB"
            }
        }

    val dimensionText: String
        get() {
            val w = width
            val h = height
            return if (w != null && h != null && w > 0 && h > 0) "$w × $h" else "未知"
        }
}

/** 读取本地图片信息；文件不存在或不可读返回 null */
expect fun readLocalImageInfo(path: String): LocalImageInfo?

/** 将毫秒时间戳格式化为本地时间 yyyy-MM-dd HH:mm */
expect fun formatLocalDateTime(millis: Long): String

/** 解析 EXIF 时间字符串（yyyy:MM:dd HH:mm:ss，按本机时区）为毫秒 */
internal expect fun exifDateTimeToMillis(text: String): Long?

/** 图片列表排序规则 */
internal enum class ImageSortOption(val label: String) {
    TakenTime("拍照时间"),
    Location("地点"),
    Name("文件名"),
    Size("大小"),
    ModifiedTime("修改时间"),
}

/**
 * 按指定规则对图片路径排序；缺失元数据（无拍摄时间/无地点/文件不可读）的项始终排在最后。
 * 同值按路径字典序兜底，保证结果稳定。
 */
internal fun sortImagePaths(
    paths: List<String>,
    infos: Map<String, LocalImageInfo?>,
    option: ImageSortOption,
    descending: Boolean,
): List<String> {
    fun nameOf(p: String) = infos[p]?.name ?: p.substringAfterLast('/')
    fun takenTimeOf(p: String): Long {
        val info = infos[p]
        return info?.takenAt?.takeIf { it > 0 } ?: info?.modifiedAt?.takeIf { it > 0 } ?: 0L
    }

    val comparator = Comparator<String> { a, b ->
        val ia = infos[a]
        val ib = infos[b]
        when (option) {
            ImageSortOption.Name -> compareText(nameOf(a), nameOf(b), descending)
            ImageSortOption.Size -> compareKnown(ia?.sizeBytes ?: 0L, ib?.sizeBytes ?: 0L, descending) {
                ia == null && ib == null
            }
            ImageSortOption.ModifiedTime -> compareKnown(ia?.modifiedAt ?: 0L, ib?.modifiedAt ?: 0L, descending) {
                (ia?.modifiedAt ?: 0L) <= 0L && (ib?.modifiedAt ?: 0L) <= 0L
            }
            ImageSortOption.TakenTime -> {
                val ta = takenTimeOf(a)
                val tb = takenTimeOf(b)
                when {
                    ta <= 0L && tb <= 0L -> 0
                    ta <= 0L -> 1 // 无时间始终在后
                    tb <= 0L -> -1
                    else -> if (descending) tb.compareTo(ta) else ta.compareTo(tb)
                }
            }
            ImageSortOption.Location -> {
                val la = ia?.location
                val lb = ib?.location
                when {
                    la == null && lb == null -> 0
                    la == null -> 1 // 无地点始终在后
                    lb == null -> -1
                    else -> {
                        val cmp = la.latitude.compareTo(lb.latitude)
                            .takeIf { it != 0 } ?: la.longitude.compareTo(lb.longitude)
                        if (descending) -cmp else cmp
                    }
                }
            }
        }.let { if (it != 0) it else a.compareTo(b) }
    }
    return paths.sortedWith(comparator)
}

private fun compareText(a: String, b: String, descending: Boolean): Int {
    val cmp = a.lowercase().compareTo(b.lowercase())
    return if (descending) -cmp else cmp
}

private inline fun compareKnown(a: Long, b: Long, descending: Boolean, bothUnknown: () -> Boolean): Int {
    if (bothUnknown()) return 0
    val cmp = a.compareTo(b)
    return if (descending) -cmp else cmp
}
