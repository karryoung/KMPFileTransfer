package com.kmp.filetransfer.ui

import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ImageInfoDesktopTest {

    @Test
    fun readLocalImageInfo_png_returnsDimensionsSizeAndTimes() {
        val dir = Files.createTempDirectory("img-info-test").toFile()
        try {
            val file = File(dir, "sample.png")
            val image = BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB)
            ImageIO.write(image, "png", file)
            val stamp = 1_600_000_000_000L
            file.setLastModified(stamp)

            val info = assertNotNull(readLocalImageInfo(file.absolutePath))
            assertEquals("sample.png", info.name)
            assertEquals(file.absolutePath, info.path)
            assertEquals(40, info.width)
            assertEquals(30, info.height)
            assertEquals("PNG", info.format)
            assertEquals(file.length(), info.sizeBytes)
            assertEquals(stamp, info.modifiedAt)
            assertNull(info.takenAt)
            assertNull(info.location)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun readLocalImageInfo_missingFile_returnsNull() {
        assertNull(readLocalImageInfo("/tmp/definitely-not-exists-12345.jpg"))
    }

    @Test
    fun exifDateTime_parseAndFormat() {
        val millis = assertNotNull(exifDateTimeToMillis("2024:05:20 14:30:00"))
        assertEquals("2024-05-20 14:30", formatLocalDateTime(millis))
        assertNull(exifDateTimeToMillis("not a date"))
        assertNull(exifDateTimeToMillis("   "))
    }
}
