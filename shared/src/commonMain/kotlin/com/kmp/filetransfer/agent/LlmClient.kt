package com.kmp.filetransfer.agent

import com.kmp.filetransfer.agent.dto.ChatMessage
import com.kmp.filetransfer.agent.dto.ChatRequest
import com.kmp.filetransfer.agent.dto.ChatResponse
import com.kmp.filetransfer.agent.dto.ChatStreamChunk
import com.kmp.filetransfer.agent.dto.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json

/**
 * 运行时可切换的模型 provider 配置。
 *
 * 采用 OpenAI 兼容协议，baseUrl 需包含到 /v1 为止的前缀，例如：
 * - DeepSeek：https://api.deepseek.com/v1 ，model=deepseek-chat
 * - 通义千问：https://dashscope.aliyuncs.com/compatible-mode/v1 ，model=qwen-plus
 */
data class AgentConfig(
    val baseUrl: String = "https://api.deepseek.com/v1",
    val model: String = "deepseek-chat",
    val apiKey: String = "",
) {
    /** 本机 / 局域网推理服务（如 Ollama）不要求 apiKey */
    val isLocalEndpoint: Boolean
        get() = isLocalOrLanBaseUrl(baseUrl)

    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && model.isNotBlank() && (apiKey.isNotBlank() || isLocalEndpoint)
}

/** 判断 baseUrl 是否指向本机或局域网地址（localhost / 回环 / 私有网段 / .local / IPv6 回环） */
fun isLocalOrLanBaseUrl(baseUrl: String): Boolean {
    val raw = baseUrl.trim().lowercase()
    if (raw.isEmpty()) return false
    val withoutScheme = raw.substringAfter("://", raw)
    val authority = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    val host = if (authority.startsWith("[")) {
        authority.substringAfter('[').substringBefore(']')
    } else {
        authority.substringBefore(':')
    }
    if (host.isEmpty()) return false
    if (host == "localhost" || host == "::1" || host.endsWith(".local")) return true
    val parts = host.split('.')
    if (parts.size != 4 || parts.any { it.toIntOrNull() == null || it.toInt() !in 0..255 }) return false
    val a = parts[0].toInt()
    val b = parts[1].toInt()
    return when (a) {
        127 -> true
        10 -> true
        192 -> b == 168
        172 -> b in 16..31
        169 -> b == 254
        else -> false
    }
}

/** 响应体是否表示「模型不存在/未拉取」 */
internal fun isModelNotFoundBody(body: String): Boolean {
    val lower = body.lowercase()
    if (!lower.contains("model")) return false
    return lower.contains("not found") ||
        lower.contains("try pulling") ||
        lower.contains("does not exist") ||
        lower.contains("not exist") ||
        lower.contains("not_found")
}

/** 流式对话事件 */
sealed interface ChatStreamEvent {
    /** 增量正文（用于打字机效果） */
    data class TextDelta(val text: String) : ChatStreamEvent

    /** 本轮完整响应（含全文与 tool_calls）；正常结束时必然发出一次 */
    data class Completed(val response: ChatResponse) : ChatStreamEvent
}

/** LLM 客户端抽象；更换 provider 不影响编排层 */
interface LlmClient {
    suspend fun chat(messages: List<ChatMessage>, tools: List<ToolSpec>): ChatResponse

    /**
     * 流式对话。默认实现退化为一次性调用 [chat]；
     * 流式实现应逐步 emit [ChatStreamEvent.TextDelta]，最终 emit [ChatStreamEvent.Completed]。
     */
    fun chatStream(messages: List<ChatMessage>, tools: List<ToolSpec>): Flow<ChatStreamEvent> =
        flow { emit(ChatStreamEvent.Completed(chat(messages, tools))) }
}

/**
 * HTTP 非 2xx 响应；message 已转换为面向用户的中文提示（含原始响应片段）。
 */
