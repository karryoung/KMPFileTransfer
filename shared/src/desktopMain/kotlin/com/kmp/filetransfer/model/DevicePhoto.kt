package com.kmp.filetransfer.model

/**
 * 设备相册照片数据模型
 *
 * 代表从连接的 Android/iOS 设备相册中扫描到的一张照片。
 * 包含文件名、设备路径、大小和拍摄时间等信息。
 *
 * @property name 文件名（如 IMG_20240115_143000.jpg）
 * @property devicePath 设备上的完整路径（如 /sdcard/DCIM/Camera/IMG_xxx.jpg）
 * @property size 文件大小（字节）
 * @property captureTime 拍摄/创建时间戳（毫秒），用于按时间排序
 */
data class DevicePhoto(
    val name: String,
    val devicePath: String,
    val size: Long = 0L,
    val captureTime: Long = 0L
) {
    /**
     * 按日期组织的相对路径
     *
     * 用于导入时将照片按日期分文件夹存放。
     * 格式: yyyy-MM-dd/filename
     * 例如: 2024-01-15/IMG_20240115_143000.jpg
     *
     * 如果无法解析时间，则归入 "unknown_date" 目录。
     */
    val relativePath: String
        get() {
            if (captureTime <= 0) return "unknown_date/$name"
            val dateStr = formatDate(captureTime)
            return "$dateStr/$name"
        }

    /**
     * 格式化的拍摄时间字符串，用于 UI 展示
     */
    val formattedTime: String
        get() {
            if (captureTime <= 0) return "未知时间"
            return formatDateTime(captureTime)
        }

    /**
     * 格式化的文件大小
     */
    val formattedSize: String
        get() = when {
            size < 1024 -> "$size B"
            size < 1024 * 1024 -> "${size / 1024} KB"
            else -> "${"%.1f".format(size.toFloat() / (1024f * 1024f))} MB"
        }

    companion object {
        /** 将时间戳格式化为日期字符串 yyyy-MM-dd */
        fun formatDate(timestamp: Long): String {
            val cal = java.util.Calendar.getInstance()
            cal.timeInMillis = timestamp
            return String.format(
                "%04d-%02d-%02d",
                cal.get(java.util.Calendar.YEAR),
                cal.get(java.util.Calendar.MONTH) + 1,
                cal.get(java.util.Calendar.DAY_OF_MONTH)
            )
        }

        /** 将时间戳格式化为日期时间字符串 yyyy-MM-dd HH:mm */
        fun formatDateTime(timestamp: Long): String {
            val cal = java.util.Calendar.getInstance()
            cal.timeInMillis = timestamp
            return String.format(
                "%04d-%02d-%02d %02d:%02d",
                cal.get(java.util.Calendar.YEAR),
                cal.get(java.util.Calendar.MONTH) + 1,
                cal.get(java.util.Calendar.DAY_OF_MONTH),
                cal.get(java.util.Calendar.HOUR_OF_DAY),
                cal.get(java.util.Calendar.MINUTE)
            )
        }
    }
}
