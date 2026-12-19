package com.kmp.filetransfer

import com.kmp.filetransfer.model.DevicePeer
import com.kmp.filetransfer.model.TransferFile
import com.kmp.filetransfer.model.TransferState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.DatagramPacket
import java.net.DatagramSocket
import javax.swing.UIManager

/**
 * ========== Desktop (JVM) 平台 actual 实现 ==========
 *
 * 使用 Java 标准库 + Swing 实现桌面端功能。
 * Desktop 与 Android 共享大部分 JVM API，但文件选择使用 Swing FileDialog。
 *
 * ## 扩展指南
 * - 文件选择: 可替换为 JavaFX FileChooser 或 Compose 原生对话框
 * - 系统托盘: 使用 java.awt.SystemTray 添加托盘图标
 * - 通知: 使用 java.awt.TrayIcon.displayMessage()
 * - 拖放: 使用 java.awt.dnd.DropTarget 支持文件拖放传输
 * - 打包: 使用 Compose Desktop 的 nativeDistributions 打包为 DMG/MSI/DEB
 */

// ========== 时间获取 ==========

actual fun currentTimeMillis(): Long = System.currentTimeMillis()

// ========== 文件发送器 ==========

/**
 * Desktop 文件发送器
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

    private fun handleClientConnection(socket: Socket) {
        val input = socket.getInputStream()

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

        val fileData = ByteArray(fileSize.toInt())
        var totalRead = 0
        while (totalRead < fileSize) {
            val bytesRead = input.read(fileData, totalRead, fileData.size - totalRead)
            if (bytesRead == -1) break
            totalRead += bytesRead
        }

        socket.close()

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

    actual suspend fun start() {
        if (running) return
        running = true

        val platformFileManager = PlatformFileManager()
        val localIp = platformFileManager.getLocalIpAddress()

        withContext(Dispatchers.IO) {
            // 广播线程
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

            // 监听线程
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
     * Desktop 文件选择 - 使用 Swing FileDialog
     * 弹出系统原生文件选择对话框
     */
    actual suspend fun pickFiles(): List<TransferFile> {
        // AWT/Swing 对话框必须在 EDT 上创建；挂在当前活动窗口上，避免对话框脱离主窗口导致主界面像“无响应”
        return withContext(Dispatchers.Swing) {
            try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) } catch (_: Exception) {}

            val owner = Frame.getFrames().firstOrNull { it.isVisible && it.isActive }
                ?: Frame.getFrames().firstOrNull { it.isVisible }
            val dialog = FileDialog(owner, "选择要发送的文件", FileDialog.LOAD)
            dialog.isMultipleMode = true
            dialog.isVisible = true
            try {
                val directory = dialog.directory ?: return@withContext emptyList<TransferFile>()
                val files = dialog.files ?: return@withContext emptyList<TransferFile>()

                files.map { file ->
                    val fullPath = File(directory, file.name)
                    TransferFile(
                        name = file.name,
                        path = fullPath.absolutePath,
                        size = fullPath.length(),
                        createdAt = fullPath.lastModified()
                    )
                }
            } finally {
                dialog.dispose()
            }
        }
    }

    actual suspend fun saveReceivedFile(fileName: String, data: ByteArray, createdAt: Long): TransferFile {
        return withContext(Dispatchers.IO) {
            val storageDir = File(getStorageDirectory())
            if (!storageDir.exists()) storageDir.mkdirs()
            val targetFile = File(storageDir, fileName)
            targetFile.writeBytes(data)
            TransferFile(name = fileName, path = targetFile.absolutePath, size = data.size.toLong(), createdAt = createdAt, isReceived = true)
        }
    }

    actual fun getFileCreatedAt(filePath: String): Long {
        val file = File(filePath)
        return if (file.exists()) {
            try {
                // Desktop 使用 NIO 获取精确的文件创建时间
                val attrs = java.nio.file.Files.readAttributes(
                    file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java
                )
                attrs.creationTime().toMillis()
            } catch (e: Exception) {
                file.lastModified()
            }
        } else 0L
    }

    actual suspend fun readFileBytes(filePath: String): ByteArray {
        return withContext(Dispatchers.IO) { File(filePath).readBytes() }
    }

    actual suspend fun listFiles(
        dir: String,
        extensions: List<String>?,
        since: Long?,
        limit: Int
    ): List<TransferFile> = withContext(Dispatchers.IO) {
        val root = File(dir.ifBlank { getStorageDirectory() })
        if (!root.isAbsolute || !DesktopPathGuard.isAllowed(root)) return@withContext emptyList()
        val canonical = runCatching { root.canonicalFile }.getOrNull()
            ?: return@withContext emptyList()
        if (!canonical.isDirectory) return@withContext emptyList()

        val extSet = extensions?.map { it.lowercase().removePrefix(".") }?.toSet()
        canonical.walkTopDown()
            .maxDepth(6)
            .filter { it.isFile }
            .filter { extSet == null || it.extension.lowercase() in extSet }
            .filter { since == null || it.lastModified() >= since }
            .sortedByDescending { it.lastModified() }
            .take(limit)
            .map { TransferFile(name = it.name, path = it.absolutePath, size = it.length(), createdAt = it.lastModified()) }
            .toList()
    }

    actual fun fileInfo(path: String): TransferFile? {
        val file = File(path)
        if (!file.isAbsolute || !DesktopPathGuard.isAllowed(file)) return null
        if (!file.isFile) return null
        return TransferFile(
            name = file.name,
            path = file.absolutePath,
            size = file.length(),
            createdAt = file.lastModified()
        )
    }

    actual fun getStorageDirectory(): String {
        val home = System.getProperty("user.home")
        return "$home/KMPFileTransfer"
    }

    actual fun getDeviceName(): String {
        return try { InetAddress.getLocalHost().hostName } catch (e: Exception) { "Desktop" }
    }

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
        } catch (e: Exception) { "127.0.0.1" }
    }
}
