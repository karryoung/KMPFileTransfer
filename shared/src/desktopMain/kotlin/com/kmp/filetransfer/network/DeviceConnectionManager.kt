package com.kmp.filetransfer.network

import com.kmp.filetransfer.model.DevicePhoto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/**
 * 设备连接管理器 - Desktop 专用
 *
 * 管理通过 USB 连接的 Android/iOS 设备，提供设备检测、照片列表和文件导入功能。
 *
 * ## 工作原理
 *
 * ### Android 设备
 * 通过 ADB (Android Debug Bridge) 与设备通信：
 * 1. `adb devices` 检测已连接设备
 * 2. `adb shell ls` 列出 DCIM 目录中的照片
 * 3. `adb pull` 将照片复制到电脑指定目录
 *
 * 前置条件：
 * - 电脑已安装 ADB（Android SDK Platform Tools）
 * - 设备已开启 USB 调试模式
 * - 已在设备上授权此电脑的调试连接
 *
 * ### iOS 设备
 * 通过 libimobiledevice + pymobiledevice3 与设备通信：
 * 1. `idevice_id -l` 检测已连接设备
 * 2. 通过 pymobiledevice3 的 AFC 服务直接访问 DCIM 目录
 * 3. 通过 AFC 服务下载照片文件到指定目录
 *
 * 前置条件：
 * - 安装 libimobiledevice: `brew install libimobiledevice`
 * - 安装 pymobiledevice3: `python3 -m venv /tmp/pymobiledevice3_venv && /tmp/pymobiledevice3_venv/bin/pip install pymobiledevice3`
 * - 设备已通过 "信任此电脑" 授权
 *
 * ## 扩展指南
 *
 * ### 添加 WiFi 传输支持
 * 修改 [detectDevices] 方法，增加 ADB WiFi 连接：
 * ```kotlin
 * // ADB over WiFi（保持 argv 形式，禁止拼接 shell 字符串）
 * execArgv(listOf("adb", "connect", "$ipAddress:5555"))
 * ```
 *
 * ### 添加视频导入
 * 修改 [listPhotos] 的文件扩展名过滤，添加视频格式：
 * ```kotlin
 * val extensions = setOf("jpg", "jpeg", "png", "gif", "bmp", "webp", "heic",
 *                        "mp4", "mov", "avi", "mkv")
 * ```
 *
 * ### 添加缩略图预览
 * Android 设备可通过 `adb shell content query` 获取 MediaStore 缩略图路径。
 * iOS 可通过 DCIM 目录中的 .AAE 或 TNS 后缀文件获取缩略图。
 *
 * ### 添加增量导入（跳过已导入照片）
 * 在 [importPhotos] 中检查目标文件是否已存在：
 * ```kotlin
 * if (targetFile.exists() && targetFile.length() == photo.size) {
 *     skipped++ // 跳过已导入的照片
 *     continue
 * }
 * ```
 */
open class DeviceConnectionManager {

    /**
     * 检测已连接的 USB 设备
     *
     * 同时检测 Android (ADB) 和 iOS (libimobiledevice) 设备。
     * 返回所有已连接且已授权的设备列表。
     *
     * @return 设备信息列表，包含设备 ID、名称和平台类型
     */
    open suspend fun detectDevices(): List<ConnectedDevice> = withContext(Dispatchers.IO) {
        val devices = mutableListOf<ConnectedDevice>()

        // ===== 检测 Android 设备 (通过 ADB) =====
        try {
            val adbPath = findAdbPath()
            val output = execArgv(listOf(adbPath, "devices"))
            val lines = output.lines().drop(1) // 跳过 "List of devices attached" 标题行

            for (line in lines) {
                if (line.contains("device") && !line.contains("offline")) {
                    val deviceId = line.split("\\s+".toRegex()).first()
                    if (!isValidDeviceId(deviceId)) continue

                    // 获取设备型号名称
                    val model = execArgv(listOf(adbPath, "-s", deviceId, "shell", "getprop ro.product.model"))
                        .trim()
                        .ifEmpty { "Android Device" }

                    devices.add(ConnectedDevice(
                        id = deviceId,
                        name = model,
                        platform = DevicePlatform.ANDROID,
                        adbPath = adbPath
                    ))
                }
            }
        } catch (e: Exception) {
            // ADB 不可用，跳过 Android 设备检测
            println("ADB detection failed: ${e.message}")
        }

        // ===== 检测 iOS 设备 (通过 libimobiledevice) =====
        try {
            val output = execArgv(listOf("idevice_id", "-l"))
            val lines = output.lines().filter { it.isNotBlank() }

            for (line in lines) {
                val deviceId = line.trim()
                if (isValidDeviceId(deviceId)) {
                    // 获取设备名称
                    val name = try {
                        execArgv(listOf("ideviceinfo", "-u", deviceId, "-k", "DeviceName")).trim()
                    } catch (e: Exception) {
                        "iOS Device"
                    }

                    devices.add(ConnectedDevice(
                        id = deviceId,
                        name = name,
                        platform = DevicePlatform.IOS
                    ))
                }
            }
        } catch (e: Exception) {
            // libimobiledevice 不可用，跳过 iOS 设备检测
            println("iOS detection failed: ${e.message}")
        }

        devices
    }

