package com.kmp.filetransfer.agent

import kotlinx.serialization.json.JsonObject

/** Agent 运行状态，驱动 UI 展示 */
sealed interface AgentUiState {
    data object Idle : AgentUiState
    data object Thinking : AgentUiState
    /** 流式输出中的累积正文（打字机效果） */
    data class Streaming(val text: String) : AgentUiState
    /** [progress] 为 0.0~1.0；null 表示该工具不报告进度 */
    data class ExecutingTool(val name: String, val progress: Float? = null) : AgentUiState
    data class AwaitingConfirm(val toolName: String, val args: JsonObject) : AgentUiState
    /** [images] 为本轮工具命中的本机图片路径（用于在对话气泡中直接展示缩略图） */
    data class Done(val text: String, val images: List<String> = emptyList()) : AgentUiState
    data class Error(val message: String) : AgentUiState
}

enum class ChatRole { USER, ASSISTANT, SYSTEM }

/** UI 聊天气泡数据；[images] 非空时在气泡内展示图片缩略图列表 */
data class UiChatMessage(
    val role: ChatRole,
    val text: String,
    val images: List<String> = emptyList(),
)
