package com.kmp.filetransfer.agent.tools

import com.kmp.filetransfer.DesktopPathGuard
import com.kmp.filetransfer.agent.AgentTool
import com.kmp.filetransfer.agent.ToolContext
import com.kmp.filetransfer.agent.ToolResult
import com.kmp.filetransfer.network.DeviceConnectionManager
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * （仅 Desktop）列出已连接 USB 设备相册中的照片（只读）。
 *
 * 返回的 devicePath 可直接用于 [ImportPhotosTool]。
 */
class ListDevicePhotosTool : AgentTool {
    private val manager = DeviceConnectionManager()

    override val name = "list_device_photos"
    override val description =
        "（仅桌面端可用）列出已连接 USB 设备相册中的照片，按拍摄时间降序。返回文件名、大小、拍摄时间与设备内路径（devicePath），供 import_photos 使用。"
    override val parameters: JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("deviceId", buildJsonObject {
                put("type", "string")
                put("description", "设备 id，来自 detect_usb_devices")
            })
            put("since", buildJsonObject {
                put("type", "number")
                put("description", "仅返回拍摄时间不早于该毫秒时间戳的照片")
            })
            put("limit", buildJsonObject {
                put("type", "number")
                put("description", "最多返回条数，默认 20，上限 50")
            })
        })
        put("required", buildJsonArray {
            add(kotlinx.serialization.json.JsonPrimitive("deviceId"))
        })
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val deviceId = args.stringArg("deviceId")?.takeIf { it.isNotBlank() }
            ?: return ToolResult.error("缺少 deviceId，请先调用 detect_usb_devices。")
        val since = args.longArg("since")
        val limit = (args.longArg("limit") ?: 20L).toInt().coerceIn(1, 50)

        val devices = manager.detectDevices()
        val device = devices.firstOrNull { it.id == deviceId }
            ?: return ToolResult.error(
                "未找到设备 id=$deviceId。当前可用设备："
                    + devices.joinToString("、") { it.id }.ifEmpty { "（无）" }
            )

        return try {
            val all = manager.listPhotos(device)
            val matched = all.filter { since == null || it.captureTime >= since }
            if (matched.isEmpty()) {
                ToolResult.success("设备 ${device.name} 的相册中没有符合条件的照片。")
            } else {
                val shown = matched.take(limit)
                val lines = shown.joinToString("\n") {
                    "- ${it.name} (${it.formattedSize}) 拍摄时间=${it.formattedTime} devicePath=${it.devicePath}"
                }
                val more = if (matched.size > shown.size) "\n（共 ${matched.size} 张，仅显示前 ${shown.size} 张）" else ""
                ToolResult.success("设备 ${device.name} 共 ${matched.size} 张照片：\n$lines$more")
            }
        } catch (e: Exception) {
            ToolResult.error("读取设备相册失败：${e.message}")
        }
    }
}

/**
 * （仅 Desktop）把设备相册照片导入本机目录（危险操作，需用户确认）。
 *
 * 目标目录必须通过 [DesktopPathGuard] 校验（绝对路径且在用户主目录/临时目录/挂载卷内）。
 */
class ImportPhotosTool : AgentTool {
    private val manager = DeviceConnectionManager()

    override val name = "import_photos"
    override val description =
        "（仅桌面端可用）把已连接 USB 设备相册中的照片导入电脑目录，按拍摄日期自动分文件夹。deviceId 来自 detect_usb_devices，photoPaths 来自 list_device_photos 的 devicePath。执行前会请求用户确认。"
    override val requiresConfirmation = true
    override val parameters: JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("deviceId", buildJsonObject {
                put("type", "string")
                put("description", "设备 id，来自 detect_usb_devices")
            })
            put("photoPaths", buildJsonObject {
                put("type", "array")
                put("items", buildJsonObject { put("type", "string") })
                put("description", "照片在设备内的路径列表，来自 list_device_photos 的 devicePath")
            })
            put("targetDir", buildJsonObject {
                put("type", "string")
                put("description", "电脑上的目标目录绝对路径，必须在用户主目录/临时目录/挂载卷内")
            })
        })
        put("required", buildJsonArray {
            add(kotlinx.serialization.json.JsonPrimitive("deviceId"))
            add(kotlinx.serialization.json.JsonPrimitive("photoPaths"))
            add(kotlinx.serialization.json.JsonPrimitive("targetDir"))
        })
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val deviceId = args.stringArg("deviceId")?.takeIf { it.isNotBlank() }
            ?: return ToolResult.error("缺少 deviceId，请先调用 detect_usb_devices。")
        val photoPaths = args.stringListArg("photoPaths")?.filter { it.isNotBlank() }.orEmpty()
        if (photoPaths.isEmpty()) {
            return ToolResult.error("缺少 photoPaths，请先调用 list_device_photos 获取 devicePath。")
        }
        val targetDir = args.stringArg("targetDir")?.takeIf { it.isNotBlank() }
            ?: return ToolResult.error("缺少 targetDir（目标目录绝对路径）。")

        val target = try {
            DesktopPathGuard.validateDirectory(targetDir)
        } catch (e: IllegalArgumentException) {
            return ToolResult.error(e.message ?: "目标目录不合法")
        }

        val devices = manager.detectDevices()
        val device = devices.firstOrNull { it.id == deviceId }
            ?: return ToolResult.error(
                "未找到设备 id=$deviceId。当前可用设备："
                    + devices.joinToString("、") { it.id }.ifEmpty { "（无）" }
            )

        return try {
            val available = manager.listPhotos(device).associateBy { it.devicePath }
            val selected = photoPaths.mapNotNull { available[it] }
            if (selected.size != photoPaths.size) {
                val unknown = photoPaths.filter { it !in available.keys }
                return ToolResult.error("以下照片路径不存在或已变化，已取消导入：${unknown.joinToString("、")}")
            }
            val imported = manager.importPhotos(device, selected, target.path) { done, total, _ ->
                if (total > 0) ctx.onProgress(done.toFloat() / total)
            }
            ToolResult.success(
                "导入完成：成功 $imported / 共 ${selected.size} 张，目标目录 ${target.path}（按拍摄日期分文件夹）。"
            )
        } catch (e: Exception) {
            ToolResult.error("导入失败：${e.message}")
        }
    }
}