    /**
     * 列出设备相册中的照片
     *
     * 从设备的 DCIM (Digital Camera Images) 目录中扫描所有图片文件。
     * 结果按拍摄时间降序排列（最新的在前）。
     *
     * @param device 已连接的设备
     * @return 照片列表，按时间降序排列
     */
    open suspend fun listPhotos(device: ConnectedDevice): List<DevicePhoto> = withContext(Dispatchers.IO) {
        val photos = mutableListOf<DevicePhoto>()

        when (device.platform) {
            DevicePlatform.ANDROID -> {
                // 通过 ADB 列出 DCIM 目录中的所有文件（图片、视频等）
                val adb = device.adbPath
                // shell 后的整段脚本是常量，不含任何外部拼接值
                val output = execArgv(
                    listOf(adb, "-s", device.id, "shell", "find /sdcard/DCIM/ -type f -printf '%p|%s|%T@\\n' 2>/dev/null")
                )

                // 如果 find -printf 不支持（某些 Android 版本），回退到 stat 批量取时间戳，再回退到 ls -lR
                val lines = if (output.isBlank()) {
                    val statOutput = execArgv(
                        listOf(adb, "-s", device.id, "shell", "stat -c '%n|%s|%Y' /sdcard/DCIM/*/* 2>/dev/null")
                    )
                    if (statOutput.isNotBlank()) {
                        statOutput.lines().filter { it.isNotBlank() }
                    } else {
                        val fallbackOutput = execArgv(
                            listOf(adb, "-s", device.id, "shell", "ls -lR /sdcard/DCIM/ 2>/dev/null")
                        )
                        parseLsOutput(fallbackOutput)
                    }
                } else {
                    output.lines().filter { it.isNotBlank() }
                }

                for (line in lines) {
                    try {
                        val parts = line.split("|")
                        if (parts.size >= 2) {
                            val path = parts[0].trim()
                            val name = path.substringAfterLast('/')
                            // 仅保留图片文件，跳过视频/系统占位文件
                            if (!isImageFile(name)) continue
                            val size = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: 0L
                            // 时间戳（秒 → 毫秒）
                            val time = parts.getOrNull(2)?.trim()
                                ?.split('.')?.first()?.toLongOrNull()
                                ?.times(1000) ?: 0L

                            photos.add(DevicePhoto(
                                name = name,
                                devicePath = path,
                                size = size,
                                captureTime = time
                            ))
                        }
                    } catch (e: Exception) {
                        // 跳过无法解析的行
                    }
                }
            }

            DevicePlatform.IOS -> {
                // iOS: 通过 pymobiledevice3 AFC 服务直接访问 DCIM 目录
                val scriptPath = findIosScriptPath("ios_list_photos.py")
                val pythonPath = findPythonVenvPath()

                println("Listing iOS photos via AFC...")
                val output = execArgv(
                    listOf(pythonPath, scriptPath, device.id),
                    timeoutMs = 120_000
                )

                for (line in output.lines()) {
                    if (line.isBlank() || line.startsWith("#")) continue
                    try {
                        val parts = line.split("|")
                        if (parts.size >= 4) {
                            val devicePath = parts[0].trim()
                            val name = parts[1].trim()
                            if (!isImageFile(name)) continue
                            val size = parts[2].trim().toLongOrNull() ?: 0L
                            val time = parts[3].trim().toLongOrNull() ?: 0L

                            photos.add(DevicePhoto(
                                name = name,
                                devicePath = devicePath,
                                size = size,
                                captureTime = time
                            ))
                        }
                    } catch (_: Exception) {}
                }
                println("Found ${photos.size} iOS photos")
            }
        }

        // 按拍摄时间降序排列（最新的在前）
        photos.sortedByDescending { it.captureTime }
    }

