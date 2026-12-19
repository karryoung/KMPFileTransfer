package com.kmp.filetransfer.agent.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * OpenAI 兼容 /chat/completions 的消息体。
 *
 * 反序列化时忽略未知字段；序列化时省略 null（explicitNulls=false），
 * 以兼容对 null content 敏感的第三方端点。
 */
@Serializable
data class ChatMessage(
    val role: String,
    val content: String? = null,
    @SerialName("tool_calls") val toolCalls: List<ToolCall>? = null,
    @SerialName("tool_call_id") val toolCallId: String? = null,
    val name: String? = null,
) {
    companion object {
        fun system(text: String) = ChatMessage(role = "system", content = text)
        fun user(text: String) = ChatMessage(role = "user", content = text)
        fun assistant(text: String) = ChatMessage(role = "assistant", content = text)
        fun toolResult(toolCallId: String, content: String) =
            ChatMessage(role = "tool", content = content, toolCallId = toolCallId)
    }
}

@Serializable
data class ToolCall(
    val id: String,
    val type: String = "function",
    val function: FunctionCall,
)

@Serializable
data class FunctionCall(
    val name: String,
    /** 模型返回的 JSON 字符串形式的参数 */
    val arguments: String,
)

/** 提交给模型的工具定义 */
@Serializable
data class ToolSpec(
    val type: String = "function",
    val function: FunctionSpec,
)

@Serializable
data class FunctionSpec(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

@Serializable
data class ChatRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val tools: List<ToolSpec>? = null,
    @SerialName("tool_choice") val toolChoice: String? = "auto",
    val temperature: Double = 0.2,
    val stream: Boolean? = null,
)

@Serializable
data class ChatResponse(
    val choices: List<Choice> = emptyList(),
) {
    val firstChoiceMessage: ChatMessage?
        get() = choices.firstOrNull()?.message
}

@Serializable
data class Choice(
    val message: ChatMessage? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)

// ========== SSE 流式响应（stream=true） ==========

/** 一个 `data:` 事件块；OpenAI 兼容协议下每个块只含增量 */
@Serializable
data class ChatStreamChunk(
    val choices: List<StreamChoice> = emptyList(),
)

@Serializable
data class StreamChoice(
    val delta: StreamDelta? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
data class StreamDelta(
    val content: String? = null,
    @SerialName("tool_calls") val toolCalls: List<StreamToolCallDelta>? = null,
)

/** tool_calls 按 index 分片下发：id/name 通常只在首片，arguments 逐片追加 */
@Serializable
data class StreamToolCallDelta(
    val index: Int = 0,
    val id: String? = null,
    val function: StreamFunctionDelta? = null,
)

@Serializable
data class StreamFunctionDelta(
    val name: String? = null,
    val arguments: String? = null,
)
