@file:OptIn(ExperimentalForeignApi::class)

package com.kmp.filetransfer

import com.kmp.filetransfer.model.DevicePeer
import com.kmp.filetransfer.model.TransferFile
import com.kmp.filetransfer.model.TransferState
import kotlinx.cinterop.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.*
import platform.UIKit.UIDevice
import platform.posix.*
// socket/sockaddr_in 位于 posix 包，而 inet_pton/ifaddrs 仅存在于 darwin 包，需要分别导入
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.darwin.inet_ntop
import platform.darwin.inet_pton

/**
 * ========== iOS 平台 actual 实现 ==========
 *
 * 使用 POSIX Socket API (通过 Kotlin/Native cinterop) 实现网络操作。
 * 使用 Foundation Framework 实现文件操作。
 *
 * ## 关键技术点
 * - POSIX Socket: socket(), bind(), listen(), accept(), connect()
 * - 文件操作: NSFileManager, NSDocumentDirectory
 * - 设备信息: NSProcessInfo, getifaddrs()
 *
 * ## 扩展指南
 * - 文件选择: 集成 PHPickerViewController (通过 UIKit cinterop)
 * - 图片 EXIF: 使用 CIImage/CGImageProperties 读取元数据
 * - 后台传输: 使用 NSURLSession background session
 * - 通知: 使用 UNUserNotificationCenter
 */

// ========== 时间获取 ==========

actual fun currentTimeMillis(): Long {
    return (NSDate().timeIntervalSince1970 * 1000).toLong()
}

// ========== 文件发送器 ==========

/**
 * iOS 文件发送器
 * 使用 POSIX Socket 实现 TCP 文件传输
 */
actual class FileSender actual constructor() {

    actual suspend fun sendFile(
        file: TransferFile,
        targetIp: String,
        targetPort: Int,
        onStateChange: (TransferState) -> Unit,
        onProgress: (Float) -> Unit
    ) = withContext(Dispatchers.Default) {
        try {
            onStateChange(TransferState.CONNECTING)

            val platformFileManager = PlatformFileManager()
            val fileData = platformFileManager.readFileBytes(file.path)

            onStateChange(TransferState.TRANSFERRING)

            // 构建文件头: FILE|文件名|大小|时间戳
            val header = "FILE|${file.name}|${fileData.size}|${file.createdAt}\n"
            val headerBytes = header.encodeToByteArray()

            memScoped {
                // 创建 TCP Socket
                val sockFd = socket(AF_INET, SOCK_STREAM, 0)
                if (sockFd < 0) throw Exception("创建 socket 失败（${errnoMessage()}）")

                try {
                    // 配置目标地址
                    val serverAddr = alloc<sockaddr_in>()
                    serverAddr.sin_family = AF_INET.toUByte()
                    serverAddr.sin_port = targetPort.toNetworkUShort()
                    if (inet_pton(AF_INET, targetIp, serverAddr.sin_addr.ptr) != 1) {
                        throw Exception("目标地址无效: $targetIp")
                    }

                    // 连接到目标设备
                    val connectResult = connect(
                        sockFd,
                        serverAddr.ptr.reinterpret(),
                        sizeOf<sockaddr_in>().toUInt()
                    )
                    if (connectResult < 0) {
                        throw Exception("无法连接 $targetIp:$targetPort（${errnoMessage()}）")
                    }

                    // 发送文件头（send 可能部分写入，循环发送直到写完）
                    sendAll(sockFd, headerBytes)

                    // 分块发送文件数据（每块 8KB）
                    val bufferSize = 8192
                    var offset = 0

                    while (offset < fileData.size) {
                        val end = minOf(offset + bufferSize, fileData.size)
                        sendAll(sockFd, fileData, offset, end - offset)
                        offset = end
                        onProgress(offset.toFloat() / fileData.size)
                    }
                } finally {
                    close(sockFd)
                }
            }

            onStateChange(TransferState.COMPLETED)
        } catch (e: Exception) {
            onStateChange(TransferState.FAILED)
            throw e
        }
    }
}

// ========== 文件服务器 ==========

