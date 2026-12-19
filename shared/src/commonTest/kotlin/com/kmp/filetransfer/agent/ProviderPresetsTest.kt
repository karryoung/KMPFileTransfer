package com.kmp.filetransfer.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProviderPresetsTest {

    @Test
    fun presets_areWellFormedAndUnique() {
        assertTrue(providerPresets.size >= 4)
        assertEquals(providerPresets.size, providerPresets.map { it.name }.distinct().size)
        providerPresets.forEach { p ->
            assertTrue(p.baseUrl.isNotBlank(), "${p.name} baseUrl 为空")
            assertTrue(p.model.isNotBlank(), "${p.name} model 为空")
            assertFalse(p.baseUrl.endsWith("/"), "${p.name} baseUrl 不应以 / 结尾（客户端会拼接 /chat/completions）")
            assertTrue(
                p.baseUrl.startsWith("https://") || p.baseUrl.startsWith("http://localhost"),
                "${p.name} 应使用 https（本地推理服务除外）",
            )
        }
    }

    @Test
    fun deepSeekPreset_matchesDefaultConfig() {
        val preset = providerPresets.first { it.name == "DeepSeek" }
        val defaults = AgentConfig()
        assertEquals(defaults.baseUrl, preset.baseUrl)
        assertEquals(defaults.model, preset.model)
    }

    @Test
    fun localOrLanBaseUrl_isDetected() {
        assertTrue(isLocalOrLanBaseUrl("http://localhost:11434/v1"))
        assertTrue(isLocalOrLanBaseUrl("http://127.0.0.1:11434/v1"))
        assertTrue(isLocalOrLanBaseUrl("http://192.168.1.20:11434/v1"))
        assertTrue(isLocalOrLanBaseUrl("http://10.0.2.2:11434/v1"))
        assertTrue(isLocalOrLanBaseUrl("http://172.20.1.5:11434/v1"))
        assertTrue(isLocalOrLanBaseUrl("http://[::1]:11434/v1"))
        assertTrue(isLocalOrLanBaseUrl("http://my-pc.local:11434/v1"))
        assertFalse(isLocalOrLanBaseUrl("https://api.deepseek.com/v1"))
        assertFalse(isLocalOrLanBaseUrl("http://172.32.0.1:11434/v1"))
        assertFalse(isLocalOrLanBaseUrl(""))
    }

    @Test
    fun agentConfig_localEndpoint_allowsBlankApiKey_remoteRequiresKey() {
        assertTrue(AgentConfig("http://localhost:11434/v1", "qwen2.5:7b", "").isConfigured)
        assertTrue(AgentConfig("http://192.168.1.20:11434/v1", "qwen2.5:7b", "").isConfigured)
        assertFalse(AgentConfig("https://api.deepseek.com/v1", "deepseek-chat", "").isConfigured)
        assertTrue(AgentConfig("https://api.deepseek.com/v1", "deepseek-chat", "sk-x").isConfigured)
    }
}
