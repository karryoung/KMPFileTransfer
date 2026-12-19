package com.kmp.filetransfer.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImageSortTest {

    private fun info(
        path: String,
        size: Long = 100,
        modified: Long = 1_000,
        taken: Long? = null,
        lat: Double? = null,
        lon: Double? = null,
    ) = LocalImageInfo(
        path = path,
        name = path.substringAfterLast('/'),
        sizeBytes = size,
        modifiedAt = modified,
        takenAt = taken,
        location = if (lat != null && lon != null) ImageGeoPoint(lat, lon) else null,
    )

    @Test
    fun takenTime_sortsNewestFirst_andFallsBackToModifiedTime() {
        val infos = mapOf(
            "/a.jpg" to info("/a.jpg", modified = 1000, taken = 3000),
            "/b.jpg" to info("/b.jpg", modified = 2000, taken = null),
            "/c.jpg" to info("/c.jpg", modified = 500, taken = 4000),
        )
        val paths = listOf("/a.jpg", "/b.jpg", "/c.jpg")
        assertEquals(
            listOf("/c.jpg", "/a.jpg", "/b.jpg"),
            sortImagePaths(paths, infos, ImageSortOption.TakenTime, descending = true),
        )
        assertEquals(
            listOf("/b.jpg", "/a.jpg", "/c.jpg"),
            sortImagePaths(paths, infos, ImageSortOption.TakenTime, descending = false),
        )
    }

    @Test
    fun takenTime_missingMetadataAlwaysLast() {
        val infos = mapOf(
            "/known.jpg" to info("/known.jpg", taken = 1000),
            "/missing.jpg" to info("/missing.jpg", modified = 0, taken = null),
        )
        val paths = listOf("/missing.jpg", "/known.jpg")
        assertEquals(
            listOf("/known.jpg", "/missing.jpg"),
            sortImagePaths(paths, infos, ImageSortOption.TakenTime, descending = true),
        )
        assertEquals(
            listOf("/known.jpg", "/missing.jpg"),
            sortImagePaths(paths, infos, ImageSortOption.TakenTime, descending = false),
        )
    }

    @Test
    fun location_sortsByCoordinates_missingAlwaysLast() {
        val infos = mapOf(
            "/north.jpg" to info("/north.jpg", lat = 39.9, lon = 116.4),
            "/south.jpg" to info("/south.jpg", lat = 31.2, lon = 121.5),
            "/none.jpg" to info("/none.jpg"),
        )
        val paths = listOf("/none.jpg", "/north.jpg", "/south.jpg")
        assertEquals(
            listOf("/south.jpg", "/north.jpg", "/none.jpg"),
            sortImagePaths(paths, infos, ImageSortOption.Location, descending = false),
        )
        assertEquals(
            listOf("/north.jpg", "/south.jpg", "/none.jpg"),
            sortImagePaths(paths, infos, ImageSortOption.Location, descending = true),
        )
    }

    @Test
    fun name_size_modified_supportBothDirections() {
        val infos = mapOf(
            "/p/b.jpg" to info("/p/b.jpg", size = 200, modified = 2000),
            "/p/a.png" to info("/p/a.png", size = 500, modified = 1000),
            "/p/C.jpg" to info("/p/C.jpg", size = 100, modified = 3000),
        )
        val paths = listOf("/p/b.jpg", "/p/a.png", "/p/C.jpg")
        assertEquals(
            listOf("/p/a.png", "/p/b.jpg", "/p/C.jpg"),
            sortImagePaths(paths, infos, ImageSortOption.Name, descending = false),
        )
        assertEquals(
            listOf("/p/C.jpg", "/p/b.jpg", "/p/a.png"),
            sortImagePaths(paths, infos, ImageSortOption.Name, descending = true),
        )
        assertEquals(
            listOf("/p/a.png", "/p/b.jpg", "/p/C.jpg"),
            sortImagePaths(paths, infos, ImageSortOption.Size, descending = true),
        )
        assertEquals(
            listOf("/p/C.jpg", "/p/b.jpg", "/p/a.png"),
            sortImagePaths(paths, infos, ImageSortOption.Size, descending = false),
        )
        assertEquals(
            listOf("/p/C.jpg", "/p/b.jpg", "/p/a.png"),
            sortImagePaths(paths, infos, ImageSortOption.ModifiedTime, descending = true),
        )
    }

    @Test
    fun geoPoint_displayText_formatsHemispheres() {
        assertEquals("31.2304°N, 121.4737°E", ImageGeoPoint(31.2304, 121.4737).displayText)
        assertEquals("33.8688°S, 70.6693°W", ImageGeoPoint(-33.8688, -70.6693).displayText)
    }

    @Test
    fun localImageInfo_sizeAndDimensionsFallbacks() {
        val i = LocalImageInfo("/x/photo.JPG", "photo.JPG", 204_800, 0, width = 1920, height = 1080)
        assertEquals("JPG", i.format)
        assertEquals("200 KB", i.formattedSize)
        assertEquals("1920 × 1080", i.dimensionText)
        val unknown = LocalImageInfo("/x/noext", "noext", 0, 0)
        assertEquals("未知", unknown.format)
        assertEquals("0 B", unknown.formattedSize)
        assertEquals("未知", unknown.dimensionText)
        assertTrue(unknown.location == null)
    }
}
