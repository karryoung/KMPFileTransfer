package com.kmp.filetransfer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kmp.filetransfer.model.DevicePeer
import com.kmp.filetransfer.model.TransferFile
import com.kmp.filetransfer.model.TransferState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 应用共享 ViewModel
 *
 * 管理跨平台共享的应用状态和业务逻辑：
 * - 文件服务器生命周期
 * - 设备发现管理
 * - 文件发送/接收
 * - UI 状态维护
 *
 * 所有平台共享同一个 ViewModel 实例，通过 expect/actual 调用平台特定功能。
 *
 * ## 扩展指南
 * - 添加新状态：新增 MutableStateFlow 字段和对应的 public StateFlow
 * - 添加新业务逻辑：在 viewModelScope 中启动协程
 * - 添加文件过滤：修改 [receivedFiles] 的排序/过滤逻辑
 */
class AppViewModel : ViewModel() {

    private val platformFileManager = PlatformFileManager()
    private val fileSender = FileSender()

    // ========== 服务器与发现 ==========

    private var fileServer: FileServer? = null
    private var peerDiscovery: PeerDiscovery? = null

    // ========== UI 状态 ==========

    /** 已接收的文件列表，图片按创建时间降序排列 */
    private val _receivedFiles = MutableStateFlow<List<TransferFile>>(emptyList())
    val receivedFiles: StateFlow<List<TransferFile>> = _receivedFiles.asStateFlow()

    /** 已发现的局域网设备列表 */
    private val _discoveredPeers = MutableStateFlow<List<DevicePeer>>(emptyList())
    val discoveredPeers: StateFlow<List<DevicePeer>> = _discoveredPeers.asStateFlow()

    /** 当前传输状态 */
    private val _transferState = MutableStateFlow(TransferState.IDLE)
    val transferState: StateFlow<TransferState> = _transferState.asStateFlow()

    /** 传输进度 (0.0 ~ 1.0) */
    private val _transferProgress = MutableStateFlow(0f)
    val transferProgress: StateFlow<Float> = _transferProgress.asStateFlow()

    /** 服务器是否运行中 */
    private val _serverRunning = MutableStateFlow(false)
    val serverRunning: StateFlow<Boolean> = _serverRunning.asStateFlow()

    /** 状态消息（用于 Toast/Snackbar 展示） */
    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    /** 本地设备名称 */
    val deviceName: String = platformFileManager.getDeviceName()

    /** 本地 IP 地址 */
    val localIp: String = platformFileManager.getLocalIpAddress()

    init {
        // ViewModel 创建时自动启动服务器和设备发现
        startServer()
        startDiscovery()
    }

    /**
     * 启动文件接收服务器
     * 监听 TCP 9527 端口，接收其他设备发来的文件
     */
    fun startServer() {
        if (fileServer != null) return

        val server = FileServer(
            port = 9527,
            onFileReceived = { file -> onFileReceived(file) }
        )
        fileServer = server
        // start() 内部是阻塞的 accept 循环（协程挂起在后台），运行状态在启动时置位，绑定失败时再回退
        _serverRunning.value = true
        _statusMessage.value = "文件服务器已启动 ($localIp:9527)"

        viewModelScope.launch {
            try {
                server.start()
            } catch (e: Exception) {
                println("[KMPFileTransfer] 文件服务器启动失败: ${e.message}")
                _serverRunning.value = false
                _statusMessage.value = "服务器启动失败: ${e.message ?: "未知错误"}"
            }
        }
    }

    /**
     * 启动局域网设备发现
     * 通过 UDP 广播自动发现同一网络中的其他设备
     */
    fun startDiscovery() {
        if (peerDiscovery != null) return

        peerDiscovery = PeerDiscovery(
            deviceName = deviceName,
            localPort = 9527,
            onPeerDiscovered = { peer ->
                // 添加新发现的设备（去重）
                // 注意：回调来自发现线程，必须用 update 原子更新，避免读-改-写并发丢更新
                _discoveredPeers.update { currentList ->
                    val existingIndex = currentList.indexOfFirst { it.id == peer.id }
                    if (existingIndex >= 0) {
                        currentList.toMutableList().also { it[existingIndex] = peer }
                    } else {
                        currentList + peer
                    }
                }
            },
            onPeerLost = { peer ->
                // 移除离线设备
                _discoveredPeers.update { current -> current.filter { it.id != peer.id } }
            }
        )

        viewModelScope.launch {
            peerDiscovery?.start()
        }
    }

