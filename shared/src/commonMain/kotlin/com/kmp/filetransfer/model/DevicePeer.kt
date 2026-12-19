package com.kmp.filetransfer.model

/**
 * 网络设备信息模型
 *
 * 代表局域网中发现的一个对等设备。
 * 通过 UDP 广播自动发现，用于文件传输目标选择。
 *
 * @property deviceName 设备显示名称
 * @property ipAddress 设备 IP 地址
 * @property port 设备 TCP 文件接收服务端口
 * @property lastSeen 最后发现时间戳（毫秒），用于超时清理
 */
data class DevicePeer(
    val deviceName: String,
    val ipAddress: String,
    val port: Int = 9527,
    val lastSeen: Long = 0L
) {
    /**
     * 设备唯一标识（IP + 端口）
     */
    val id: String get() = "$ipAddress:$port"

    /**
     * 显示用的设备描述
     */
    val displayName: String get() = "$deviceName ($ipAddress)"
}