actual class FileServer actual constructor(
    private val port: Int,
    private val onFileReceived: suspend (TransferFile) -> Unit
) {
    private var running = false
    private var serverFd: Int = -1

    actual var isRunning: Boolean = false

    /**
     * 启动 POSIX Socket TCP 服务器
     *
     * 使用 Darwin BSD Socket API：
     * 1. socket() 创建 TCP 套接字
     * 2. setsockopt() 设置端口复用
     * 3. bind() 绑定到指定端口
     * 4. listen() 开始监听
     * 5. accept() 循环接受连接（每个连接交给独立线程处理，与 Android 端对齐）
     *
     * 与 Android 的 ServerSocket 行为对齐：创建/绑定/监听失败时抛出带 errno 说明的异常，
     * 由上层（AppViewModel.startServer）回退「服务器未启动」并提示原因，而不是静默失败。
     */
    actual suspend fun start() {
        if (running) return
        running = true
        isRunning = true

        withContext(Dispatchers.Default) {
            try {
                memScoped {
                    serverFd = socket(AF_INET, SOCK_STREAM, 0)
                    if (serverFd < 0) {
                        throw Exception("创建 socket 失败（${errnoMessage()}）")
                    }

                    val optVal = alloc<IntVar>()
                    optVal.value = 1
                    setsockopt(serverFd, SOL_SOCKET, SO_REUSEADDR, optVal.ptr, sizeOf<IntVar>().toUInt())

                    val serverAddr = alloc<sockaddr_in>()
                    serverAddr.sin_family = AF_INET.toUByte()
                    serverAddr.sin_port = port.toNetworkUShort()
                    serverAddr.sin_addr.s_addr = INADDR_ANY.toBigEndian()

                    val bindResult = bind(
                        serverFd,
                        serverAddr.ptr.reinterpret(),
                        sizeOf<sockaddr_in>().toUInt()
                    )
                    if (bindResult < 0) {
                        throw Exception("绑定端口 $port 失败（${errnoMessage()}）")
                    }

                    val listenResult = listen(serverFd, 8)
                    if (listenResult < 0) {
                        throw Exception("监听端口 $port 失败（${errnoMessage()}）")
                    }
                    iosLog("[FileServer] 开始在 TCP $port 上监听")

                    while (running) {
                        val clientFd = accept(serverFd, null, null)
                        if (clientFd < 0) {
                            if (!running) break
                            val err = errno
                            if (err == EINTR) continue
                            // 非致命错误（如临时资源不足）：短暂退避后继续，避免空转占满 CPU
                            iosLog("[FileServer] accept 失败（${errnoMessage(err)}），稍后重试")
                            usleep(100_000u)
                            continue
                        }
                        // 每个连接独立线程处理，避免慢客户端阻塞后续连接（对齐 Android）
                        NSThread.detachNewThreadWithBlock { handleClient(clientFd) }
                    }
                }
            } catch (e: Exception) {
                running = false
                isRunning = false
                if (serverFd >= 0) { close(serverFd); serverFd = -1 }
                iosLog("[FileServer] 启动失败: ${e.message}")
                throw e
            }
        }
    }

    /**
     * 处理单个客户端连接
     * 读取文件头和数据，保存到本地
     */
    private fun handleClient(clientFd: Int) {
        memScoped {
            try {
                // 读取文件头（逐字节直到换行符）
                val headerBuilder = StringBuilder()
                val byteBuffer = allocArray<UByteVar>(1)
                while (true) {
                    val bytesRead = recv(clientFd, byteBuffer, 1UL, 0)
                    if (bytesRead <= 0) break
                    val ch = byteBuffer[0].toInt().toChar()
                    if (ch == '\n') break
                    headerBuilder.append(ch)
                }

                val header = headerBuilder.toString()
                val parts = header.split("|")
                if (parts.size < 4 || parts[0] != "FILE") { close(clientFd); return }

                val fileName = parts[1]
                val fileSize = parts[2].toLong()
                val createdAt = parts[3].toLong()

                // 读取文件数据
                val fileData = ByteArray(fileSize.toInt())
                var totalRead = 0L
                val bufferSize = 8192
                val buffer = allocArray<UByteVar>(bufferSize)

                while (totalRead < fileSize) {
                    val toRead = minOf(bufferSize.toLong(), fileSize - totalRead)
                    val bytesRead = recv(clientFd, buffer, toRead.toULong(), 0)
                    if (bytesRead <= 0) break
                    for (i in 0 until bytesRead.toInt()) {
                        fileData[(totalRead + i).toInt()] = buffer[i].toByte()
                    }
                    totalRead += bytesRead
                }

                close(clientFd)

                val platformFileManager = PlatformFileManager()
                kotlinx.coroutines.runBlocking {
                    val saved = platformFileManager.saveReceivedFile(fileName, fileData, createdAt)
                    onFileReceived(saved)
                }
            } catch (e: Exception) {
                iosLog("[FileServer] 处理连接失败: ${e.message}")
                close(clientFd)
            }
        }
    }

    actual fun stop() {
        running = false; isRunning = false
        if (serverFd >= 0) { close(serverFd); serverFd = -1 }
    }
}

