package com.kmp.filetransfer.agent

/**
 * 常见 OpenAI 兼容 provider 预设。
 *
 * 仅预填 baseUrl 与 model，apiKey 由用户自行填写（本地/局域网推理服务可不填或任意填）。
 * 注意：手机/平板上的 localhost 指向设备自身，连接电脑上的 Ollama 需改用电脑局域网 IP。
 * baseUrl 均需包含到 /v1（或各家兼容前缀）为止，客户端会拼接 /chat/completions。
 */
data class ProviderPreset(
    val name: String,
    val baseUrl: String,
    val model: String,
)

val providerPresets = listOf(
    ProviderPreset("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
    ProviderPreset("通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus"),
    ProviderPreset("智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4-flash"),
    ProviderPreset("Kimi", "https://api.moonshot.cn/v1", "moonshot-v1-8k"),
    ProviderPreset("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
    ProviderPreset("Ollama 本地", "http://localhost:11434/v1", "qwen2.5:7b"),
)