    /**
     * 重新搜索局域网设备（停止当前发现并清空列表后重新开始）
     */
    fun refreshDiscovery() {
        peerDiscovery?.stop()
        peerDiscovery = null
        _discoveredPeers.value = emptyList()
        startDiscovery()
        _statusMessage.value = "正在重新搜索设备…"
    }

    /**
     * 选择文件并发送到目标设备
     *
     * @param targetPeer 目标设备
     */
    fun pickAndSendFile(targetPeer: DevicePeer) {
        viewModelScope.launch {
            try {
                val files = platformFileManager.pickFiles()
                if (files.isEmpty()) return@launch
                sendFilesToPeer(targetPeer, files)
            } catch (e: Exception) {
                _transferState.value = TransferState.FAILED
                _statusMessage.value = "发送失败: ${e.message}"
            }
        }
    }

    /**
     * 顺序发送一组文件到目标设备（供 UI 与 Agent 工具复用）
     *
     * @throws Exception 任一文件发送失败时抛出（状态消息已同步更新）
     */
    suspend fun sendFilesToPeer(
        targetPeer: DevicePeer,
        files: List<TransferFile>,
        onProgress: (Float) -> Unit = {}
    ) {
        for (file in files) {
            _statusMessage.value = "正在发送 ${file.name}..."
            try {
                fileSender.sendFile(
                    file = file,
                    targetIp = targetPeer.ipAddress,
                    targetPort = targetPeer.port,
                    onStateChange = { state ->
                        _transferState.value = state
                        when (state) {
                            TransferState.COMPLETED -> {
                                _statusMessage.value = "${file.name} 发送成功"
                                _transferProgress.value = 0f
                            }
                            TransferState.FAILED -> {
                                _statusMessage.value = "${file.name} 发送失败"
                            }
                            else -> {}
                        }
                    },
                    onProgress = { progress ->
                        _transferProgress.value = progress
                        onProgress(progress)
                    }
                )
            } catch (e: Exception) {
                _transferState.value = TransferState.FAILED
                _statusMessage.value = "${file.name} 发送失败: ${e.message}"
                throw e
            }
        }
    }

    /**
     * 手动选择文件（添加到本地文件列表预览）
     */
    fun pickFiles() {
        viewModelScope.launch {
            val files = platformFileManager.pickFiles()
            if (files.isNotEmpty()) {
                _statusMessage.value = "已选择 ${files.size} 个文件"
            }
        }
    }

    /**
     * 清除状态消息
     */
    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    /**
     * 文件接收回调
     * 将接收到的文件添加到列表，并按创建时间排序（图片优先）
     */
    private fun onFileReceived(file: TransferFile) {
        // 同名文件重传时按路径去重，避免列表中重复出现。
        // 注意：iOS 端 FileServer 每个连接一个线程，onFileReceived 可能并发回调，
        // 必须用 update 原子更新，否则读-改-写竞态会丢失同时到达的文件。
        _receivedFiles.update { current ->
            val currentFiles = current.filterNot { it.path == file.path }.toMutableList()
            currentFiles.add(file)

            // 排序规则：
            // 1. 图片文件按创建时间降序排列（最新的在前）
            // 2. 非图片文件按创建时间降序排列
            // 3. 图片文件排在非图片文件前面
            currentFiles.sortedWith(
                compareByDescending<TransferFile> { it.isImage }
                    .thenByDescending { it.createdAt }
            )
        }

        _statusMessage.value = "收到文件: ${file.name}"
    }

    override fun onCleared() {
        super.onCleared()
        fileServer?.stop()
        peerDiscovery?.stop()
    }
}