// ========== 设备发现 ==========

actual class PeerDiscovery actual constructor(
    private val deviceName: String,
    private val localPort: Int,
    private val onPeerDiscovered: (DevicePeer) -> Unit,
    private val onPeerLost: (DevicePeer) -> Unit
) {
    private var running = false
    private var broadcastFd: Int = -1
    private var listenFd: Int = -1
    private val discoveredPeers = mutableMapOf<String, DevicePeer>()

    companion object {
        const val BROADCAST_PORT = 9528
        const val BROADCAST_INTERVAL_MS = 3000L
    }

    actual suspend fun start() {
        if (running) return
        running = true

        val platformFileManager = PlatformFileManager()
        val localIp = platformFileManager.getLocalIpAddress()

        withContext(Dispatchers.Default) {
            // 广播线程
            NSThread.detachNewThreadWithBlock {
                memScoped {
                    broadcastFd = socket(AF_INET, SOCK_DGRAM, 0)
                    if (broadcastFd < 0) {
                        iosLog("[PeerDiscovery] 创建广播 socket 失败（${errnoMessage()}）")
                        return@detachNewThreadWithBlock
                    }

                    val broadcast = alloc<IntVar>()
                    broadcast.value = 1
                    setsockopt(broadcastFd, SOL_SOCKET, SO_BROADCAST, broadcast.ptr, sizeOf<IntVar>().toUInt())

                    var loggedSendError = false
                    while (running) {
                        val message = "PEER|$deviceName|$localIp|$localPort"
                        val data = message.encodeToByteArray()

                        val destAddr = alloc<sockaddr_in>()
                        destAddr.sin_family = AF_INET.toUByte()
                        destAddr.sin_port = BROADCAST_PORT.toNetworkUShort()
                        destAddr.sin_addr.s_addr = INADDR_BROADCAST.toBigEndian()

                        val sent = data.usePinned { pinned ->
                            sendto(
                                broadcastFd, pinned.addressOf(0), data.size.toULong(), 0,
                                destAddr.ptr.reinterpret(),
                                sizeOf<sockaddr_in>().toUInt()
                            )
                        }
                        if (sent < 0) {
                            // 失败只打印一次，避免每 3 秒刷屏；恢复后重置
                            if (!loggedSendError) {
                                iosLog("[PeerDiscovery] 广播发送失败（${errnoMessage()}）")
                                loggedSendError = true
                            }
                        } else {
                            loggedSendError = false
                        }

                        NSThread.sleepForTimeInterval(BROADCAST_INTERVAL_MS / 1000.0)
                    }
                }
            }

            // 监听线程
            NSThread.detachNewThreadWithBlock {
                memScoped {
                    listenFd = socket(AF_INET, SOCK_DGRAM, 0)
                    if (listenFd < 0) {
                        iosLog("[PeerDiscovery] 创建监听 socket 失败（${errnoMessage()}）")
                        return@detachNewThreadWithBlock
                    }

                    val optVal = alloc<IntVar>()
                    optVal.value = 1
                    setsockopt(listenFd, SOL_SOCKET, SO_REUSEADDR, optVal.ptr, sizeOf<IntVar>().toUInt())

                    val listenAddr = alloc<sockaddr_in>()
                    listenAddr.sin_family = AF_INET.toUByte()
                    listenAddr.sin_port = BROADCAST_PORT.toNetworkUShort()
                    listenAddr.sin_addr.s_addr = INADDR_ANY.toBigEndian()
                    val bindResult = bind(listenFd, listenAddr.ptr.reinterpret(), sizeOf<sockaddr_in>().toUInt())
                    if (bindResult < 0) {
                        iosLog("[PeerDiscovery] 绑定 UDP $BROADCAST_PORT 失败（${errnoMessage()}）")
                        close(listenFd)
                        listenFd = -1
                        return@detachNewThreadWithBlock
                    }
                    iosLog("[PeerDiscovery] 开始在 UDP $BROADCAST_PORT 上监听")

                    val buffer = allocArray<UByteVar>(1024)
                    while (running) {
                        val bytesRead = recv(listenFd, buffer, 1024UL, 0).toInt()
                        if (bytesRead > 0) {
                            val messageBytes = ByteArray(bytesRead)
                            for (i in 0 until bytesRead) messageBytes[i] = buffer[i].toByte()
                            val message = messageBytes.decodeToString()
                            val parts = message.split("|")
                            if (parts.size >= 4 && parts[0] == "PEER") {
                                val peer = DevicePeer(
                                    deviceName = parts[1], ipAddress = parts[2],
                                    port = parts[3].toInt(), lastSeen = currentTimeMillis()
                                )
                                if (peer.ipAddress != localIp) {
                                    discoveredPeers[peer.id] = peer
                                    onPeerDiscovered(peer)
                                }
                            }
                        } else if (bytesRead < 0) {
                            val err = errno
                            if (err == EINTR) continue
                            if (!running) break
                            iosLog("[PeerDiscovery] 监听 socket 接收失败（${errnoMessage(err)}），退出监听")
                            break
                        }
                    }
                }
            }
        }
    }

    actual fun stop() {
        running = false
        if (broadcastFd >= 0) { close(broadcastFd); broadcastFd = -1 }
        if (listenFd >= 0) { close(listenFd); listenFd = -1 }
    }

    actual fun getDiscoveredPeers(): List<DevicePeer> = discoveredPeers.values.toList()
}

