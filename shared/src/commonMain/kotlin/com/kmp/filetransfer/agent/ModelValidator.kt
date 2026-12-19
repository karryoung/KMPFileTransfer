package com.kmp.filetransfer.agent

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** 模型可用性验证结果 */
sealed interface ModelValidationResult {
    data object Valid : ModelValidationResult
    data class Invalid(val reason: String) : ModelValidationResult
}

/** 保存前验证模型是否可用（可注入 Fake 做 UI 测试） */
interface ModelValidator {
    suspend fun validate(baseUrl: String, model: String, apiKey: String): ModelValidationResult
}

/**
 * OpenAI 兼容端点的轻量验证器：
 * 1) 优先 GET {baseUrl}/models（不消耗 token），200 且包含目标 model → 通过；
 * 2) 列表不含目标 model 或端点不支持 /models（404/405 等）时，回退到极小对话探测
 *    POST /chat/completions（max_tokens=1，不计入对话历史）；
 * 3) 401/403 直接判定 apiKey 无效；429/5xx/超时给出对应中文原因；不自动重试。
 */
class OpenAiModelValidator(private val http: HttpClient) : ModelValidator {

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun validate(baseUrl: String, model: String, apiKey: String): ModelValidationResult {
        val base = baseUrl.trim().trimEnd('/')
        val target = model.trim()
        val key = apiKey.trim()
        if (base.isEmpty() || target.isEmpty()) {
            return ModelValidationResult.Invalid("请先填写 baseUrl 与 model")
        }
        return try {
            val response = http.get("$base/models") {
                if (key.isNotBlank()) header(HttpHeaders.Authorization, "Bearer $key")
                timeout {
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    requestTimeoutMillis = REQUEST_TIMEOUT_MS
                    socketTimeoutMillis = REQUEST_TIMEOUT_MS
                }
            }
            val status = response.status.value
            val body = response.bodyAsText()
            when {
                status == 200 -> if (containsModel(body, target)) {
                    ModelValidationResult.Valid
                } else {
                    probeChat(base, target, key)
                }
                status == 401 || status == 403 -> invalidKey(status)
                status == 404 || status == 405 -> probeChat(base, target, key)
                status == 429 -> ModelValidationResult.Invalid("请求受限或额度不足（HTTP 429）：${body.take(160)}")
                status in 500..599 -> ModelValidationResult.Invalid("模型服务端错误（HTTP $status）：${body.take(160)}")
                else -> probeChat(base, target, key)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ModelValidationResult.Invalid(networkMessage(e))
        }
    }

    private fun containsModel(body: String, target: String): Boolean = runCatching {
        val data = json.parseToJsonElement(body).jsonObject["data"] as? JsonArray ?: return@runCatching false
        data.any { item ->
            val id = ((item as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
            id == target || id?.removePrefix("models/") == target
        }
    }.getOrDefault(false)

    private suspend fun probeChat(base: String, model: String, apiKey: String): ModelValidationResult {
        val payload = buildJsonObject {
            put("model", model)
            put("max_tokens", 1)
            put("stream", false)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "ping")
                })
            })
        }
        return try {
            val response = http.post("$base/chat/completions") {
                if (apiKey.isNotBlank()) header(HttpHeaders.Authorization, "Bearer $apiKey")
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(JsonObject.serializer(), payload))
                timeout {
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    requestTimeoutMillis = REQUEST_TIMEOUT_MS
                    socketTimeoutMillis = REQUEST_TIMEOUT_MS
                }
            }
            val status = response.status.value
            val body = response.bodyAsText()
            when {
                status in 200..299 -> ModelValidationResult.Valid
                status == 401 || status == 403 -> invalidKey(status)
                status == 404 -> if (isModelNotFoundBody(body)) {
                    ModelValidationResult.Invalid("模型不存在（HTTP 404）：请确认 model 名称正确并已下载/拉取（Ollama 先执行 ollama pull <model>）")
                } else {
                    ModelValidationResult.Invalid("接口不存在（HTTP 404），请检查 baseUrl 是否以 /v1 结尾")
                }
                status == 400 || status == 422 ->
                    ModelValidationResult.Invalid("model 名称或请求参数无效（HTTP $status）：${body.take(160)}")
                status == 429 -> ModelValidationResult.Invalid("请求受限或额度不足（HTTP 429）：${body.take(160)}")
                status in 500..599 -> ModelValidationResult.Invalid("模型服务端错误（HTTP $status）：${body.take(160)}")
                else -> ModelValidationResult.Invalid("模型验证失败（HTTP $status）：${body.take(160)}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ModelValidationResult.Invalid(networkMessage(e))
        }
    }

    private fun invalidKey(status: Int): ModelValidationResult =
        ModelValidationResult.Invalid("API Key 无效或无访问权限（HTTP $status），请检查 apiKey")

    private fun networkMessage(e: Exception): String {
        val name = e::class.simpleName.orEmpty()
        val msg = e.message.orEmpty()
        return if (name.contains("Timeout", ignoreCase = true) ||
            msg.contains("timeout", ignoreCase = true) ||
            msg.contains("timed out", ignoreCase = true)
        ) {
            "连接模型服务超时，请检查网络或 baseUrl"
        } else {
            "无法连接模型服务，请检查 baseUrl 与网络（${msg.take(120)}）"
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000L
        const val REQUEST_TIMEOUT_MS = 8_000L
    }
}
