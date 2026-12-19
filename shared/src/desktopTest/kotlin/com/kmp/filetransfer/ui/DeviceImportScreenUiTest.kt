package com.kmp.filetransfer.ui

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.kmp.filetransfer.model.DevicePhoto
import com.kmp.filetransfer.network.ConnectedDevice
import com.kmp.filetransfer.network.DeviceConnectionManager
import com.kmp.filetransfer.network.DevicePlatform
import kotlin.test.Test
import kotlin.test.assertEquals

/** 可控的 Fake 设备管理器：不访问真实 ADB，记录导入参数 */
private class FakeDeviceConnectionManager(
    private val device: ConnectedDevice,
    private val photos: List<DevicePhoto>,
    private val photoBytes: Map<String, ByteArray> = emptyMap(),
) : DeviceConnectionManager() {
    var importedPhotos: List<DevicePhoto>? = null
    var importedTargetDir: String? = null

    override suspend fun detectDevices(): List<ConnectedDevice> = listOf(device)

    override suspend fun listPhotos(device: ConnectedDevice): List<DevicePhoto> = photos

    override suspend fun readPhotoBytes(
        device: ConnectedDevice,
        photo: DevicePhoto,
        timeoutMs: Long
    ): ByteArray? = photoBytes[photo.devicePath]

    override suspend fun importPhotos(
        device: ConnectedDevice,
        photos: List<DevicePhoto>,
        targetDir: String,
        onProgress: (imported: Int, total: Int, currentFile: String) -> Unit
    ): Int {
        importedPhotos = photos
        importedTargetDir = targetDir
        photos.forEachIndexed { index, photo -> onProgress(index, photos.size, photo.name) }
        return photos.size
    }
}

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.waitForTag(tag: String, timeoutMillis: Long = 5_000) {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (System.currentTimeMillis() < deadline) {
        waitForIdle()
        if (onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()) return
        Thread.sleep(20)
    }
    onNodeWithTag(tag).assertExists()
}

/**
 * 设备照片导入页交互测试（Fake ADB，不触碰真实设备文件）：
 * 1) 默认不选中任何照片，导入按钮提示先点选；
 * 2) 点击照片可选中/取消选中，视觉与语义 selected 同步；
 * 3) 仅导入已选中的照片；全选/取消全选生效。
 */
@OptIn(ExperimentalTestApi::class)
class DeviceImportScreenUiTest {

    private val device = ConnectedDevice(
        id = "test-device",
        name = "Test Phone",
        platform = DevicePlatform.ANDROID,
        adbPath = "adb",
    )

    private val photos = listOf(
        DevicePhoto(
            name = "a.jpg",
            devicePath = "/sdcard/DCIM/Camera/a.jpg",
            size = 100,
            captureTime = 1_700_000_000_000,
        ),
        DevicePhoto(
            name = "b.jpg",
            devicePath = "/sdcard/DCIM/Camera/b.jpg",
            size = 200,
            captureTime = 1_700_000_000_000,
        ),
    )

    @Test
    fun photoSelection_togglesAndImportsOnlySelectedPhotos() = runComposeUiTest {
        val fake = FakeDeviceConnectionManager(device, photos)
        setContent {
            DeviceImportScreen(
                onBack = {},
                connectionManagerOverride = fake,
                directoryPicker = { "/tmp/device-import-out" },
            )
        }

        waitForTag("devicePhoto_a.jpg")
        onNodeWithTag("devicePhoto_b.jpg").assertExists()

        // 默认未选中任何照片
        onNodeWithText("已选 0 / 2 张").assertExists()
        onNodeWithTag("devicePhoto_a.jpg").assertIsNotSelected()
        onNodeWithTag("devicePhoto_b.jpg").assertIsNotSelected()

        // 先选择目标目录；因为还没点选照片，导入按钮仍不可用
        onNodeWithText("选择目录").performClick()
        val dirDeadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < dirDeadline) {
            waitForIdle()
            if (onAllNodesWithText("更改目录").fetchSemanticsNodes().isNotEmpty()) break
            Thread.sleep(20)
        }
        onNodeWithText("更改目录").assertExists()
        onNodeWithText("请先点选要导入的照片").assertExists()

        // 点击照片 a：选中，b 仍为未选中
        onNodeWithTag("devicePhoto_a.jpg").performClick()
        onNodeWithTag("devicePhoto_a.jpg").assertIsSelected()
        onNodeWithTag("devicePhoto_b.jpg").assertIsNotSelected()
        onNodeWithText("已选 1 / 2 张").assertExists()

        // 导入：只传入已选中的 a.jpg
        onNodeWithText("导入已选 1 张照片").performClick()
        val importDeadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < importDeadline && fake.importedPhotos == null) {
            waitForIdle()
            Thread.sleep(20)
        }
        assertEquals(listOf("a.jpg"), fake.importedPhotos?.map { it.name })
        assertEquals("/tmp/device-import-out", fake.importedTargetDir)

        // 再点一次取消选中
        onNodeWithTag("devicePhoto_a.jpg").performClick()
        onNodeWithTag("devicePhoto_a.jpg").assertIsNotSelected()
        onNodeWithText("已选 0 / 2 张").assertExists()
        onNodeWithText("请先点选要导入的照片").assertExists()

        // 全选 / 取消全选
        onNodeWithText("全选").performClick()
        onNodeWithTag("devicePhoto_a.jpg").assertIsSelected()
        onNodeWithTag("devicePhoto_b.jpg").assertIsSelected()
        onNodeWithText("已选 2 / 2 张").assertExists()
        onNodeWithText("导入已选 2 张照片").assertExists()

        onNodeWithText("取消全选").performClick()
        onNodeWithText("已选 0 / 2 张").assertExists()
        onNodeWithText("请先点选要导入的照片").assertExists()
    }
}
