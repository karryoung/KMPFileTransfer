package com.kmp.filetransfer.ui

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExifParserTest {

    private fun buildTiff(): ByteArray {
        val tiff = ByteArray(178)
        fun p16(off: Int, v: Int) {
            tiff[off] = (v and 0xFF).toByte()
            tiff[off + 1] = ((v shr 8) and 0xFF).toByte()
        }
        fun p32(off: Int, v: Int) {
            tiff[off] = (v and 0xFF).toByte()
            tiff[off + 1] = ((v shr 8) and 0xFF).toByte()
            tiff[off + 2] = ((v shr 16) and 0xFF).toByte()
            tiff[off + 3] = ((v shr 24) and 0xFF).toByte()
        }
        // TIFF header: little-endian, magic 42, IFD0 at offset 8
        tiff[0] = 'I'.code.toByte()
        tiff[1] = 'I'.code.toByte()
        p16(2, 42)
        p32(4, 8)

        // IFD0: ExifIFD pointer + GPS pointer
        p16(8, 2)
        p16(10, 0x8769); p16(12, 4); p32(14, 1); p32(18, 38)
        p16(22, 0x8825); p16(24, 4); p32(26, 1); p32(30, 76)
        p32(34, 0)

        // Exif IFD: DateTimeOriginal (ASCII count 20 at offset 56)
        p16(38, 1)
        p16(40, 0x9003); p16(42, 2); p32(44, 20); p32(48, 56)
        p32(52, 0)
        "2024:05:20 14:30:00".encodeToByteArray().copyInto(tiff, 56)
        tiff[56 + 19] = 0

        // GPS IFD: lat/lon refs (inline) + rationals offsets
        p16(76, 4)
        p16(78, 0x0001); p16(80, 2); p32(82, 2); tiff[86] = 'N'.code.toByte(); tiff[87] = 0
        p16(90, 0x0002); p16(92, 5); p32(94, 3); p32(98, 130)
        p16(102, 0x0003); p16(104, 2); p32(106, 2); tiff[110] = 'E'.code.toByte(); tiff[111] = 0
        p16(114, 0x0004); p16(116, 5); p32(118, 3); p32(122, 154)
        p32(126, 0)

        // 31°13'49" N
        p32(130, 31); p32(134, 1)
        p32(138, 13); p32(142, 1)
        p32(146, 49); p32(150, 1)
        // 121°28'25" E
        p32(154, 121); p32(158, 1)
        p32(162, 28); p32(166, 1)
        p32(170, 25); p32(174, 1)
        return tiff
    }

    private fun buildJpegWithExif(): ByteArray {
        val tiff = buildTiff()
        val app1Payload = ByteArray(6 + tiff.size)
        "Exif".encodeToByteArray().copyInto(app1Payload, 0)
        app1Payload[4] = 0
        app1Payload[5] = 0
        tiff.copyInto(app1Payload, 6)
        val segLen = 2 + app1Payload.size
        val jpeg = ByteArray(4 + segLen + 2)
        jpeg[0] = 0xFF.toByte()
        jpeg[1] = 0xD8.toByte()
        jpeg[2] = 0xFF.toByte()
        jpeg[3] = 0xE1.toByte()
        jpeg[4] = ((segLen shr 8) and 0xFF).toByte()
        jpeg[5] = (segLen and 0xFF).toByte()
        app1Payload.copyInto(jpeg, 6)
        jpeg[jpeg.size - 2] = 0xFF.toByte()
        jpeg[jpeg.size - 1] = 0xD9.toByte()
        return jpeg
    }

    @Test
    fun parseJpeg_readsDateTimeOriginalAndGps() {
        val summary = ExifParser.parseJpeg(buildJpegWithExif())
        assertEquals("2024:05:20 14:30:00", summary.dateTimeText)
        assertTrue(abs(summary.latitude!! - (31 + 13 / 60.0 + 49 / 3600.0)) < 1e-6)
        assertTrue(abs(summary.longitude!! - (121 + 28 / 60.0 + 25 / 3600.0)) < 1e-6)
    }

    private fun buildJpegWithOrientation(orientation: Int): ByteArray {
        // 最小 TIFF：小端，IFD0 仅含 Orientation 标签（0x0112，SHORT，内联值）
        val tiff = ByteArray(26)
        fun p16(off: Int, v: Int) {
            tiff[off] = (v and 0xFF).toByte()
            tiff[off + 1] = ((v shr 8) and 0xFF).toByte()
        }
        fun p32(off: Int, v: Int) {
            tiff[off] = (v and 0xFF).toByte()
            tiff[off + 1] = ((v shr 8) and 0xFF).toByte()
            tiff[off + 2] = ((v shr 16) and 0xFF).toByte()
            tiff[off + 3] = ((v shr 24) and 0xFF).toByte()
        }
        tiff[0] = 'I'.code.toByte()
        tiff[1] = 'I'.code.toByte()
        p16(2, 42)
        p32(4, 8)
        p16(8, 1) // IFD0 条目数
        p16(10, 0x0112); p16(12, 3); p32(14, 1); p16(18, orientation)
        p32(22, 0) // 无下一个 IFD

        val app1Payload = ByteArray(6 + tiff.size)
        "Exif".encodeToByteArray().copyInto(app1Payload, 0)
        tiff.copyInto(app1Payload, 6)
        val segLen = 2 + app1Payload.size
        val jpeg = ByteArray(4 + segLen + 2)
        jpeg[0] = 0xFF.toByte()
        jpeg[1] = 0xD8.toByte()
        jpeg[2] = 0xFF.toByte()
        jpeg[3] = 0xE1.toByte()
        jpeg[4] = ((segLen shr 8) and 0xFF).toByte()
        jpeg[5] = (segLen and 0xFF).toByte()
        app1Payload.copyInto(jpeg, 6)
        jpeg[jpeg.size - 2] = 0xFF.toByte()
        jpeg[jpeg.size - 1] = 0xD9.toByte()
        return jpeg
    }

    @Test
    fun parseJpeg_readsOrientation() {
        assertEquals(6, ExifParser.parseJpeg(buildJpegWithOrientation(6)).orientation)
        assertEquals(0, ExifParser.parseJpeg(buildJpegWithExif()).orientation)
        assertEquals(0, ExifParser.parseJpeg(buildJpegWithOrientation(9)).orientation)
    }

    @Test
    fun parseJpeg_invalidOrMissingExif_returnsEmptySummary() {
        val notJpeg = "hello".encodeToByteArray()
        val s1 = ExifParser.parseJpeg(notJpeg)
        assertNull(s1.dateTimeText)
        assertNull(s1.latitude)
        assertNull(s1.longitude)

        // 只有 SOI + EOI 的空 JPEG
        val empty = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val s2 = ExifParser.parseJpeg(empty)
        assertNull(s2.dateTimeText)
        assertNull(s2.latitude)
    }
}
