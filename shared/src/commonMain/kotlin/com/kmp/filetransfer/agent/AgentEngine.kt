package com.kmp.filetransfer.agent

import com.kmp.filetransfer.agent.dto.ChatMessage
import com.kmp.filetransfer.agent.dto.ChatResponse
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Agent 编排引擎（function-calling 循环）。
 *
 * 流程：把用户输入与工具 schema 发给模型 → 若返回 tool_calls 则逐个执行并回填结果 →
 * 直到模型给出无工具调用的最终答复，或达到 [maxSteps]。
 *
 * 多轮上下文：跨 [run] 调用保留完整消息历史（user/assistant/tool），支持「它/刚才那个」等指代；
 * 历史按 [maxHistoryChars] 近似字符预算裁剪（只在用户轮次边界整轮丢弃，system 与最近一轮始终保留）；
 * 异常中断（如确认挂起被取消）后自动补齐悬空的 tool_calls 结果，保证下一轮请求消息序列合法。
 *
 * 危险工具（requiresConfirmation）在执行前通过 [ToolContext.requestConfirmation] 触发人在环确认。
 * 引擎不持有任何平台细节，可完全离线单测（配合 FakeLlmClient）。
 */
class AgentEngine(
    private val llm: LlmClient,
    private val registry: ToolRegistry,
    private val ctx: ToolContext,
    private val maxSteps: Int = 12,
    private val maxResultChars: Int = 4000,
    private val maxHistoryChars: Int = 24_000,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val messages = mutableListOf<ChatMessage>()

    /** 执行一轮对话；通过 [emit] 流式回传状态 */
    suspend fun run(userInput: String, emit: (AgentUiState) -> Unit) {
        if (messages.isEmpty()) messages += ChatMessage.system(SYSTEM_PROMPT)
        messages += ChatMessage.user(userInput)
        trimHistory()
        try {
            runLoop(emit)
        } finally {
            repairToolCallTail()
            trimHistory()
        }
    }

    /**
     * 失败后重试当前轮：不重复追加 user 消息，直接以现有历史重跑编排循环。
     * 若失败发生在工具循环中途（历史尾部是 tool 结果），会自然继续而未完成的部分。
     */
    suspend fun retryLast(emit: (AgentUiState) -> Unit) {
        if (messages.isEmpty()) return
        try {
            runLoop(emit)
        } finally {
            repairToolCallTail()
            trimHistory()
        }
    }

    private suspend fun runLoop(emit: (AgentUiState) -> Unit) {
        var step = 0
        val turnImages = mutableListOf<String>()
        while (step < maxSteps) {
            step++
            emit(AgentUiState.Thinking)
            // 最后一步不再提供工具 schema，引导模型基于已有工具结果直接收尾，而不是直接报步数超限
            val allowTools = step < maxSteps

            var response: ChatResponse? = null
            val streamed = StringBuilder()
            try {
                llm.chatStream(messages, if (allowTools) registry.schemas() else emptyList()).collect { event ->
                    when (event) {
                        is ChatStreamEvent.TextDelta -> {
                            streamed.append(event.text)
                            emit(AgentUiState.Streaming(streamed.toString()))
                        }
                        is ChatStreamEvent.Completed -> response = event.response
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emit(AgentUiState.Error("模型调用失败: ${e.message}"))
                return
            }

            val resp = response
            if (resp == null) {
                emit(AgentUiState.Error("模型返回为空"))
                return
            }
            val msg = resp.firstChoiceMessage
            if (msg == null) {
                emit(AgentUiState.Error("模型返回为空"))
                return
            }
            messages += msg

            val calls = msg.toolCalls
            if (calls.isNullOrEmpty()) {
                emit(AgentUiState.Done(msg.content ?: "（模型未返回内容）", images = turnImages.toList()))
                return
            }
            if (!allowTools) {
                // 最后一步已禁用工具仍返回工具调用：按步数超限处理，避免继续执行副作用工具
                emit(AgentUiState.Error("已达最大步数($maxSteps)，请把指令拆得更具体一些"))
                return
            }

            for (call in calls) {
                val toolName = call.function.name
                val tool = registry[toolName]
                if (tool == null) {
                    messages += ChatMessage.toolResult(call.id, "未知工具: $toolName")
                    continue
                }

                val args = parseArgs(call.function.arguments)

                if (tool.requiresConfirmation) {
                    val approved = ctx.requestConfirmation(toolName, args)
                    if (!approved) {
                        messages += ChatMessage.toolResult(call.id, "用户取消了该操作")
                        continue
                    }
                }

                emit(AgentUiState.ExecutingTool(toolName))
                val result = try {
                    tool.execute(args, ctx)
                } catch (e: Exception) {
                    ToolResult.error("执行异常: ${e.message}")
                }
                messages += ChatMessage.toolResult(call.id, result.content.take(maxResultChars))
                result.imagePaths.forEach { path ->
                    if (path.isNotBlank() && path !in turnImages) turnImages += path
                }
            }
        }

        emit(AgentUiState.Error("已达最大步数($maxSteps)，请把指令拆得更具体一些"))
    }

    /** 清空多轮上下文 */
    fun reset() {
        messages.clear()
    }

    /**
     * 按 [maxHistoryChars] 近似预算丢弃最旧的整轮对话。
     *
     * 只在 `user` 消息（轮次边界）处切割，确保 assistant(tool_calls)→tool 配对不被拆散；
     * system 提示与最近一轮始终保留（单轮本身超预算时不裁剪，交由 maxResultChars 兜底）。
     */
    private fun trimHistory() {
        if (messages.size <= 2) return
        var total = messages.sumOf(::estimateChars)
        if (total <= maxHistoryChars) return

        val turnStarts = messages.indices.filter { it > 0 && messages[it].role == "user" }
        if (turnStarts.size <= 1) return

        val firstTurn = turnStarts.first()
        var cut = firstTurn
        for (i in 0 until turnStarts.lastIndex) {
            if (total <= maxHistoryChars) break
            val turnStart = turnStarts[i]
            val nextStart = turnStarts[i + 1]
            total -= messages.subList(turnStart, nextStart).sumOf(::estimateChars)
            cut = nextStart
        }
        if (cut > firstTurn) messages.subList(firstTurn, cut).clear()
    }

    /**
     * 修复异常中断留下的悬空 tool_calls。
     *
     * 若历史尾部是 assistant(tool_calls) 且部分调用没有对应 tool 消息（如确认挂起被取消），
     * 补齐「已中断」占位结果，避免下一轮请求因缺失 tool 响应被 OpenAI 兼容端点拒绝。
     */
    private fun repairToolCallTail() {
        val lastAssistant = messages.indexOfLast { it.role == "assistant" }
        if (lastAssistant < 0) return
        val tail = messages.subList(lastAssistant + 1, messages.size)
        if (tail.any { it.role != "tool" }) return
        val calls = messages[lastAssistant].toolCalls.orEmpty()
        if (calls.isEmpty()) return
        val answered = tail.mapNotNull { it.toolCallId }.toSet()
        for (call in calls) {
            if (call.id !in answered) {
                messages += ChatMessage.toolResult(call.id, "（本轮已中断，该工具未执行）")
            }
        }
    }

    /** 字符数近似估算（中文≈1 字符/token、英文≈4 字符/token，作为预算代理足够） */
    private fun estimateChars(m: ChatMessage): Int {
        var n = (m.content?.length ?: 0) + (m.name?.length ?: 0) + 16
        m.toolCalls?.forEach {
            n += it.id.length + it.function.name.length + it.function.arguments.length
        }
        return n
    }

    private fun parseArgs(raw: String): JsonObject {
        if (raw.isBlank()) return JsonObject(emptyMap())
        return try {
            json.parseToJsonElement(raw) as? JsonObject ?: JsonObject(emptyMap())
        } catch (e: Exception) {
            JsonObject(emptyMap())
        }
    }

    companion object {
        val SYSTEM_PROMPT = """
            你是「KMP 文件传输」应用内置的智能助手。你只能通过给定的工具来查询设备、文件与相册，并完成传输/导入等操作。
            纪律：
            1. 只能调用提供的工具，禁止编造设备 id、文件路径或照片路径；这些值必须来自前序工具的返回结果。
            2. 涉及发送文件、导入照片等有副作用的操作，系统会在执行前请求用户确认，你无需自行确认。
            3. 先查询、后动作；信息不足时先调用只读工具补齐再决定下一步。
            4. 无法完成时用中文清楚说明原因，不要反复做无意义的尝试。
            5. 用户要按内容找照片/文件（如“找海边的照片”“找含发票的 PDF”）时：先调用 semantic_search；
               若提示尚未建立索引，先调用 build_content_index 再检索；命中路径可传给 send_files_to_peer（发送前系统会请求用户确认）。
               build_content_index 会复用本地持久化索引做增量比对，只识别新增/修改的文件，可放心在新增相册照片后重复调用，
               不需要清空或重建已有索引；移动端相册照片先用 list_device_photos 导出，再对导出目录做增量索引。
               用户用季节/氛围/主题词（如“春天”“秋天”“冬天”“樱花”）检索时，要拆成具体画面线索（花/植物/花瓣、落叶、雪等）
               再调用 semantic_search，并结合文件名/拍摄时间筛选；语音转写可能有同音错词（如“葱樱花”→“樱花”），
               可尝试纠错或提取其中的关键词重新检索，不要直接放弃。
            6. 多个互不依赖的工具调用（如同时查询设备和相册）尽量在同一个回复里一起发起，减少往返轮次；达到目标后立即给出最终答复，不要无意义地重复调用工具。
        """.trimIndent()
    }
}