class LlmHttpException(val status: Int, body: String) : Exception(formatBody(status, body)) {
    companion object {
        private fun formatBody(status: Int, body: String): String = when {
            status == 401 || status == 403 ->
                "API Key 无效或无访问权限（HTTP $status），请检查设置中的 apiKey"
            status == 404 ->
                if (isModelNotFoundBody(body)) {
                    "模型不存在（HTTP 404）：请确认 model 名称正确并已下载/拉取（Ollama 先执行 ollama pull <model>）"
                } else {
                    "接口不存在（HTTP 404），请检查 baseUrl 是否以 /v1 结尾、model 名称是否正确"
                }
            status == 429 ->
                "请求受限或额度不足（HTTP 429）：${body.take(200)}"
            status in 500..599 -> "模型服务端错误（HTTP $status）：${body.take(200)}"
            else -> "LLM 请求失败（HTTP $status）：${body.take(300)}"
        }
    }
}

/** OpenAI 兼容 /chat/completions 实现（Ktor SSE）。手动 JSON 编解码以避免各端协商差异。 */
class OpenAiCompatClient(
    private val http: HttpClient,
    private val configProvider: () -> AgentConfig,
    /** 瞬时错误（429 / 5xx / 网络异常）最大重试次数 */
    private val maxRetries: Int = 2,
    /** 首次重试等待；此后按 2 倍指数退避 */
    private val baseRetryDelayMillis: Long = 800,
) : LlmClient {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    override suspend fun chat(messages: List<ChatMessage>, tools: List<ToolSpec>): ChatResponse {
        var completed: ChatResponse? = null
        chatStream(messages, tools).collect { event ->
            if (event is ChatStreamEvent.Completed) completed = event.response
        }
        return completed ?: throw IllegalStateException("流式响应未收到完成事件")
    }

    override fun chatStream(
        messages: List<ChatMessage>,
        tools: List<ToolSpec>,
    ): Flow<ChatStreamEvent> = flow {
        val cfg = configProvider()
        require(cfg.isConfigured) { "尚未配置模型（需要 baseUrl / model；非本地服务还需 apiKey）" }

        val url = cfg.baseUrl.trimEnd('/') + "/chat/completions"
        val body = json.encodeToString(
            ChatRequest.serializer(),
            ChatRequest(
                model = cfg.model,
                messages = messages,
                tools = tools.ifEmpty { null },
                stream = true,
            ),
        )

        var emittedDelta = false
        var attempt = 0
        while (true) {
            try {
                http.preparePost(url) {
                    if (cfg.apiKey.isNotBlank()) {
                        header(HttpHeaders.Authorization, "Bearer ${cfg.apiKey}")
                    }
                    contentType(ContentType.Application.Json)
                    setBody(body)
                    // 生成长文本可能远超默认 requestTimeout；空闲超时仍由 socketTimeout 兜底
                    timeout {
                        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                        socketTimeoutMillis = 120_000
                    }
                }.execute { response ->
                    val status = response.status.value
                    if (status !in 200..299) {
                        throw LlmHttpException(status, response.bodyAsText())
                    }

                    val channel = response.bodyAsChannel()
                    val acc = StreamAccumulator()
                    while (true) {
                        val line = channel.readUTF8Line() ?: break
                        if (line.isBlank() || !line.startsWith(DATA_PREFIX)) continue
                        val payload = line.removePrefix(DATA_PREFIX).trim()
                        if (payload == DONE_MARKER) break

                        val chunk = runCatching {
                            json.decodeFromString(ChatStreamChunk.serializer(), payload)
                        }.getOrNull() ?: continue

                        val delta = acc.onChunk(chunk)
                        if (delta != null) {
                            emittedDelta = true
                            emit(ChatStreamEvent.TextDelta(delta))
                        }
                    }
                    emit(ChatStreamEvent.Completed(acc.build()))
                }
                return@flow
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 已向 UI 输出过增量时不再重试，避免重复文本；只重试瞬时错误
                if (emittedDelta || attempt >= maxRetries || !isTransient(e)) throw e
                attempt++
                delay(baseRetryDelayMillis * (1L shl (attempt - 1)))
            }
        }
    }

    /** 429 / 5xx / 网络与超时类异常可重试；其余（4xx 配置类错误）直接失败 */
    private fun isTransient(e: Exception): Boolean = when (e) {
        is LlmHttpException -> e.status == 429 || e.status in 500..599
        is CancellationException -> false
        else -> true
    }

    private companion object {
        const val DATA_PREFIX = "data:"
        const val DONE_MARKER = "[DONE]"
    }
}