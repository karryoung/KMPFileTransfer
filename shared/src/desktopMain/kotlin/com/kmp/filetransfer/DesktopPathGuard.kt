package com.kmp.filetransfer

import java.io.File

/**
 * Desktop 路径白名单守卫。
 *
 * Agent 的自然语言参数可能拼出任意路径，读/写前必须限制在用户可控范围内：
 * 用户主目录、系统临时目录、外接卷（/Volumes）。canonicalPath 解析后
 * 可防止 `..` 与符号链接逃逸。
 */
internal object DesktopPathGuard {

    private val allowedRoots: List<File> by lazy {
        listOfNotNull(
            System.getProperty("user.home")?.let(::File),
            System.getProperty("java.io.tmpdir")?.let(::File),
            File("/tmp"),
            File("/Volumes"),
        ).mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
    }

    fun isAllowed(file: File): Boolean {
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return false
        return allowedRoots.any { root ->
            canonical == root || canonical.toPath().startsWith(root.toPath())
        }
    }

    /**
     * 校验目标目录：必须为绝对路径、不含控制字符、canonical 后落在白名单根内。
     *
     * @throws IllegalArgumentException 校验失败（信息可安全展示给用户/模型）
     */
    fun validateDirectory(path: String): File {
        require(path.isNotBlank()) { "目标目录不能为空" }
        require(path.none { it.code < 0x20 }) { "目标目录包含非法控制字符" }
        val file = File(path)
        require(file.isAbsolute) { "目标目录必须是绝对路径: $path" }
        val canonical = runCatching { file.canonicalFile }
            .getOrElse { throw IllegalArgumentException("无法解析目标目录: $path") }
        require(isAllowed(canonical)) { "目标目录不在允许范围（用户主目录/临时目录/挂载卷）内: $path" }
        return canonical
    }
}