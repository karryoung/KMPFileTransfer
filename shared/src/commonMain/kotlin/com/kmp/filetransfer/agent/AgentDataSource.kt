package com.kmp.filetransfer.agent

import com.kmp.filetransfer.AppViewModel
import com.kmp.filetransfer.PlatformFileManager
import com.kmp.filetransfer.model.DevicePeer
import com.kmp.filetransfer.model.TransferFile

/**
 * 工具访问应用能力的窄接口。
 *
 * 刻意不直接暴露 [AppViewModel]，以便单测用假数据源，避免真实启动文件服务器/设备发现。
 * 读方法静默返回数据；写操作（[sendFiles]）是挂起且耗时操作，由工具层负责确认门。
 */
interface AgentDataSource {
    val discoveredPeers: List<DevicePeer>
    val receivedFiles: List<TransferFile>

    /** 应用默认存储目录（接收文件所在目录） */
    val storageDirectory: String

    /** 读取单个文件元信息；不可读返回 null */
    fun fileInfo(path: String): TransferFile?

    /** 列出目录下文件（见 PlatformFileManager.listFiles 语义） */
    suspend fun listLocalFiles(
        dir: String,
        extensions: List<String>? = null,
        since: Long? = null,
        limit: Int = 200
    ): List<TransferFile>

    /**
     * 将文件发送到指定设备；进度通过 [onProgress] 回传。
     *
     * 设备不存在或发送失败时抛出异常（信息可安全展示）。
     */
    suspend fun sendFiles(
        peerId: String,
        files: List<TransferFile>,
        onProgress: (Float) -> Unit = {}
    ): String
}

/** 将共享 [AppViewModel] 适配为 [AgentDataSource] */
class AppViewModelDataSource(private val vm: AppViewModel) : AgentDataSource {

    private val fileManager = PlatformFileManager()

    override val discoveredPeers: List<DevicePeer> get() = vm.discoveredPeers.value
    override val receivedFiles: List<TransferFile> get() = vm.receivedFiles.value
    override val storageDirectory: String get() = fileManager.getStorageDirectory()

    override fun fileInfo(path: String): TransferFile? = fileManager.fileInfo(path)

    override suspend fun listLocalFiles(
        dir: String,
        extensions: List<String>?,
        since: Long?,
        limit: Int
    ): List<TransferFile> = fileManager.listFiles(dir, extensions, since, limit)

    override suspend fun sendFiles(
        peerId: String,
        files: List<TransferFile>,
        onProgress: (Float) -> Unit
    ): String {
        val peer = vm.discoveredPeers.value.firstOrNull { it.id == peerId }
            ?: throw IllegalArgumentException("未找到设备 id=$peerId（请先调用 list_peers 获取最新设备列表）")
        vm.sendFilesToPeer(peer, files, onProgress)
        return "已向 ${peer.deviceName}（${peer.ipAddress}:${peer.port}）发送 ${files.size} 个文件：" +
            files.joinToString("、") { it.name }
    }
}