// ========== 文件管理 ==========

actual class PlatformFileManager actual constructor() {

    /**
     * iOS 文件选择：通过系统文档选择器由用户明确挑选要发送的文件。
     * 选择结果先拷贝到应用沙盒临时目录，返回的 path 为沙盒内文件路径，
     * 避免外部安全作用域 URL 过期后无法读取。取消或未选返回空列表。
     */
    actual suspend fun pickFiles(): List<TransferFile> {
        val urls = IosDocumentPicker.pick()
        if (urls.isEmpty()) return emptyList()
        return withContext(Dispatchers.Default) {
            urls.mapNotNull { url -> copyPickedUrlToSandbox(url) }
        }
    }

    private fun copyPickedUrlToSandbox(url: NSURL): TransferFile? {
        val fileManager = NSFileManager.defaultManager
        val sourcePath = url.path ?: return null
        val fileName = url.lastPathComponent?.takeIf { it.isNotBlank() }
            ?: sourcePath.substringAfterLast('/')
        val accessing = url.startAccessingSecurityScopedResource()
        try {
            val destDir = NSTemporaryDirectory().trimEnd('/') + "/picked_files/" + NSUUID().UUIDString
            fileManager.createDirectoryAtPath(destDir, withIntermediateDirectories = true, attributes = null, error = null)
            val destPath = "$destDir/$fileName"
            if (fileManager.fileExistsAtPath(destPath)) {
                fileManager.removeItemAtPath(destPath, error = null)
            }
            val copied = fileManager.copyItemAtPath(sourcePath, toPath = destPath, error = null)
            if (!copied) return null
            val attrs = fileManager.attributesOfItemAtPath(destPath, null)
            val size = (attrs?.get("NSFileSize") as? NSNumber)?.longValue ?: 0L
            val created = (attrs?.get("NSFileCreationDate") as? NSDate)
                ?.timeIntervalSince1970?.times(1000)?.toLong() ?: currentTimeMillis()
            return TransferFile(name = fileName, path = destPath, size = size, createdAt = created)
        } finally {
            if (accessing) url.stopAccessingSecurityScopedResource()
        }
    }

    actual suspend fun saveReceivedFile(fileName: String, data: ByteArray, createdAt: Long): TransferFile {
        val storageDir = getStorageDirectory()
        val fileManager = NSFileManager.defaultManager
        fileManager.createDirectoryAtPath(storageDir, withIntermediateDirectories = true, attributes = null, error = null)
        val filePath = "$storageDir/$fileName"

        val nsData = if (data.isEmpty()) NSData() else data.usePinned { pinned ->
            NSData.dataWithBytes(pinned.addressOf(0), data.size.toULong())
        }
        nsData.writeToFile(filePath, atomically = true)

        return TransferFile(name = fileName, path = filePath, size = data.size.toLong(), createdAt = createdAt, isReceived = true)
    }

    actual fun getFileCreatedAt(filePath: String): Long {
        val fileManager = NSFileManager.defaultManager
        val attrs = fileManager.attributesOfItemAtPath(filePath, null)
        val date = attrs?.get("NSFileCreationDate") as? NSDate
        return if (date != null) (date.timeIntervalSince1970 * 1000).toLong() else currentTimeMillis()
    }

    actual suspend fun readFileBytes(filePath: String): ByteArray {
        val nsData = NSData.dataWithContentsOfFile(filePath)
            ?: error("无法读取文件: $filePath")
        val size = nsData.length.toInt()
        val bytes = ByteArray(size)
        if (size > 0) memcpy(bytes.refTo(0), nsData.bytes, nsData.length)
        return bytes
    }

    actual suspend fun listFiles(
        dir: String,
        extensions: List<String>?,
        since: Long?,
        limit: Int
    ): List<TransferFile> {
        // 与 Android 对齐：目录为空时默认列出接收目录，并递归子目录（最多 6 层）
        val rootPath = dir.ifBlank { getStorageDirectory() }
        val fileManager = NSFileManager.defaultManager
        val extSet = extensions?.map { it.lowercase().removePrefix(".") }?.toSet()
        val result = mutableListOf<TransferFile>()

        fun walk(path: String, depth: Int) {
            if (depth > MAX_LIST_DEPTH) return
            val names = fileManager.contentsOfDirectoryAtPath(path, null)
                ?.filterIsInstance<String>() ?: return
            for (name in names) {
                val fullPath = "$path/$name"
                val attrs = fileManager.attributesOfItemAtPath(fullPath, null) ?: continue
                val type = attrs["NSFileType"] as? String
                if (type == "NSFileTypeDirectory") {
                    walk(fullPath, depth + 1)
                    continue
                }
                if (type != "NSFileTypeRegular") continue
                val size = (attrs["NSFileSize"] as? NSNumber)?.longValue ?: 0L
                val modified = (attrs["NSFileModificationDate"] as? NSDate)
                    ?.timeIntervalSince1970?.times(1000)?.toLong() ?: 0L
                val created = (attrs["NSFileCreationDate"] as? NSDate)
                    ?.timeIntervalSince1970?.times(1000)?.toLong() ?: modified
                if (since != null && modified < since) continue
                if (extSet != null && name.substringAfterLast('.', "").lowercase() !in extSet) continue
                result += TransferFile(name = name, path = fullPath, size = size, createdAt = created)
            }
        }

        walk(rootPath, 0)
        return result.sortedByDescending { it.createdAt }.take(limit)
    }

    private companion object {
        const val MAX_LIST_DEPTH = 6
    }

    actual fun fileInfo(path: String): TransferFile? {
        val fileManager = NSFileManager.defaultManager
        val attrs = fileManager.attributesOfItemAtPath(path, null) ?: return null
        if ((attrs["NSFileType"] as? String) != "NSFileTypeRegular") return null
        val size = (attrs["NSFileSize"] as? NSNumber)?.longValue ?: 0L
        val created = (attrs["NSFileCreationDate"] as? NSDate)
            ?.timeIntervalSince1970?.times(1000)?.toLong() ?: currentTimeMillis()
        return TransferFile(
            name = path.substringAfterLast('/'),
            path = path,
            size = size,
            createdAt = created
        )
    }

    actual fun getStorageDirectory(): String {
        val documentsPath = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true).firstOrNull() as? String ?: "/tmp"
        return "$documentsPath/KMPFileTransfer"
    }

    /**
     * 设备名称：对齐 Android 的 Build.MODEL（用户可见的设备名），而不是 hostName（"xxx.local"）。
     * 取不到时回退 hostName。
     */
    actual fun getDeviceName(): String {
        val deviceName = runCatching { UIDevice.currentDevice.name }.getOrNull()
        if (!deviceName.isNullOrBlank()) return deviceName
        iosLog("[PlatformFileManager] UIDevice.name 不可用（$deviceName），回退 hostName")
        return NSProcessInfo.processInfo.hostName
    }

    /**
     * 获取本机局域网 IPv4 地址：
     * 优先取 Wi-Fi 网卡 en0 上的地址；跳过回环（127.*）和链路本地自动地址（169.254.*），
     * 避免误选 utun/awdl 等虚拟网卡的地址。
     */
    actual fun getLocalIpAddress(): String {
        return try {
            memScoped {
                val ifaddrVar = alloc<CPointerVar<ifaddrs>>()
                if (getifaddrs(ifaddrVar.ptr) != 0) return@memScoped "127.0.0.1"

                var current: CPointer<ifaddrs>? = ifaddrVar.value
                var preferred: String? = null   // en0（Wi-Fi）上的地址
                var fallback: String? = null    // 其他网卡的可用地址
                while (current != null) {
                    val iface = current.pointed
                    val addrPtr = iface.ifa_addr
                    if (addrPtr != null && addrPtr.pointed.sa_family.toInt() == AF_INET) {
                        val addrStr = allocArray<ByteVar>(INET6_ADDRSTRLEN_BYTES)
                        val sinAddr = addrPtr.reinterpret<sockaddr_in>().pointed.sin_addr
                        inet_ntop(AF_INET, sinAddr.ptr, addrStr, INET6_ADDRSTRLEN_BYTES.toUInt())
                        val ip = addrStr.toKString()
                        val isUsable = !ip.startsWith("127.") && !ip.startsWith("169.254.")
                        if (isUsable) {
                            val ifaceName = iface.ifa_name?.toKString().orEmpty()
                            if (ifaceName == "en0") {
                                preferred = ip
                            } else if (fallback == null) {
                                fallback = ip
                            }
                        }
                    }
                    current = iface.ifa_next
                }
                freeifaddrs(ifaddrVar.value)
                preferred ?: fallback ?: "127.0.0.1"
            }
        } catch (e: Exception) { "127.0.0.1" }
    }
}