    /**
     * 将照片从设备导入到电脑指定目录
     *
     * 按日期组织文件夹结构：目标目录/yyyy-MM-dd/文件名
     * 支持断点续传（跳过已存在且大小相同的文件）。
     *
     * @param device 已连接的设备
     * @param photos 要导入的照片列表
     * @param targetDir 目标目录路径
     * @param onProgress 进度回调 (已导入数, 总数, 当前文件名)
     * @return 实际导入的文件数量
     */
    open suspend fun importPhotos(
        device: ConnectedDevice,
        photos: List<DevicePhoto>,
        targetDir: String,
        onProgress: (imported: Int, total: Int, currentFile: String) -> Unit = { _, _, _ -> }
    ): Int = withContext(Dispatchers.IO) {
        var importedCount = 0
        val total = photos.size

        photos.forEachIndexed { index, photo ->
            onProgress(index, total, photo.name)

            // 构建目标路径（按日期组织子目录）
            val targetFile = File(targetDir, photo.relativePath)

            // 跳过已存在的文件（增量导入）
            if (targetFile.exists() && targetFile.length() == photo.size && photo.size > 0) {
                importedCount++
                return@forEachIndexed
            }

            // 确保目标目录存在
            targetFile.parentFile?.mkdirs()

            try {
                when (device.platform) {
                    DevicePlatform.ANDROID -> {
                        val adb = device.adbPath
                        execArgv(
                            listOf(adb, "-s", device.id, "pull", photo.devicePath, targetFile.absolutePath),
                            timeoutMs = 60_000
                        )
                    }
                    DevicePlatform.IOS -> {
                        // iOS: 通过 pymobiledevice3 AFC 服务下载照片
                        val scriptPath = findIosScriptPath("ios_download_photo.py")
                        val pythonPath = findPythonVenvPath()
                        execArgv(
                            listOf(pythonPath, scriptPath, photo.devicePath, targetFile.absolutePath, device.id),
                            timeoutMs = 60_000
                        )
                    }
                }
                importedCount++
            } catch (e: Exception) {
                System.err.println("Failed to import ${photo.name}: ${e.message}")
            }
        }

        importedCount
    }

    /**
     * 读取设备照片的原始字节（用于缩略图预览，不写入目标目录）
     *
     * Android 通过 `adb exec-out cat` 直接读取二进制内容；iOS 暂未接入 AFC 读取，返回 null。
     */
    open suspend fun readPhotoBytes(
        device: ConnectedDevice,
        photo: DevicePhoto,
        timeoutMs: Long = 30_000
    ): ByteArray? = withContext(Dispatchers.IO) {
        when (device.platform) {
            DevicePlatform.ANDROID -> runCatching {
                val process = ProcessBuilder(
                    device.adbPath, "-s", device.id, "exec-out", "cat", photo.devicePath
                ).start()
                val bytes = process.inputStream.use { it.readBytes() }
                // 排空 stderr，避免子进程因管道阻塞
                process.errorStream.use { it.readBytes() }
                if (!process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    return@runCatching null
                }
                if (process.exitValue() == 0 && bytes.isNotEmpty()) bytes else null
            }.getOrNull()

            DevicePlatform.IOS -> null
        }
    }

