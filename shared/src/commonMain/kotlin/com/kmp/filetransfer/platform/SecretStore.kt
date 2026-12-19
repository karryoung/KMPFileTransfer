package com.kmp.filetransfer

/**
 * 轻量键值安全存储，用于持久化 Agent 的 provider 配置（含 apiKey）。
 *
 * 各平台实现：
 * - Android：AndroidKeystore AES/GCM 加密后写入 SharedPreferences
 * - iOS：Keychain（kSecClassGenericPassword）
 * - Desktop：用户目录下 0600 权限的 JSON 文件（~/.kmp-filetransfer/agent-secrets.json）
 */
interface SecretStore {
    fun read(key: String): String?
    fun write(key: String, value: String)
    fun clear(key: String)
}

expect fun createSecretStore(): SecretStore