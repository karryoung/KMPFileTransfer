package com.kmp.filetransfer.agent

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * OpenAiModelValidator 单测（MockEngine，不触网）：
 * /models 命中即通过；列表不含目标 model 或端点不支持 /models 时回退最小对话探测；
 * 401/403 直接提示 apiKey；429/5xx/超时给出中文原因；不重试。
 */
class ModelValidatorTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private fun validator(engine: MockEngine): OpenAiModelValidator =
        OpenAiModelValidator(HttpClient(engine) { install(HttpTimeout) })

    private val base = "https://example.test/v1"
    private val model = "test-model"
    private val key = "sk-test-key"

    @Test
    fun modelsContainsTarget_isValid_withoutProbe() = runTest {
        var requests = 0
        var auth: String? = null
        var path: String? = null
        val engine = MockEngine { request ->
            requests++
            auth = request.headers[HttpHeaders.Authorization]
            path = request.url.encodedPath
            respond(
                """{"object":"list","data":[{"id":"other"},{"id":"test-model"}]}""",
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }
        val result = validator(engine).validate(base, model, key)
        assertEquals(ModelValidationResult.Valid, result)
        assertEquals(1, requests)
        assertEquals("Bearer $key", auth)
        assertEquals("/v1/models", path)
    }

    @Test
    fun modelsListMissingTarget_fallsBackToProbe() = runTest {
        val paths = mutableListOf<String>()
        val engine = MockEngine { request ->
            paths += request.url.encodedPath
            if (request.url.encodedPath.endsWith("/models")) {
                respond("""{"data":[{"id":"other-model"}]}""", HttpStatusCode.OK, jsonHeaders)
            } else {
                // 探测请求体应含 max_tokens=1 且非流式
                val body = (request.body as? TextContent)?.text ?: request.body.toString()
                assertTrue(body.contains("\"max_tokens\":1"))
                assertTrue(body.contains("\"stream\":false"))
                assertTrue(body.contains("\"model\":\"test-model\""))
                respond("""{"choices":[{"message":{"content":"pong"}}]}""", HttpStatusCode.OK, jsonHeaders)
            }
        }
        val result = validator(engine).validate(base, model, key)
        assertEquals(ModelValidationResult.Valid, result)
        assertEquals(listOf("/v1/models", "/v1/chat/completions"), paths)
    }

    @Test
    fun modelsEndpointNotFound_fallsBackToProbe() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            if (requests == 1) {
                respond("not found", HttpStatusCode.NotFound)
            } else {
                respond("""{"choices":[]}""", HttpStatusCode.OK, jsonHeaders)
            }
        }
        val result = validator(engine).validate(base, model, key)
        assertEquals(ModelValidationResult.Valid, result)
        assertEquals(2, requests)
    }

    @Test
    fun probeFailure_reportsModelInvalid() = runTest {
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/models")) {
                respond("""{"data":[{"id":"other"}]}""", HttpStatusCode.OK, jsonHeaders)
            } else {
                respond("""{"error":"model not found"}""", HttpStatusCode.BadRequest, jsonHeaders)
            }
        }
        val result = validator(engine).validate(base, model, key)
        val invalid = assertIs<ModelValidationResult.Invalid>(result)
        assertTrue(invalid.reason.contains("model") && invalid.reason.contains("400"), "reason=${invalid.reason}")
    }

    @Test
    fun unauthorizedKey_invalidWithoutProbe() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            respond("""{"error":"bad key"}""", HttpStatusCode.Unauthorized, jsonHeaders)
        }
        val result = validator(engine).validate(base, model, key)
        val invalid = assertIs<ModelValidationResult.Invalid>(result)
        assertTrue(invalid.reason.contains("API Key 无效"))
        assertEquals(1, requests)
    }

    @Test
    fun serverError_reportsServerError() = runTest {
        val engine = MockEngine {
            respond("upstream down", HttpStatusCode.InternalServerError)
        }
        val result = validator(engine).validate(base, model, key)
        val invalid = assertIs<ModelValidationResult.Invalid>(result)
        assertTrue(invalid.reason.contains("服务端错误") && invalid.reason.contains("500"), "reason=${invalid.reason}")
    }

    @Test
    fun networkException_reportsCannotConnect() = runTest {
        val engine = MockEngine { throw RuntimeException("connection refused") }
        val result = validator(engine).validate(base, model, key)
        val invalid = assertIs<ModelValidationResult.Invalid>(result)
        assertTrue(invalid.reason.contains("无法连接"), "reason=${invalid.reason}")
    }

    @Test
    fun blankBaseOrModel_invalidWithoutRequest() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            respond("{}", HttpStatusCode.OK, jsonHeaders)
        }
        val v = validator(engine)
        assertIs<ModelValidationResult.Invalid>(v.validate("  ", model, key))
        assertIs<ModelValidationResult.Invalid>(v.validate(base, " ", key))
        assertEquals(0, requests)
    }

    @Test
    fun localOllama_blankKey_omitsAuth_and404ModelNotFoundMentionsPull() = runTest {
        val auths = mutableListOf<String?>()
        val engine = MockEngine { request ->
            auths += request.headers[HttpHeaders.Authorization]
            if (request.url.encodedPath.endsWith("/models")) {
                respond("""{"data":[{"id":"other-model"}]}""", HttpStatusCode.OK, jsonHeaders)
            } else {
                respond(
                    """{"error":{"message":"model \"qwen2.5:7b\" not found, try pulling it first"}}""",
                    HttpStatusCode.NotFound,
                    jsonHeaders,
                )
            }
        }
        val result = validator(engine).validate("http://localhost:11434/v1", "qwen2.5:7b", "")
        val invalid = assertIs<ModelValidationResult.Invalid>(result)
        assertTrue(invalid.reason.contains("模型不存在") && invalid.reason.contains("ollama pull"), "reason=${invalid.reason}")
        assertEquals(2, auths.size)
        assertTrue(auths.all { it == null }, "本地服务不应强制携带 Authorization: $auths")
    }
}
