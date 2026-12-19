package com.kmp.filetransfer.model

/**
 * 文件传输状态枚举
 *
 * 用于跟踪文件传输的生命周期状态，
 * UI 层根据状态显示不同的进度指示。
 */
enum class TransferState {
    /** 空闲状态，无传输任务 */
    IDLE,

    /** 正在连接到目标设备 */
    CONNECTING,

    /** 文件正在传输中 */
    TRANSFERRING,

    /** 文件传输成功完成 */
    COMPLETED,

    /** 传输失败（网络错误、文件读写错误等） */
    FAILED,

    /** 用户取消传输 */
    CANCELLED
}
