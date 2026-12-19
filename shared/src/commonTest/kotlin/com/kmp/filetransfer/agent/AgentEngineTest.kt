package com.kmp.filetransfer.agent

import com.kmp.filetransfer.agent.dto.ChatMessage
import com.kmp.filetransfer.agent.dto.ChatResponse
import com.kmp.filetransfer.agent.dto.Choice
import com.kmp.filetransfer.agent.dto.FunctionCall
import com.kmp.filetransfer.agent.dto.ToolCall
import com.kmp.filetransfer.agent.dto.ToolSpec
import com.kmp.filetransfer.model.DevicePeer
import com.kmp.filetransfer.model.TransferFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 可编程的假 LLM：按序返回预设响应，耗尽后重复最后一个（用于制造死循环）。 */
private class FakeLlmClient(private val responses: List<ChatResponse>) : LlmClient {
    var callCount = 0
        private set

    override suspend fun chat(messages: List<ChatMessage>, tools: List<ToolSpec>): ChatResponse {
        val r = responses[callCount.coerceAtMost(responses.lastIndex)]
        callCount++
        return r
    }
}

/** 记录每次请求消息的假 LLM：用于断言多轮上下文内容 */
private class ScriptedLlmClient(private val responses: List<ChatResponse>) : LlmClient {
    val requests = mutableListOf<List<ChatMessage>>()

    override suspend fun chat(messages: List<ChatMessage>, tools: List<ToolSpec>): ChatResponse {
        requests += messages.toList()
        return responses[(requests.size - 1).coerceAtMost(responses.lastIndex)]
    }
}

private class FakeDataSource(
    override val discoveredPeers: List<DevicePeer> = emptyList(),
    override val receivedFiles: List<TransferFile> = emptyList(),
) : AgentDataSource {
    override val storageDirectory: String = "/tmp/storage"
    override fun fileInfo(path: String): TransferFile? = null
    override suspend fun listLocalFiles(
        dir: String,
        extensions: List<String>?,
        since: Long?,
        limit: Int
    ): List<TransferFile> = emptyList()

    override suspend fun sendFiles(
        peerId: String,
        files: List<TransferFile>,
        onProgress: (Float) -> Unit
    ): String = "ok"
}

/** 流式 Fake：逐段下发 TextDelta，最后给完整响应 */
private class FakeStreamingLlmClient(
    private val deltas: List<String>,
    private val final: ChatResponse,
) : LlmClient {
    override suspend fun chat(messages: List<ChatMessage>, tools: List<ToolSpec>): ChatResponse = final

    override fun chatStream(messages: List<ChatMessage>, tools: List<ToolSpec>): Flow<ChatStreamEvent> = flow {
        deltas.forEach { emit(ChatStreamEvent.TextDelta(it)) }
        emit(ChatStreamEvent.Completed(final))
    }
}

/** 前 [failures] 次调用抛网络异常，之后返回固定成功响应；记录每次请求消息 */
private class FlakyLlmClient(
    private val failures: Int,
    private val success: ChatResponse,
) : LlmClient {
    val requests = mutableListOf<List<ChatMessage>>()

    override suspend fun chat(messages: List<ChatMessage>, tools: List<ToolSpec>): ChatResponse = success

    override fun chatStream(messages: List<ChatMessage>, tools: List<ToolSpec>): Flow<ChatStreamEvent> = flow {
        requests += messages.toList()
        if (requests.size <= failures) throw RuntimeException("网络中断")
        emit(ChatStreamEvent.Completed(success))
    }
}

/** 始终以取消结束的 LLM（模拟页面销毁/用户中断） */
private class CancellingLlmClient : LlmClient {
    override suspend fun chat(messages: List<ChatMessage>, tools: List<ToolSpec>): ChatResponse =
        throw CancellationException("cancelled")

    override fun chatStream(messages: List<ChatMessage>, tools: List<ToolSpec>): Flow<ChatStreamEvent> =
        flow { throw CancellationException("cancelled") }
}

private class EchoTool : AgentTool {
    var executedWith: String? = null
    override val name = "echo"
    override val description = "回显参数 text"
    override val parameters: JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { })
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val t = (args["text"] as? JsonPrimitive)?.content ?: ""
        executedWith = t
        return ToolResult.success("echo:$t")
    }
}

