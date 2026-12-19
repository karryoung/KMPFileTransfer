package com.kmp.filetransfer.agent

import com.kmp.filetransfer.agent.dto.ChatMessage
import com.kmp.filetransfer.agent.dto.ChatResponse
import com.kmp.filetransfer.agent.dto.ChatStreamChunk
import com.kmp.filetransfer.agent.dto.Choice
import com.kmp.filetransfer.agent.dto.FunctionCall
import com.kmp.filetransfer.agent.dto.ToolCall

/**
 * 把 OpenAI 兼容的 SSE 增量块累积为完整 [ChatResponse]。
 *
 * - 正文：逐块拼接；[onChunk] 返回本次新增文本供 UI 打点
 * - tool_calls：按 `index` 归并，`id`/`name` 取首个非空值，`arguments` 逐片追加
 */
internal class StreamAccumulator {

    private val content = StringBuilder()
    private val calls = mutableMapOf<Int, MutableCall>()

    private class MutableCall {
        var id: String? = null
        var name: String = ""
        val arguments = StringBuilder()
    }

    /** @return 新增的正文增量；本块无正文时返回 null */
    fun onChunk(chunk: ChatStreamChunk): String? {
        val delta = chunk.choices.firstOrNull()?.delta ?: return null

        delta.toolCalls?.forEach { tc ->
            val call = calls.getOrPut(tc.index) { MutableCall() }
            if (call.id == null) tc.id?.let { call.id = it }
            if (call.name.isEmpty()) tc.function?.name?.takeIf { it.isNotEmpty() }?.let { call.name = it }
            tc.function?.arguments?.let { call.arguments.append(it) }
        }

        val text = delta.content
        if (text.isNullOrEmpty()) return null
        content.append(text)
        return text
    }

    fun build(): ChatResponse {
        // 显式循环而非 map + 解构：Kotlin/Native 对嵌套私有类的 lambda 推断会失败
        val toolCalls = mutableListOf<ToolCall>()
        for (index in calls.keys.sorted()) {
            val c = calls.getValue(index)
            toolCalls += ToolCall(
                id = c.id ?: "call_$index",
                function = FunctionCall(name = c.name, arguments = c.arguments.toString()),
            )
        }
        val message = ChatMessage(
            role = "assistant",
            content = content.toString().ifEmpty { null },
            toolCalls = toolCalls.ifEmpty { null },
        )
        return ChatResponse(choices = listOf(Choice(message = message)))
    }
}