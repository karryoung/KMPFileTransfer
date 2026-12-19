package com.kmp.filetransfer.network

import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceConnectionManagerTest {

    @Test
    fun parseLsOutput_extractsPathSizeAndTimestamp() {
        val output = """
            /sdcard/DCIM/Camera:
            total 12345
            -rw-rw---- 1 root sdcard_rw 4283886 2020-09-28 20:11 IMG_20200928_201159.jpg
            -rw-rw---- 1 root sdcard_rw 3423458 2020-09-28 20:26 IMG_20200928_202606.jpg

            /sdcard/DCIM/ScreenRecorder:
            -rw-rw---- 1 root sdcard_rw 100 2020-09-28 20:12 clip.mp4
        """.trimIndent()

        val lines = DeviceConnectionManager().parseLsOutput(output)
        assertEquals(3, lines.size)

        val first = lines.first().split("|")
        assertEquals("/sdcard/DCIM/Camera/IMG_20200928_201159.jpg", first[0])
        assertEquals("4283886", first[1])
        val expectedSeconds = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            .parse("2020-09-28 20:11")!!.time / 1000
        assertEquals(expectedSeconds, first[2].toLong())
    }

    @Test
    fun parseLsOutput_unknownTimeFallsBackToZero() {
        val output = """
            /sdcard/DCIM/Camera:
            -rw-rw---- 1 root sdcard_rw 123  ????-??-?? ??:?? odd.jpg
        """.trimIndent()
        val parts = DeviceConnectionManager().parseLsOutput(output).single().split("|")
        assertEquals("0", parts[2])
    }
}