private class ConfirmTool : AgentTool {
    var executed = false
    override val name = "do_destructive"
    override val description = "危险操作"
    override val parameters: JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { })
    }
    override val requiresConfirmation = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        executed = true
        return ToolResult.success("done")
    }
}

private fun toolCallResponse(name: String, argsJson: String, id: String = "c1") =
    ChatResponse(
        choices = listOf(
            Choice(
                message = ChatMessage(
                    role = "assistant",
                    content = null,
                    toolCalls = listOf(ToolCall(id = id, function = FunctionCall(name = name, arguments = argsJson))),
                )
            )
        )
    )

private fun textResponse(text: String) =
    ChatResponse(choices = listOf(Choice(message = ChatMessage.assistant(text))))

class AgentEngineTest {

    private fun ctx(confirm: Boolean = true) = ToolContext(
        dataSource = FakeDataSource(),
        requestConfirmation = { _, _ -> confirm },
    )

    @Test
    fun finalAnswerWithoutTools_emitsDone() = runTest {
        val engine = AgentEngine(
            llm = FakeLlmClient(listOf(textResponse("有 2 台设备"))),
            registry = ToolRegistry(listOf(EchoTool())),
            ctx = ctx(),
        )
        val emitted = mutableListOf<AgentUiState>()
        engine.run("局域网有哪些设备") { emitted.add(it) }

        val last = emitted.last()
        assertTrue(last is AgentUiState.Done)
        assertEquals("有 2 台设备", (last as AgentUiState.Done).text)
    }

    @Test
    fun toolCall_executesToolThenDone() = runTest {
        val tool = EchoTool()
        val engine = AgentEngine(
            llm = FakeLlmClient(listOf(toolCallResponse("echo", "{\"text\":\"hello\"}"), textResponse("完成"))),
            registry = ToolRegistry(listOf(tool)),
            ctx = ctx(),
        )
        val emitted = mutableListOf<AgentUiState>()
        engine.run("x") { emitted.add(it) }

        assertEquals("hello", tool.executedWith)
        assertTrue(emitted.any { it is AgentUiState.ExecutingTool && it.name == "echo" })
        assertTrue(emitted.last() is AgentUiState.Done)
        assertTrue((emitted.last() as AgentUiState.Done).images.isEmpty())
    }

    @Test
    fun toolResultImagePaths_areAttachedToDoneAndDeduplicated() = runTest {
        var round = 0
        var toolCallCount = 0
        val imagesTool = object : AgentTool {
            override val name = "semantic_search"
            override val description = "按内容搜图"
            override val parameters: JsonObject = buildJsonObject { put("type", "object") }
            override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
                toolCallCount++
                return ToolResult.success(
                    "找到 2 个",
                    imagePaths = if (toolCallCount == 1) {
                        listOf("/tmp/a.jpg", "/tmp/b.jpg")
                    } else {
                        listOf("/tmp/b.jpg", "/tmp/c.png") // b 与上一轮重复，应去重
                    },
                )
            }
        }
        val responses = listOf(
            toolCallResponse("semantic_search", "{}"),
            toolCallResponse("semantic_search", "{}"),
            textResponse("找到 3 张图片"),
        )
        val engine = AgentEngine(
            llm = object : LlmClient {
                override suspend fun chat(messages: List<ChatMessage>, tools: List<ToolSpec>): ChatResponse =
                    responses[round++.coerceAtMost(responses.lastIndex)]
            },
            registry = ToolRegistry(listOf(imagesTool)),
            ctx = ctx(),
        )
        val emitted = mutableListOf<AgentUiState>()
        engine.run("找海边的照片") { emitted.add(it) }

