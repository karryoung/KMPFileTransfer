package com.kmp.filetransfer.ui

/** EXIF 摘要：拍摄时间原文 + GPS 坐标 + 方向；缺失字段为 null（方向缺失为 0） */
internal data class ExifSummary(
    val dateTimeText: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    /** EXIF Orientation（1..8）；缺失或非法为 0 */
    val orientation: Int = 0,
)

/**
 * 轻量 JPEG EXIF 解析器（纯 Kotlin，三端共用）：
 * 仅解析 IFD0 → ExifIFD 的 DateTimeOriginal（回退 DateTime）与 GPS IFD 的经纬度。
 * 非 JPEG、损坏或缺少字段时安全返回空摘要。
 */
internal object ExifParser {

    fun parseJpeg(bytes: ByteArray): ExifSummary {
        if (bytes.size < 4 || u8(bytes, 0) != 0xFF || u8(bytes, 1) != 0xD8) return ExifSummary()
        var i = 2
        while (i + 4 <= bytes.size) {
            if (u8(bytes, i) != 0xFF) { i++; continue }
            var marker = u8(bytes, i + 1)
            while (marker == 0xFF && i + 2 < bytes.size) {
                i++
                marker = u8(bytes, i + 1)
            }
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) {
                i += 2
                continue
            }
            // SOS / EOI 之后不再有元数据段
            if (marker == 0xDA || marker == 0xD9) break
            if (i + 4 > bytes.size) break
            val len = u16be(bytes, i + 2)
            if (len < 2) break
            val segStart = i + 4
            val segEnd = i + 2 + len
            if (segEnd > bytes.size) break
            if (marker == 0xE1 && segEnd - segStart >= 6 && isExifHeader(bytes, segStart)) {
                return runCatching { parseTiff(bytes, segStart + 6, segEnd) }.getOrElse { ExifSummary() }
            }
            i = segEnd
        }
        return ExifSummary()
    }

    private fun isExifHeader(bytes: ByteArray, at: Int): Boolean =
        bytes[at] == 'E'.code.toByte() && bytes[at + 1] == 'x'.code.toByte() &&
            bytes[at + 2] == 'i'.code.toByte() && bytes[at + 3] == 'f'.code.toByte() &&
            bytes[at + 4] == 0.toByte() && bytes[at + 5] == 0.toByte()

    private class Tiff(val bytes: ByteArray, val base: Int, val end: Int, val little: Boolean) {
        fun u16(off: Int): Int? {
            if (off < 0 || base + off + 2 > end) return null
            val a = u8(bytes, base + off)
            val b = u8(bytes, base + off + 1)
            return if (little) a or (b shl 8) else (a shl 8) or b
        }

        fun u32(off: Int): Long? {
            if (off < 0 || base + off + 4 > end) return null
            val b0 = u8(bytes, base + off).toLong()
            val b1 = u8(bytes, base + off + 1).toLong()
            val b2 = u8(bytes, base + off + 2).toLong()
            val b3 = u8(bytes, base + off + 3).toLong()
            return if (little) b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
            else (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }

        fun ascii(off: Int, count: Int): String? {
            if (off < 0 || count <= 0 || base + off + count > end) return null
            val raw = ByteArray(count) { bytes[base + off + it] }
            val text = raw.decodeToString().trimEnd('\u0000', ' ')
            return text.takeIf { it.isNotEmpty() }
        }

        fun rational(off: Int): Double? {
            val num = u32(off) ?: return null
            val den = u32(off + 4) ?: return null
            if (den == 0L) return null
            return num.toDouble() / den.toDouble()
        }
    }

    private class Entry(
        val tag: Int,
        val type: Int,
        val count: Long,
        val valueFieldOffset: Int,
    )

    private fun typeSize(type: Int): Int = when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11 -> 4
        5, 10, 12 -> 8
        else -> 0
    }

    private fun readEntries(tiff: Tiff, ifdOffset: Int): List<Entry> {
        val count = tiff.u16(ifdOffset) ?: return emptyList()
        if (count <= 0 || count > 512) return emptyList()
        return (0 until count).mapNotNull { idx ->
            val e = ifdOffset + 2 + idx * 12
            val tag = tiff.u16(e) ?: return@mapNotNull null
            val type = tiff.u16(e + 2) ?: return@mapNotNull null
            val n = tiff.u32(e + 4) ?: return@mapNotNull null
            Entry(tag, type, n, e + 8)
        }
    }

    private fun dataOffset(tiff: Tiff, entry: Entry): Int? {
        val size = typeSize(entry.type)
        if (size == 0) return null
        val total = size * entry.count
        return if (total <= 4) entry.valueFieldOffset else tiff.u32(entry.valueFieldOffset)?.toInt()
    }

    private fun readAscii(tiff: Tiff, entry: Entry): String? {
        if (entry.type != 2) return null
        val off = dataOffset(tiff, entry) ?: return null
        return tiff.ascii(off, entry.count.toInt())
    }

    private fun readLongValue(tiff: Tiff, entry: Entry): Int? {
        val off = entry.valueFieldOffset
        return when (entry.type) {
            4 -> tiff.u32(off)?.toInt()
            3 -> tiff.u16(off)
            else -> null
        }
    }

    private fun readCoordinate(tiff: Tiff, entry: Entry, ref: String?): Double? {
        if (entry.type != 5 || entry.count < 3) return null
        val off = dataOffset(tiff, entry) ?: return null
        val d = tiff.rational(off) ?: return null
        val m = tiff.rational(off + 8) ?: return null
        val s = tiff.rational(off + 16) ?: return null
        val value = d + m / 60.0 + s / 3600.0
        return when (ref?.uppercase()) {
            "S", "W" -> -value
            else -> value
        }
    }

    private fun parseTiff(bytes: ByteArray, base: Int, end: Int): ExifSummary {
        if (base + 8 > end) return ExifSummary()
        val little = when {
            bytes[base] == 'I'.code.toByte() && bytes[base + 1] == 'I'.code.toByte() -> true
            bytes[base] == 'M'.code.toByte() && bytes[base + 1] == 'M'.code.toByte() -> false
            else -> return ExifSummary()
        }
        val tiff = Tiff(bytes, base, end, little)
        if (tiff.u16(2) != 42) return ExifSummary()
        val ifd0Offset = tiff.u32(4)?.toInt() ?: return ExifSummary()
        val ifd0 = readEntries(tiff, ifd0Offset)

        var dateTime: String? = null
        var exifIfdOffset: Int? = null
        var gpsIfdOffset: Int? = null
        var orientation: Int? = null
        ifd0.forEach { e ->
            when (e.tag) {
                0x0112 -> orientation = readLongValue(tiff, e)
                0x0132 -> if (dateTime == null) dateTime = readAscii(tiff, e)
                0x8769 -> exifIfdOffset = readLongValue(tiff, e)
                0x8825 -> gpsIfdOffset = readLongValue(tiff, e)
            }
        }

        var dateTimeOriginal: String? = null
        if (exifIfdOffset != null) {
            readEntries(tiff, exifIfdOffset!!).forEach { e ->
                if (e.tag == 0x9003 && dateTimeOriginal == null) {
                    dateTimeOriginal = readAscii(tiff, e)
                }
            }
        }

        var latitude: Double? = null
        var longitude: Double? = null
        if (gpsIfdOffset != null) {
            val gpsEntries = readEntries(tiff, gpsIfdOffset!!)
            val latRef = gpsEntries.firstOrNull { it.tag == 0x0001 }?.let { readAscii(tiff, it) }
            val latEntry = gpsEntries.firstOrNull { it.tag == 0x0002 }
            val lonRef = gpsEntries.firstOrNull { it.tag == 0x0003 }?.let { readAscii(tiff, it) }
            val lonEntry = gpsEntries.firstOrNull { it.tag == 0x0004 }
            if (latEntry != null) latitude = readCoordinate(tiff, latEntry, latRef)
            if (lonEntry != null) longitude = readCoordinate(tiff, lonEntry, lonRef)
        }

        return ExifSummary(
            dateTimeText = dateTimeOriginal ?: dateTime,
            latitude = latitude?.takeIf { it in -90.0..90.0 },
            longitude = longitude?.takeIf { it in -180.0..180.0 },
            orientation = orientation?.takeIf { it in 1..8 } ?: 0,
        )
    }

    private fun u8(bytes: ByteArray, i: Int): Int = bytes[i].toInt() and 0xFF

    private fun u16be(bytes: ByteArray, i: Int): Int =
        (u8(bytes, i) shl 8) or u8(bytes, i + 1)
}
