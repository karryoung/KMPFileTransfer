package com.kmp.filetransfer

import com.kmp.filetransfer.model.DevicePeer
import com.kmp.filetransfer.model.TransferFile
import com.kmp.filetransfer.model.TransferState

/**
 * 平台抽象层 - 所有 expect 声明
 *
 * 使用 Kotlin expect/actual 机制，为每个平台提供统一接口。
 * 所有 actual 实现必须在 com.kmp.filetransfer 包中。
 */

// ========== 时间获取 ==========

expect fun currentTimeMillis(): Long

// ========== 网络传输 ==========

expect class FileSender() {
    suspend fun sendFile(
        file: TransferFile,
        targetIp: String,
        targetPort: Int = 9527,
        onStateChange: (TransferState) -> Unit = {},
        onProgress: (Float) -> Unit = {}
    )
}

expect class FileServer(
    port: Int = 9527,
    onFileReceived: suspend (TransferFile) -> Unit
) {
    suspend fun start()
    fun stop()
    var isRunning: Boolean
}

expect class PeerDiscovery(
    deviceName: String,
    localPort: Int = 9527,
    onPeerDiscovered: (DevicePeer) -> Unit,
    onPeerLost: (DevicePeer) -> Unit
) {
    suspend fun start()
    fun stop()
    fun getDiscoveredPeers(): List<DevicePeer>
}

// ========== 文件操作 ==========

expect class PlatformFileManager() {
    suspend fun pickFiles(): List<TransferFile>
    suspend fun saveReceivedFile(fileName: String, data: ByteArray, createdAt: Long): TransferFile
    fun getFileCreatedAt(filePath: String): Long
    suspend fun readFileBytes(filePath: String): ByteArray

    /**
     * 列出目录下的文件（递归，深度受限），按修改时间降序。
     *
     * Desktop 端仅允许用户主目录/临时目录/挂载卷；不可读目录返回空列表。
     *
     * @param dir 目录绝对路径（空串表示应用默认目录）
     * @param extensions 扩展名过滤（不含点，小写），null 表示不过滤
     * @param since 仅返回修改时间 >= since（毫秒）
     * @param limit 最多返回条数
     */
    suspend fun listFiles(
        dir: String,
        extensions: List<String>? = null,
        since: Long? = null,
        limit: Int = 200
    ): List<TransferFile>

    /** 读取单个文件的元信息；不存在或不可读返回 null */
    fun fileInfo(path: String): TransferFile?

    fun getStorageDirectory(): String
    fun getDeviceName(): String
    fun getLocalIpAddress(): String
}
