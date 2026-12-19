package com.kmp.filetransfer.agent

import com.kmp.filetransfer.perception.Perception
import kotlinx.serialization.json.JsonObject

/**
 * 工具执行结果；content 会回填给模型（超长由引擎截断）。
 * [imagePaths] 为本机图片路径（如内容检索命中的照片），仅用于在对话流中展示缩略图，不回填给模型。
 */
data class ToolResult(
    val ok: Boolean,
    val content: String,
    val imagePaths: List<String> = emptyList(),
) {
    companion object {
        fun success(content: String, imagePaths: List<String> = emptyList()) = ToolResult(true, content, imagePaths)
        fun error(content: String) = ToolResult(false, content)
    }
}

/**
 * 工具执行上下文。
 *
 * @param dataSource 只读数据源（设备/文件）
 * @param requestConfirmation 危险操作的人在环确认门：挂起直到用户批准/拒绝
 * @param onProgress 进度回调（0.0~1.0）
 * @param perception 感知层（内容分析器 + 本地索引）；为 null 时感知类工具返回未启用提示
 */
class ToolContext(
    val dataSource: AgentDataSource,
    val requestConfirmation: suspend (toolName: String, args: JsonObject) -> Boolean = { _, _ -> true },
    val onProgress: (Float) -> Unit = {},
    val perception: Perception? = null,
)

/**
 * 可被 Agent 调用的工具。
 *
 * [parameters] 为 JSON Schema；[requiresConfirmation] 为 true 时引擎会在执行前触发确认门。
 */
interface AgentTool {
    val name: String
    val description: String
    val parameters: JsonObject
    val requiresConfirmation: Boolean get() = false
    suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult
}
