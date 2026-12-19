package com.kmp.filetransfer.model

import com.kmp.filetransfer.currentTimeMillis

/**
 * 传输文件数据模型
 *
 * 代表一个可传输的文件，包含文件元数据。
 * 图片文件会通过 [isImage] 标识，并在 UI 中按 [createdAt] 排序。
 *
 * @property name 文件名（含扩展名）
 * @property path 本地文件路径
 * @property size 文件大小（字节）
 * @property createdAt 文件创建时间戳（毫秒），图片为 EXIF 时间，其他为文件系统创建时间
 * @property isReceived 是否为接收到的文件（区别于待发送文件）
 */
data class TransferFile(
    val name: String,
    val path: String,
    val size: Long,
    val createdAt: Long = currentTimeMillis(),
    val isReceived: Boolean = false
) {
    /**
     * 判断是否为图片文件
     * 通过文件扩展名判断，支持常见图片格式
     */
    val isImage: Boolean
        get() = name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

    /**
     * 格式化的文件大小字符串
     */
    val formattedSize: String
        get() = when {
            size < 1024 -> "$size B"
            size < 1024 * 1024 -> "${size / 1024} KB"
            size < 1024 * 1024 * 1024 -> "${size / (1024 * 1024)} MB"
            else -> {
                // String.format 仅在 JVM 可用，这里用整数运算保留一位小数
                val tenthsOfGb = size * 10 / (1024L * 1024L * 1024L)
                "${tenthsOfGb / 10}.${tenthsOfGb % 10} GB"
            }
        }

    companion object {
        /** 支持的图片扩展名集合 */
        val IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "gif", "bmp", "webp", "heic", "heif", "svg"
        )
    }
}
