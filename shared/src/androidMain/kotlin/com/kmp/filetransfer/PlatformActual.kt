package com.kmp.filetransfer

import com.kmp.filetransfer.model.DevicePeer
import com.kmp.filetransfer.model.TransferFile
import com.kmp.filetransfer.model.TransferState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.DatagramPacket
import java.net.DatagramSocket
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns

/**
 * ========== Android 平台 actual 实现 ==========
 *
 * 使用 Java 标准库实现网络和文件操作。
 * Android 平台拥有完整的 JVM 能力，可直接使用 ServerSocket、DatagramSocket 等。
 *
 * ## 扩展指南
 * - 文件选择：可集成 Activity Result API (ActivityResultContracts.GetContent)
 * - 通知：文件接收完成后可发送 Android Notification
 * - 后台服务：可将 FileServer 放入 Foreground Service 保持后台运行
 * - 存储：Android 10+ 需使用 Scoped Storage (MediaStore API)
 * - EXIF：使用 ExifInterface 读取图片拍摄时间
 */

// ========== 时间获取 ==========

actual fun currentTimeMillis(): Long = System.currentTimeMillis()

// ========== 文件发送器 ==========

/**
 * Android 文件发送器
 * 使用 Java Socket 实现 TCP 文件传输
 */
actual class FileSender actual constructor() {

    actual suspend fun sendFile(
        file: TransferFile,
        targetIp: String,
        targetPort: Int,
        onStateChange: (TransferState) -> Unit,
        onProgress: (Float) -> Unit
    ) = withContext(Dispatchers.IO) {
        try {
            onStateChange(TransferState.CONNECTING)

            val platformFileManager = PlatformFileManager()
            val fileData = platformFileManager.readFileBytes(file.path)

            onStateChange(TransferState.TRANSFERRING)

            // 构建文件头: FILE|文件名|大小|时间戳
            val header = "FILE|${file.name}|${fileData.size}|${file.createdAt}\n"

            Socket(targetIp, targetPort).use { socket ->
                val output = socket.getOutputStream()

                // 发送文件头
                output.write(header.encodeToByteArray())
                output.flush()

                // 分块发送文件数据（每块 8KB）
                val bufferSize = 8192
                var sentBytes = 0L
                var offset = 0

                while (offset < fileData.size) {
                    val end = minOf(offset + bufferSize, fileData.size.toInt())
                    output.write(fileData, offset, end - offset)
                    output.flush()
                    sentBytes += (end - offset)
                    offset = end
                    onProgress(sentBytes.toFloat() / fileData.size)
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
    private var serverSocket: ServerSocket? = null
    private var running = false

    actual var isRunning: Boolean = false

    /**
     * 启动 TCP 文件接收服务器
     * 在后台线程中监听连接，接收文件数据
     */
    actual suspend fun start() {
        if (running) return
        running = true
        isRunning = true

        withContext(Dispatchers.IO) {
            try {
                serverSocket = ServerSocket(port)
                while (running) {
                    val clientSocket = serverSocket?.accept() ?: break
                    Thread { handleClientConnection(clientSocket) }.start()
                }
            } catch (e: Exception) {
                if (running) {
                    running = false
                    isRunning = false
                    throw e
                }
            }
        }
    }

    /**
     * 处理单个客户端连接
     * 协议：先读取文件头（FILE|name|size|timestamp），再读取文件数据
     */
    private fun handleClientConnection(socket: Socket) {
        val input = socket.getInputStream()

        // 读取文件头（以换行符分隔）
        val headerBuilder = StringBuilder()
        var ch: Int
        while (true) {
            ch = input.read()
            if (ch == -1 || ch == '\n'.code) break
            headerBuilder.append(ch.toChar())
        }

        val header = headerBuilder.toString()
        val parts = header.split("|")
        if (parts.size < 4 || parts[0] != "FILE") return

        val fileName = parts[1]
        val fileSize = parts[2].toLong()
        val createdAt = parts[3].toLong()

        // 读取文件数据
        val fileData = ByteArray(fileSize.toInt())
        var totalRead = 0
        while (totalRead < fileSize) {
            val bytesRead = input.read(fileData, totalRead, fileData.size - totalRead)
            if (bytesRead == -1) break
            totalRead += bytesRead
        }

        socket.close()

        // 保存文件并回调
        val platformFileManager = PlatformFileManager()
        kotlinx.coroutines.runBlocking {
            val saved = platformFileManager.saveReceivedFile(fileName, fileData, createdAt)
            onFileReceived(saved)
        }
    }

    actual fun stop() {
        running = false
        isRunning = false
        try { serverSocket?.close() } catch (_: Exception) {}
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
    private var broadcastSocket: DatagramSocket? = null
    private var listenSocket: DatagramSocket? = null
    private val discoveredPeers = mutableMapOf<String, DevicePeer>()

    companion object {
        const val BROADCAST_PORT = 9528
        const val BROADCAST_INTERVAL_MS = 3000L
    }

    /**
     * 启动设备发现
     * 同时开始 UDP 广播（宣告自己）和 UDP 监听（发现其他设备）
     */
    actual suspend fun start() {
        if (running) return
        running = true

        val platformFileManager = PlatformFileManager()
        val localIp = platformFileManager.getLocalIpAddress()

        withContext(Dispatchers.IO) {
            // 广播线程：定期宣告自己的存在
            Thread {
                try {
                    broadcastSocket = DatagramSocket()
                    while (running) {
                        val message = "PEER|$deviceName|$localIp|$localPort"
                        val data = message.toByteArray()
                        val broadcastAddr = InetAddress.getByName("255.255.255.255")
                        val packet = DatagramPacket(data, data.size, broadcastAddr, BROADCAST_PORT)
                        broadcastSocket?.send(packet)
                        Thread.sleep(BROADCAST_INTERVAL_MS)
                    }
                } catch (_: Exception) {}
            }.start()

            // 监听线程：接收其他设备的广播
            Thread {
                try {
                    listenSocket = DatagramSocket(BROADCAST_PORT)
                    listenSocket?.soTimeout = 5000
                    val buffer = ByteArray(1024)
                    while (running) {
                        try {
                            val packet = DatagramPacket(buffer, buffer.size)
                            listenSocket?.receive(packet)
                            val message = String(packet.data, 0, packet.length)
                            val parts = message.split("|")
                            if (parts.size >= 4 && parts[0] == "PEER") {
                                val peer = DevicePeer(
                                    deviceName = parts[1],
                                    ipAddress = parts[2],
                                    port = parts[3].toInt(),
                                    lastSeen = System.currentTimeMillis()
                                )
                                if (peer.ipAddress != localIp) {
                                    discoveredPeers[peer.id] = peer
                                    onPeerDiscovered(peer)
                                }
                            }
                        } catch (_: Exception) {}
                    }
                } catch (_: Exception) {}
            }.start()
        }
    }

    actual fun stop() {
        running = false
        try { broadcastSocket?.close() } catch (_: Exception) {}
        try { listenSocket?.close() } catch (_: Exception) {}
    }

    actual fun getDiscoveredPeers(): List<DevicePeer> = discoveredPeers.values.toList()
}

// ========== 文件管理 ==========

actual class PlatformFileManager actual constructor() {

    /**
     * Android 文件选择：通过 SAF 系统文档选择器由用户明确挑选要发送的文件。
     * 返回的 path 为 content:// URI，实际读取延后到发送时由 ContentResolver 流式打开。
     * 用户取消或未注册选择器时返回空列表（不会自动读取任何目录）。
     */
    actual suspend fun pickFiles(): List<TransferFile> {
        val ctx = requireAndroidAppContext()
        val uris = AndroidDocumentPicker.pick()
        if (uris.isEmpty()) return emptyList()
        return withContext(Dispatchers.IO) {
            uris.mapNotNull { uri ->
                runCatching {
                    val resolver = ctx.contentResolver
                    var displayName: String? = null
                    var queriedSize: Long? = null
                    resolver.query(
                        uri,
                        arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                                queriedSize = cursor.getLong(sizeIdx)
                            }
                        }
                    }
                    val size = queriedSize ?: runCatching {
                        resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                            afd.length.takeIf { it >= 0 } ?: 0L
                        }
                    }.getOrNull() ?: 0L
                    TransferFile(
                        name = displayName?.takeIf { it.isNotBlank() }
                            ?: uri.lastPathSegment?.substringAfterLast('/')
                            ?: "file",
                        path = uri.toString(),
                        size = size,
                        createdAt = System.currentTimeMillis(),
                    )
                }.getOrNull()
            }
        }
    }

    actual suspend fun saveReceivedFile(
        fileName: String,
        data: ByteArray,
        createdAt: Long
    ): TransferFile {
        val storageDir = File(getStorageDirectory())
        if (!storageDir.exists()) storageDir.mkdirs()

        val targetFile = File(storageDir, fileName)
        targetFile.writeBytes(data)

        return TransferFile(
            name = fileName,
            path = targetFile.absolutePath,
            size = data.size.toLong(),
            createdAt = createdAt,
            isReceived = true
        )
    }

    actual fun getFileCreatedAt(filePath: String): Long {
        val file = File(filePath)
        return if (file.exists()) file.lastModified() else 0L
    }

    actual suspend fun readFileBytes(filePath: String): ByteArray {
        return withContext(Dispatchers.IO) {
            if (filePath.startsWith("content://")) {
                val resolver = requireAndroidAppContext().contentResolver
                resolver.openInputStream(Uri.parse(filePath))?.use { it.readBytes() }
                    ?: error("无法读取所选文件: $filePath")
            } else {
                File(filePath).readBytes()
            }
        }
    }

    actual suspend fun listFiles(
        dir: String,
        extensions: List<String>?,
        since: Long?,
        limit: Int
    ): List<TransferFile> = withContext(Dispatchers.IO) {
        val root = File(dir.ifBlank { getStorageDirectory() })
        if (!root.isDirectory) return@withContext emptyList()

        val extSet = extensions?.map { it.lowercase().removePrefix(".") }?.toSet()
        runCatching {
            root.walkTopDown()
                .maxDepth(6)
                .filter { it.isFile }
                .filter { extSet == null || it.extension.lowercase() in extSet }
                .filter { since == null || it.lastModified() >= since }
                .sortedByDescending { it.lastModified() }
                .take(limit)
                .map { TransferFile(name = it.name, path = it.absolutePath, size = it.length(), createdAt = it.lastModified()) }
                .toList()
        }.getOrDefault(emptyList())
    }

    actual fun fileInfo(path: String): TransferFile? {
        val file = File(path)
        if (!file.isFile) return null
        return TransferFile(
            name = file.name,
            path = file.absolutePath,
            size = file.length(),
            createdAt = file.lastModified()
        )
    }

    actual fun getStorageDirectory(): String {
        return File(
            android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            ), "KMPFileTransfer"
        ).absolutePath
    }

    actual fun getDeviceName(): String = Build.MODEL ?: "Android Device"

    actual fun getLocalIpAddress(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (!addr.isLoopbackAddress && addr.hostAddress?.contains(':') == false) {
                        return addr.hostAddress ?: "127.0.0.1"
                    }
                }
            }
            "127.0.0.1"
        } catch (e: Exception) {
            "127.0.0.1"
        }
    }
}
