package com.kmp.filetransfer.agent

import com.kmp.filetransfer.agent.dto.ChatMessage
import com.kmp.filetransfer.agent.dto.ChatResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * OpenAiCompatClient 的错误恢复单测：
 * 瞬时错误（429/5xx/网络）按退避重试后恢复；配置类错误（401 等）不重试并给出可操作提示；
 * 重试耗尽后抛出的 message 面向用户可读（runTest 虚拟时间自动跳过退避等待）。
 */
class OpenAiCompatClientTest {

    private val sseHeaders = headersOf(HttpHeaders.ContentType, "text/event-stream")

    private fun testConfig() = AgentConfig(
        baseUrl = "https://example.test/v1",
        model = "test-model",
        apiKey = "test-key",
    )

    private fun sseBody(vararg deltas: String): String = buildString {
        deltas.forEach {
            append("data: {\"choices\":[{\"delta\":{\"content\":\"$it\"}}]}\n\n")
        }
        append("data: [DONE]\n\n")
    }

    private fun client(engine: MockEngine) =
        OpenAiCompatClient(HttpClient(engine), configProvider = { testConfig() })

    @Test
    fun rateLimitThenSuccess_isRetriedAndStreamsOnce() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            if (requests == 1) {
                respond("rate limited", HttpStatusCode.TooManyRequests)
            } else {
                respond(sseBody("你好"), HttpStatusCode.OK, sseHeaders)
            }
        }

        val deltas = mutableListOf<String>()
        var completed: ChatResponse? = null
        client(engine).chatStream(listOf(ChatMessage.user("hi")), emptyList()).collect {
            when (it) {
                is ChatStreamEvent.TextDelta -> deltas += it.text
                is ChatStreamEvent.Completed -> completed = it.response
            }
        }

        assertEquals(2, requests)
        assertEquals(listOf("你好"), deltas)
        assertEquals("你好", completed?.firstChoiceMessage?.content)
    }

    @Test
    fun networkFailureThenSuccess_isRetried() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            if (requests == 1) throw RuntimeException("connection reset")
            respond(sseBody("好"), HttpStatusCode.OK, sseHeaders)
        }

        val deltas = mutableListOf<String>()
        client(engine).chatStream(emptyList(), emptyList()).collect {
            if (it is ChatStreamEvent.TextDelta) deltas += it.text
        }

        assertEquals(2, requests)
        assertEquals(listOf("好"), deltas)
    }

    @Test
    fun unauthorized_isNotRetriedAndGivesActionableMessage() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            respond("{\"error\":\"invalid api key\"}", HttpStatusCode.Unauthorized)
        }

        val e = assertFailsWith<LlmHttpException> {
            client(engine).chatStream(emptyList(), emptyList()).collect { }
        }
        assertEquals(401, e.status)
        assertTrue(e.message!!.contains("apiKey"))
        assertEquals(1, requests)
    }

    @Test
    fun serverError_isRetriedUpToLimitThenFailsWithFriendlyMessage() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            respond("boom", HttpStatusCode.InternalServerError)
        }

        val e = assertFailsWith<LlmHttpException> {
            client(engine).chatStream(emptyList(), emptyList()).collect { }
        }
        assertEquals(3, requests) // 1 次原始请求 + maxRetries(2)
        assertTrue(e.message!!.contains("服务端错误"))
    }

    @Test
    fun localOllama_blankKeyOmitsAuth_andMissingModel404MentionsPull() = runTest {
        var authSeen = true
        val engine = MockEngine { request ->
            authSeen = request.headers[HttpHeaders.Authorization] != null
            respond(
                """{"error":{"message":"model \"qwen2.5:7b\" not found, try pulling it first"}}""",
                HttpStatusCode.NotFound,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val local = AgentConfig("http://localhost:11434/v1", "qwen2.5:7b", "")
        val c = OpenAiCompatClient(HttpClient(engine), configProvider = { local }, maxRetries = 0)

        val e = assertFailsWith<LlmHttpException> {
            c.chatStream(emptyList(), emptyList()).collect { }
        }
        assertFalse(authSeen)
        assertTrue(e.message!!.contains("模型不存在") && e.message!!.contains("ollama pull"), "msg=${e.message}")
    }
}
