package com.kmp.filetransfer

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Android 应用入口 Activity
 *
 * 作为 Android 平台的启动入口，负责：
 * 1. 初始化 Compose UI 引擎
 * 2. 请求运行时权限（存储、相册、麦克风）
 * 3. 加载共享的 Compose UI ([App])
 *
 * ## 扩展指南
 *
 * ### 添加文件选择器
 * 使用 Activity Result API 实现原生文件选择：
 * ```kotlin
 * val launcher = registerForActivityResult(
 *     ActivityResultContracts.GetMultipleContents()
 * ) { uris ->
 *     // 处理选中的文件 URI 列表
 * }
 * launcher.launch("image/png") // MIME 类型字符串
 * ```
 *
 * ### 添加前台服务
 * 保持文件接收服务器在后台运行：
 * ```kotlin
 * class FileTransferService : Service() {
 *     override fun onStartCommand(...): Int {
 *         // 创建 Notification 并启动 FileServer
 *         return START_STICKY
 *     }
 * }
 * ```
 *
 * ### 添加通知
 * 文件接收完成时发送通知：
 * ```kotlin
 * val notification = NotificationCompat.Builder(this, CHANNEL_ID)
 *     .setContentTitle("文件接收完成")
 *     .setContentText(fileName)
 *     .build()
 * ```
 */
class MainActivity : ComponentActivity() {

    // 系统文件选择器（SAF）：用户明确选中的文件才进入发送流程
    private val documentPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        AndroidDocumentPicker.onResult(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 初始化共享模块需要的平台上下文（SecretStore 等）
        initAndroidPlatform(this)
        AndroidDocumentPicker.registerLauncher { mimeTypes ->
            documentPickerLauncher.launch(mimeTypes)
        }

        // 请求运行时权限（Android 6.0+）
        requestPermissions()

        // 设置 Compose UI 内容
        setContent {
            // 调用共享模块中的 App Composable
            // 所有 UI 逻辑在 shared 模块中定义
            App()
        }
    }

    /**
     * 请求必要的运行时权限
     *
     * Android 6.0 (API 23) 开始需要在运行时请求危险权限。
     * 文件传输需要存储权限来读写文件。
     */
    private fun requestPermissions() {
        val permissions = mutableListOf<String>()

        // 语音输入（智能模式 SpeechRecognizer）
        permissions.add(android.Manifest.permission.RECORD_AUDIO)

        // Android 12 以下需要存储权限
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
            permissions.add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            permissions.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        } else {
            // Android 13+ 相册访问（智能模式 list_device_photos 使用）
            permissions.add(android.Manifest.permission.READ_MEDIA_IMAGES)
        }

        if (permissions.isNotEmpty()) {
            requestPermissions(permissions.toTypedArray(), 1001)
        }
    }
}
