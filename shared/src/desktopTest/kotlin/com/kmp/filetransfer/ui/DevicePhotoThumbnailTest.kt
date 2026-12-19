package com.kmp.filetransfer.ui

import androidx.compose.ui.graphics.toPixelMap
import com.kmp.filetransfer.model.DevicePhoto
import com.kmp.filetransfer.network.ConnectedDevice
import com.kmp.filetransfer.network.DeviceConnectionManager
import com.kmp.filetransfer.network.DevicePlatform
import kotlinx.coroutines.test.runTest
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeThumbnailManager(
    private val bytesByPath: Map<String, ByteArray>,
) : DeviceConnectionManager() {
    var readCalls = 0
        private set

    override suspend fun readPhotoBytes(
        device: ConnectedDevice,
        photo: DevicePhoto,
        timeoutMs: Long
    ): ByteArray? {
        readCalls++
        return bytesByPath[photo.devicePath]
    }
}

class DevicePhotoThumbnailTest {

    private fun jpegBytes(width: Int, height: Int, paint: (x: Int, y: Int) -> Color): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until height) {
            for (x in 0 until width) {
                image.setRGB(x, y, paint(x, y).rgb)
            }
        }
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "jpg", out)
        return out.toByteArray()
    }

    /** 在 SOI 之后插入仅含 Orientation 标签的 APP1(Exif) 段 */
    private fun withOrientation(jpeg: ByteArray, orientation: Int): ByteArray {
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
        p16(8, 1)
        p16(10, 0x0112); p16(12, 3); p32(14, 1); p16(18, orientation)
        p32(22, 0)

        val app1Payload = ByteArray(6 + tiff.size)
        "Exif".encodeToByteArray().copyInto(app1Payload, 0)
        tiff.copyInto(app1Payload, 6)
        val segLen = 2 + app1Payload.size
        val header = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE1.toByte(),
            ((segLen shr 8) and 0xFF).toByte(), (segLen and 0xFF).toByte(),
        )
        return header + app1Payload + jpeg.copyOfRange(2, jpeg.size)
    }

    private fun leftRedRightBlue(width: Int, height: Int): ByteArray = jpegBytes(width, height) { x, _ ->
        if (x < width / 2) Color.RED else Color.BLUE
    }

    @Test
    fun decode_rotatesByExifOrientation() {
        val raw = leftRedRightBlue(8, 4)
        assertNull(ExifParser.parseJpeg(raw).orientation.takeIf { it != 0 })

        val rotated = decodeDevicePhotoThumbnail(withOrientation(raw, 6), maxDim = 8)
        assertNotNull(rotated)
        // Orientation=6（顺时针旋转 90°）：8x4 → 4x8
        assertEquals(4, rotated.width)
        assertEquals(8, rotated.height)
        val pixels = rotated.toPixelMap()
        val topLeft = pixels[0, 0]
        val bottomLeft = pixels[0, 7]
        assertTrue(topLeft.red > topLeft.blue + 0.3f, "top-left 应来自原图左侧红色: $topLeft")
        assertTrue(bottomLeft.blue > bottomLeft.red + 0.3f, "bottom-left 应来自原图右侧蓝色: $bottomLeft")
    }

    @Test
    fun decode_keepsDimensionsWithoutOrientation() {
        val bitmap = decodeDevicePhotoThumbnail(leftRedRightBlue(8, 4), maxDim = 8)
        assertNotNull(bitmap)
        assertEquals(8, bitmap.width)
        assertEquals(4, bitmap.height)
    }

    @Test
    fun decode_downsamplesToMaxDim() {
        val bitmap = decodeDevicePhotoThumbnail(leftRedRightBlue(64, 32), maxDim = 16)
        assertNotNull(bitmap)
        assertEquals(16, bitmap.width)
        assertEquals(8, bitmap.height)
    }

    @Test
    fun decode_invalidBytes_returnsNull() {
        assertNull(decodeDevicePhotoThumbnail(ByteArray(0)))
        assertNull(decodeDevicePhotoThumbnail("not an image".encodeToByteArray()))
    }

    @Test
    fun loader_cachesThumbnailAndRemembersFailures() = runTest {
        val device = ConnectedDevice("d1", "Test Phone", DevicePlatform.ANDROID, "adb")
        val okPhoto = DevicePhoto(name = "ok.jpg", devicePath = "/sdcard/DCIM/ok.jpg", size = 10, captureTime = 1)
        val badPhoto = DevicePhoto(name = "bad.jpg", devicePath = "/sdcard/DCIM/bad.jpg", size = 10, captureTime = 1)
        val manager = FakeThumbnailManager(mapOf(okPhoto.devicePath to leftRedRightBlue(8, 4)))
        val loader = DevicePhotoThumbnailLoader(manager, maxDim = 8)

        assertNull(loader.peek(device, okPhoto))
        val first = loader.load(device, okPhoto)
        assertNotNull(first)
        assertEquals(1, manager.readCalls)
        assertNotNull(loader.peek(device, okPhoto))

        // 命中缓存，不再读取设备
        assertNotNull(loader.load(device, okPhoto))
        assertEquals(1, manager.readCalls)

        // 读取失败返回 null，并记住失败项不再重复拉起 adb
        assertNull(loader.load(device, badPhoto))
        assertNull(loader.load(device, badPhoto))
        assertEquals(2, manager.readCalls)
    }
}
