package com.kmp.filetransfer

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

actual fun createSecretStore(): SecretStore = DesktopSecretStore()

/**
 * Desktop 端机密存储：`~/.kmp-filetransfer/agent-secrets.json`（目录 0700 / 文件 0600）。
 *
 * JVM 没有通用的系统凭据库访问方式，采用与 `~/.aws/credentials` 等 CLI 工具一致的
 * 用户目录私有文件方案；文件权限在 POSIX 平台（macOS/Linux）生效。
 */
internal class DesktopSecretStore(
    private val file: File = File(System.getProperty("user.home"), ".kmp-filetransfer/agent-secrets.json"),
) : SecretStore {

    private val json = Json { ignoreUnknownKeys = true }

    override fun read(key: String): String? {
        val obj = readAll() ?: return null
        return (obj[key] as? JsonPrimitive)?.contentOrNull
    }

    override fun write(key: String, value: String) {
        val updated = JsonObject((readAll() ?: buildJsonObject { }) + (key to JsonPrimitive(value)))
        file.parentFile?.let { dir ->
            dir.mkdirs()
            restrict(dir, "rwx------")
        }
        file.writeText(json.encodeToString(JsonObject.serializer(), updated))
        restrict(file, "rw-------")
    }

    override fun clear(key: String) {
        val current = readAll() ?: return
        if (key !in current) return
        val updated = JsonObject(current - key)
        file.writeText(json.encodeToString(JsonObject.serializer(), updated))
        restrict(file, "rw-------")
    }

    private fun readAll(): JsonObject? = runCatching {
        if (!file.isFile) null else json.parseToJsonElement(file.readText()) as? JsonObject
    }.getOrNull()

    private fun restrict(target: File, mode: String) {
        runCatching {
            Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString(mode))
        }
    }
}