    /**
     * 检查 ADB 是否可用
     */
    suspend fun isAdbAvailable(): Boolean = withContext(Dispatchers.IO) {
        try {
            val adbPath = findAdbPath()
            execArgv(listOf(adbPath, "version"))
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 检查 iOS 工具链是否可用
     */
    suspend fun isIosToolsAvailable(): Boolean = withContext(Dispatchers.IO) {
        try {
            execArgv(listOf("idevice_id", "-l"))
            true
        } catch (e: Exception) {
            false
        }
    }

    // ========== 内部工具方法 ==========

    /**
     * 查找 ADB 可执行文件路径
     *
     * 按优先级搜索：
     * 1. 环境变量 ANDROID_HOME / ANDROID_SDK_ROOT
     * 2. 常见安装路径（macOS、Linux、Windows）
     * 3. 系统 PATH 中的 adb
     */
    private fun findAdbPath(): String {
        // 优先使用环境变量
        val androidHome = System.getenv("ANDROID_HOME")
            ?: System.getenv("ANDROID_SDK_ROOT")
            ?: "${System.getProperty("user.home")}/Library/Android/sdk"

        val adbInSdk = File(androidHome, "platform-tools/adb")
        if (adbInSdk.exists()) return adbInSdk.absolutePath

        // macOS 常见路径
        val macPath = File("/usr/local/bin/adb")
        if (macPath.exists()) return macPath.absolutePath

        // 尝试直接使用 PATH 中的 adb
        return "adb"
    }

    /**
     * 以 argv 数组执行命令（不经 shell，杜绝命令拼接注入）
     *
     * 注意：需要设备端 shell 解释的命令（如 adb shell 后的管道/重定向），
     * 必须把整段脚本作为单个 argv 传入，且脚本内容只能由代码常量构成。
     *
     * @param argv 可执行文件 + 参数
     * @param timeoutMs 超时时间（毫秒），默认 30 秒
     * @return 命令的标准输出内容
     * @throws RuntimeException 命令执行失败或超时
     */
    private fun execArgv(argv: List<String>, timeoutMs: Long = 30_000): String {
        require(argv.isNotEmpty()) { "empty command" }
        val process = ProcessBuilder(argv).start()
        val reader = BufferedReader(InputStreamReader(process.inputStream))
        val errorReader = BufferedReader(InputStreamReader(process.errorStream))

        val output = reader.readText()
        errorReader.readText()

        val completed = process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!completed) {
            process.destroyForcibly()
            throw RuntimeException("Command timed out: ${argv.joinToString(" ")}")
        }

        return output
    }

    /** 设备 id 白名单字符集：序列号 / UDID 均为字母数字与 . _ : - */
    private fun isValidDeviceId(id: String): Boolean =
        id.isNotBlank() && DEVICE_ID_PATTERN.matches(id)

    /**
     * 解析 ls -lR 的输出（ADB find 命令不支持 -printf 时的回退方案）
     */
    internal fun parseLsOutput(lsOutput: String): List<String> {
        val results = mutableListOf<String>()
        var currentDir = ""

        for (line in lsOutput.lines()) {
            when {
                line.endsWith(":") -> {
                    currentDir = line.dropLast(1)
                }
                line.startsWith("-") && line.split("\\s+".toRegex()).size >= 5 -> {
                    val parts = line.split("\\s+".toRegex())
                    val size = parts.getOrNull(4)?.toLongOrNull() ?: 0
                    val name = parts.lastOrNull() ?: continue
                    if (name.contains('.')) {
                        val seconds = parseLsTimestamp(parts.getOrNull(5), parts.getOrNull(6))
                        results.add("$currentDir/$name|$size|$seconds")
                    }
                }
            }
        }
        return results
    }

    /** 解析 `ls -l` 的 "yyyy-MM-dd HH:mm" 时间为 epoch 秒；解析失败返回 0 */
    private fun parseLsTimestamp(date: String?, time: String?): Long {
        if (date.isNullOrBlank() || time.isNullOrBlank()) return 0L
        return runCatching {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                .apply { isLenient = false }
                .parse("$date $time")?.time?.div(1000) ?: 0L
        }.getOrDefault(0L)
    }

    /** 是否图片文件扩展名（仅图片进入相册列表） */
    private fun isImageFile(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

    /**
     * 查找 pymobiledevice3 Python 虚拟环境的 python3 路径
     */
    private fun findPythonVenvPath(): String {
        val venvPath = File("/tmp/pymobiledevice3_venv/bin/python3")
        if (venvPath.exists()) return venvPath.absolutePath
        return "python3"
    }

    /**
     * 查找 iOS 辅助脚本路径
     */
    private fun findIosScriptPath(scriptName: String): String {
        // 优先查找项目目录下的 scripts 文件夹
        val projectScript = File(System.getProperty("user.home"),
            "AndroidStudioProjects/kmpTest/scripts/$scriptName")
        if (projectScript.exists()) return projectScript.absolutePath

        // 查找当前工作目录
        val cwdScript = File("scripts/$scriptName")
        if (cwdScript.exists()) return cwdScript.absolutePath

        return scriptName
    }

    companion object {
        private val DEVICE_ID_PATTERN = Regex("[A-Za-z0-9._:\\-]+")
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "bmp", "webp", "heic", "heif")
    }
}

/**
 * 已连接设备信息
 *
 * @property id 设备唯一标识（ADB 序列号 / iOS UDID）
 * @property name 设备显示名称
 * @property platform 设备平台类型
 * @property adbPath ADB 可执行文件路径（仅 Android 设备有效）
 */
data class ConnectedDevice(
    val id: String,
    val name: String,
    val platform: DevicePlatform,
    val adbPath: String = "adb"
) {
    val displayInfo: String
        get() = "$name (${platform.label}) [$id]"
}

/**
 * 设备平台类型
 */
enum class DevicePlatform(val label: String) {
    ANDROID("Android"),
    IOS("iOS")
}
