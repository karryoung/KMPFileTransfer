package com.kmp.filetransfer.agent.tools

import com.kmp.filetransfer.agent.AgentTool
import com.kmp.filetransfer.agent.ToolContext
import com.kmp.filetransfer.agent.ToolResult
import com.kmp.filetransfer.network.DeviceConnectionManager
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * （仅 Desktop）检测通过 USB 连接的 Android/iOS 设备（只读）。
 *
 * 包装现有 [DeviceConnectionManager.detectDevices]，返回设备 id/名称/平台，
 * 供后续「导入相册照片」类工具引用。
 */
class DetectUsbDevicesTool : AgentTool {
    private val manager = DeviceConnectionManager()

    override val name = "detect_usb_devices"
    override val description =
        "（仅桌面端可用）检测当前通过 USB 连接的 Android/iOS 设备，返回每台设备的 id、名称与平台类型。用于后续导入设备相册照片。"
    override val parameters: JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { })
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val devices = manager.detectDevices()
        if (devices.isEmpty()) {
            return ToolResult.success("未检测到任何 USB 设备（请确认设备已连接，并已开启 USB 调试/信任此电脑）。")
        }
        val lines = devices.joinToString("\n") {
            "- id=${it.id} 名称=${it.name} 平台=${it.platform.label}"
        }
        return ToolResult.success("检测到 ${devices.size} 台 USB 设备：\n$lines")
    }
}