        val done = emitted.last() as AgentUiState.Done
        assertEquals("找到 3 张图片", done.text)
        assertEquals(listOf("/tmp/a.jpg", "/tmp/b.jpg", "/tmp/c.png"), done.images)
    }

    @Test
    fun confirmationDenied_skipsToolExecution() = runTest {
        val tool = ConfirmTool()
        val engine = AgentEngine(
            llm = FakeLlmClient(listOf(toolCallResponse("do_destructive", "{}"), textResponse("已取消"))),
            registry = ToolRegistry(listOf(tool)),
            ctx = ctx(confirm = false),
        )
        val emitted = mutableListOf<AgentUiState>()
        engine.run("x") { emitted.add(it) }

        assertFalse(tool.executed)
        assertTrue(emitted.last() is AgentUiState.Done)
    }

    @Test
    fun confirmationApproved_executesTool() = runTest {
        val tool = ConfirmTool()
        val engine = AgentEngine(
            llm = FakeLlmClient(listOf(toolCallResponse("do_destructive", "{}"), textResponse("已完成"))),
            registry = ToolRegistry(listOf(tool)),
            ctx = ctx(confirm = true),
        )
        engine.run("x") { }

        assertTrue(tool.executed)
    }

    @Test
    fun unknownTool_isFedBackAndLoopContinues() = runTest {
        val engine = AgentEngine(
            llm = FakeLlmClient(listOf(toolCallResponse("nope", "{}"), textResponse("抱歉，做不到"))),
            registry = ToolRegistry(listOf(EchoTool())),
            ctx = ctx(),
        )
        val emitted = mutableListOf<AgentUiState>()
        engine.run("x") { emitted.add(it) }

        assertTrue(emitted.last() is AgentUiState.Done)
        assertEquals("抱歉，做不到", (emitted.last() as AgentUiState.Done).text)
    }

    @Test
    fun exceedsMaxSteps_emitsError() = runTest {
        val engine = AgentEngine(
            llm = FakeLlmClient(listOf(toolCallResponse("echo", "{\"text\":\"loop\"}"))),
            registry = ToolRegistry(listOf(EchoTool())),
            ctx = ctx(),
            maxSteps = 3,
        )
        val emitted = mutableListOf<AgentUiState>()
        engine.run("x") { emitted.add(it) }

        assertTrue(emitted.last() is AgentUiState.Error)
    }

    @Test
    fun streaming_emitsProgressiveText_thenDone() = runTest {
        val engine = AgentEngine(
            llm = FakeStreamingLlmClient(listOf("你", "好"), textResponse("你好")),
            registry = ToolRegistry(listOf(EchoTool())),
            ctx = ctx(),
        )
        val emitted = mutableListOf<AgentUiState>()
        engine.run("x") { emitted.add(it) }

        val streaming = emitted.filterIsInstance<AgentUiState.Streaming>().map { it.text }
        assertEquals(listOf("你", "你好"), streaming)
        assertEquals("你好", (emitted.last() as AgentUiState.Done).text)
    }

    @Test
    fun secondTurn_includesPreviousExchange() = runTest {
        val llm = ScriptedLlmClient(listOf(textResponse("第一答"), textResponse("第二答")))
        val engine = AgentEngine(llm, ToolRegistry(listOf(EchoTool())), ctx())

        engine.run("第一问") { }
        engine.run("第二问") { }

        val msgs = llm.requests[1]
        assertEquals(listOf("system", "user", "assistant", "user"), msgs.map { it.role })
        assertEquals("第一问", msgs[1].content)
        assertEquals("第一答", msgs[2].content)
        assertEquals("第二问", msgs[3].content)
    }

    @Test
    fun oversizedHistory_dropsOldestTurns_keepsSystemAndCurrentTurn() = runTest {
        val llm = ScriptedLlmClient(
            listOf(textResponse("答一"), textResponse("答二"), textResponse("答三"))
        )
        val engine = AgentEngine(
            llm = llm,
            registry = ToolRegistry(listOf(EchoTool())),
            ctx = ctx(),
            maxHistoryChars = 300,
        )

        engine.run("第一问" + "问".repeat(200)) { }
        engine.run("第二问" + "问".repeat(200)) { }
        engine.run("第三问") { }

        val msgs = llm.requests.last()
        assertEquals(listOf("system", "user"), msgs.map { it.role })
        assertTrue(msgs[1].content!!.startsWith("第三问"))
    }

    @Test
    fun trimming_dropsWholeTurns_neverLeavesOrphanToolMessages() = runTest {
        val llm = ScriptedLlmClient(
            listOf(
                toolCallResponse("echo", "{\"text\":\"hi\"}"),
                textResponse("已回显"),
                textResponse("二答"),
                textResponse("三答"),
            )
        )
        val engine = AgentEngine(
            llm = llm,
            registry = ToolRegistry(listOf(EchoTool())),
            ctx = ctx(),
            maxHistoryChars = 300,
        )

        engine.run("第一问" + "问".repeat(200)) { }
        engine.run("第二问" + "问".repeat(200)) { }
        engine.run("第三问") { }

        val msgs = llm.requests.last()
        assertEquals("system", msgs.first().role)
        val callIds = msgs.flatMap { it.toolCalls.orEmpty() }.map { it.id }.toSet()
        msgs.filter { it.role == "tool" }.forEach { assertTrue(it.toolCallId in callIds) }
        assertTrue(msgs.none { it.content?.contains("已回显") == true })
    }

    @Test
    fun cancellationMidConfirmation_repairsDanglingToolCallsForNextTurn() = runTest {
        val llm = ScriptedLlmClient(listOf(toolCallResponse("do_destructive", "{}", id = "c1"), textResponse("继续完成")))
        val throwingCtx = ToolContext(
            dataSource = FakeDataSource(),
            requestConfirmation = { _, _ -> throw CancellationException("确认被取消") },
        )
        val engine = AgentEngine(llm, ToolRegistry(listOf(ConfirmTool())), throwingCtx)

        var cancelled = false
        try {
            engine.run("执行危险操作") { }
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)

        engine.run("继续") { }

        val msgs = llm.requests.last()
        val assistantIdx = msgs.indexOfLast { it.role == "assistant" && !it.toolCalls.isNullOrEmpty() }
        assertTrue(assistantIdx >= 0)
        val tail = msgs.drop(assistantIdx + 1)
        assertEquals(listOf("tool", "user"), tail.map { it.role })
        assertEquals("c1", tail[0].toolCallId)
    }

    @Test
    fun llmFailure_thenRetryLast_doesNotDuplicateUserMessage() = runTest {
        val llm = FlakyLlmClient(failures = 1, success = textResponse("恢复了"))
        val engine = AgentEngine(llm, ToolRegistry(listOf(EchoTool())), ctx())

        val emitted = mutableListOf<AgentUiState>()
        engine.run("你好") { emitted.add(it) }
        assertTrue(emitted.last() is AgentUiState.Error)

        emitted.clear()
        engine.retryLast { emitted.add(it) }

        assertEquals("恢复了", (emitted.last() as AgentUiState.Done).text)
        val retryMessages = llm.requests.last()
        assertEquals(listOf("system", "user"), retryMessages.map { it.role })
        assertEquals("你好", retryMessages[1].content)
    }

    @Test
    fun llmCancellation_propagatesInsteadOfErrorState() = runTest {
        val engine = AgentEngine(CancellingLlmClient(), ToolRegistry(listOf(EchoTool())), ctx())
        val emitted = mutableListOf<AgentUiState>()

        assertFailsWith<CancellationException> {
            engine.run("x") { emitted.add(it) }
        }
        assertTrue(emitted.none { it is AgentUiState.Error })
    }

    @Test
    fun lastStep_omitsToolsAndAllowsFinalSummary() = runTest {
        val seenToolCounts = mutableListOf<Int>()
        val llm = object : LlmClient {
            override suspend fun chat(messages: List<ChatMessage>, tools: List<ToolSpec>): ChatResponse =
                textResponse("unused")

            override fun chatStream(messages: List<ChatMessage>, tools: List<ToolSpec>): Flow<ChatStreamEvent> = flow {
                seenToolCounts += tools.size
                if (tools.isNotEmpty()) {
                    emit(ChatStreamEvent.Completed(toolCallResponse("echo", "{\"text\":\"loop\"}")))
                } else {
                    emit(ChatStreamEvent.Completed(textResponse("已达工具上限，已汇总当前结果")))
                }
            }
        }
        val engine = AgentEngine(
            llm = llm,
            registry = ToolRegistry(listOf(EchoTool())),
            ctx = ctx(),
            maxSteps = 3,
        )
        val emitted = mutableListOf<AgentUiState>()
        engine.run("x") { emitted.add(it) }

        assertEquals(3, seenToolCounts.size)
        assertTrue(seenToolCounts[0] > 0 && seenToolCounts[1] > 0)
        assertEquals(0, seenToolCounts.last(), "最后一步应禁用工具以引导模型直接收尾")
        val last = emitted.last()
        assertTrue(last is AgentUiState.Done)
        assertEquals("已达工具上限，已汇总当前结果", (last as AgentUiState.Done).text)
    }
}