// ========== 辅助扩展函数 ==========

/** INET6_ADDRSTRLEN 是 C 宏，cinterop 未导出，这里使用其标准值 46 */
private const val INET6_ADDRSTRLEN_BYTES = 46

/** 将主机字节序端口号转换为网络字节序 (big-endian) 的 16 位值 */
private fun Int.toNetworkUShort(): UShort =
    (((this and 0xFF) shl 8) or ((this shr 8) and 0xFF)).toUShort()

private fun Int.toBigEndian(): UInt = this.toUInt()
private fun UInt.toBigEndian(): UInt = this

/** 把 errno 转成可读字符串，用于日志与异常信息 */
private fun errnoMessage(err: Int = errno): String = strerror(err)?.toKString() ?: "errno=$err"

/**
 * iOS 日志：同时写 stdout（模拟器 console 可见）与 NSLog（系统日志，真机需通过 idevicesyslog 查看）。
 * 真机上 stdout 是块缓冲且不落系统日志，仅靠 println 无法在非调试器场景看到输出。
 *
 * 注意：不能写成 NSLog("%@", message)。K/N 调用 C 可变参数函数时，arm64 真机上格式实参的
 * 传递与 ObjC 对象不兼容，NSLog 会把 %@ 当非法对象指针解析导致 SIGSEGV（崩溃在 objc_opt_respondsToSelector，
 * 模拟器 x86_64 上不暴露）。这里只传单参数格式串，并把消息里的 % 转义为 %%，避免被当作格式符。
 */
private fun iosLog(message: String) {
    println(message)
    NSLog(message.replace("%", "%%"))
}

/** 循环发送直到 length 字节全部写入或出错（send 可能只写入一部分） */
private fun sendAll(fd: Int, data: ByteArray, start: Int = 0, length: Int = data.size - start) {
    var sent = 0
    data.usePinned { pinned ->
        while (sent < length) {
            val n = send(fd, pinned.addressOf(start + sent), (length - sent).toULong(), 0)
            if (n < 0) {
                val err = errno
                if (err == EINTR) continue
                throw Exception("发送失败（${errnoMessage(err)}）")
            }
            if (n == 0L) throw Exception("发送失败：连接已关闭")
            sent += n.toInt()
        }
    }
}