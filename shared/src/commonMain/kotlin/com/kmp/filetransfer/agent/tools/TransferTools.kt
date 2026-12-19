package com.kmp.filetransfer.agent.tools

import com.kmp.filetransfer.agent.AgentTool
import com.kmp.filetransfer.agent.ToolContext
import com.kmp.filetransfer.agent.ToolResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** 无参数工具的公共 JSON Schema */
internal fun emptyParams(): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", buildJsonObject { })
}

// ========== 参数解析小工具 ==========

internal fun JsonObject.stringArg(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.longArg(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

internal fun JsonObject.stringListArg(key: String): List<String>? =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

private fun stringArraySchema(description: String): JsonObject = buildJsonObject {
    put("type", "array")
    put("items", buildJsonObject { put("type", "string") })
    put("description", description)
}

/** 列出局域网中发现的设备（只读） */
class ListPeersTool : AgentTool {
    override val name = "list_peers"
    override val description =
        "列出当前局域网中发现的所有设备，用于选择文件传输目标。返回每台设备的 id、名称、IP、端口。"
    override val parameters: JsonObject = emptyParams()

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val peers = ctx.dataSource.discoveredPeers
        if (peers.isEmpty()) return ToolResult.success("当前没有发现任何局域网设备。")
        val lines = peers.joinToString("\n") {
            "- id=${it.id} 名称=${it.deviceName} IP=${it.ipAddress} 端口=${it.port}"
        }
        return ToolResult.success("发现 ${peers.size} 台设备：\n$lines")
    }
}

/** 列出本机已接收的文件（只读） */
class ListReceivedFilesTool : AgentTool {
    override val name = "list_received_files"
    override val description =
        "列出本机已接收到的文件（按时间排序，图片在前）。返回文件名、大小与本地路径。"
    override val parameters: JsonObject = emptyParams()

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val files = ctx.dataSource.receivedFiles
        if (files.isEmpty()) return ToolResult.success("尚未接收到任何文件。")
        val shown = files.take(50)
        val lines = shown.joinToString("\n") { "- ${it.name} (${it.formattedSize}) 路径=${it.path}" }
        val more = if (files.size > shown.size) "\n（仅显示前 ${shown.size} 个）" else ""
        return ToolResult.success("已接收 ${files.size} 个文件：\n$lines$more")
    }
}

/** 列出本机目录中的文件（只读） */
class ListLocalFilesTool : AgentTool {
    override val name = "list_local_files"
    override val description =
        "列出本机某个目录下的文件（递归、按修改时间降序），可按扩展名与时间过滤。返回文件名、大小与绝对路径，路径可用于 send_files_to_peer。"
    override val parameters: JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("dir", buildJsonObject {
                put("type", "string")
                put("description", "绝对目录路径；省略时使用应用的接收文件目录")
            })
            put("extensions", stringArraySchema("扩展名过滤（不含点），如 [\"jpg\",\"png\"]；省略表示不过滤"))
            put("since", buildJsonObject {
                put("type", "number")
                put("description", "仅返回修改时间不早于该毫秒时间戳的文件")
            })
            put("limit", buildJsonObject {
                put("type", "number")
                put("description", "最多返回条数，默认 30，上限 200")
            })
        })
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val dir = args.stringArg("dir")?.takeIf { it.isNotBlank() } ?: ctx.dataSource.storageDirectory
        val ext = args.stringListArg("extensions")
        val since = args.longArg("since")
        val limit = (args.longArg("limit") ?: 30L).toInt().coerceIn(1, 200)

        val files = try {
            ctx.dataSource.listLocalFiles(dir, ext, since, limit)
        } catch (e: Exception) {
            return ToolResult.error("读取目录失败：${e.message}")
        }
        if (files.isEmpty()) {
            return ToolResult.success("目录 $dir 下没有找到匹配的文件（目录可能不存在或没有访问权限）。")
        }
        val lines = files.joinToString("\n") {
            "- ${it.name} (${it.formattedSize}) 路径=${it.path}"
        }
        return ToolResult.success("在 $dir 下找到 ${files.size} 个文件：\n$lines")
    }
}

/** 把本地文件发送到局域网设备（危险操作，需用户确认） */
class SendFilesToPeerTool : AgentTool {
    override val name = "send_files_to_peer"
    override val description =
        "把本机文件发送到局域网中的一台设备。peerId 必须来自 list_peers，filePaths 必须来自 list_local_files 或 list_received_files。执行前会请求用户确认。"
    override val requiresConfirmation = true
    override val parameters: JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("peerId", buildJsonObject {
                put("type", "string")
                put("description", "目标设备 id，来自 list_peers 的返回")
            })
            put("filePaths", stringArraySchema("要发送的文件绝对路径列表，来自 list_local_files / list_received_files"))
        })
        put("required", buildJsonArray {
            add(kotlinx.serialization.json.JsonPrimitive("peerId"))
            add(kotlinx.serialization.json.JsonPrimitive("filePaths"))
        })
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val peerId = args.stringArg("peerId")?.takeIf { it.isNotBlank() }
            ?: return ToolResult.error("缺少 peerId，请先调用 list_peers 获取设备 id。")
        val paths = args.stringListArg("filePaths")?.filter { it.isNotBlank() }.orEmpty()
        if (paths.isEmpty()) {
            return ToolResult.error("缺少 filePaths，请先调用 list_local_files 获取要发送的文件路径。")
        }

        val peer = ctx.dataSource.discoveredPeers.firstOrNull { it.id == peerId }
            ?: return ToolResult.error(
                "未找到设备 id=$peerId。当前可用设备："
                    + ctx.dataSource.discoveredPeers.joinToString("、") { it.id }.ifEmpty { "（无）" }
            )

        val missing = mutableListOf<String>()
        val files = paths.mapNotNull { path ->
            val info = ctx.dataSource.fileInfo(path)
            if (info == null) missing += path
            info
        }
        if (missing.isNotEmpty()) {
            return ToolResult.error("以下文件无法访问，已取消整批发送：${missing.joinToString("、")}")
        }

        return try {
            ToolResult.success(ctx.dataSource.sendFiles(peer.id, files) { p -> ctx.onProgress(p) })
        } catch (e: Exception) {
            ToolResult.error("发送失败：${e.message}")
        }
    }
}