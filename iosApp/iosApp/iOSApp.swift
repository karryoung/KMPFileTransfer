import SwiftUI
import shared

/**
 * iOS 应用入口
 *
 * 使用 SwiftUI 作为 iOS 宿主应用，加载 Kotlin Multiplatform 编译的
 * Compose Multiplatform UI。
 *
 * ## 架构说明
 * - iOSApp: SwiftUI App 入口，创建应用生命周期
 * - ContentView: 承载 Compose UI 的 SwiftUI 容器
 * - shared: KMP 编译的 Framework，包含所有共享业务逻辑和 UI
 *
 * ## 扩展指南
 *
 * ### 添加原生文件选择器 (PHPicker)
 * ```swift
 * import PhotosUI
 *
 * struct FilePickerView: UIViewControllerRepresentable {
 *     func makeUIViewController(context: Context) -> PHPickerViewController {
 *         var config = PHPickerConfiguration()
 *         config.selectionLimit = 0  // 不限数量
 *         let picker = PHPickerViewController(configuration: config)
 *         return picker
 *     }
 * }
 * ```
 *
 * ### 添加推送通知
 * ```swift
 * import UserNotifications
 * UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { ... }
 * ```
 *
 * ### 添加后台传输
 * 在 Info.plist 中添加 UIBackgroundModes: fetch
 * ```swift
 * let config = URLSessionConfiguration.background(withIdentifier: "com.kmp.filetransfer.bg")
 * let session = URLSession(configuration: config)
 * ```
 *
 * ### 添加 Face ID / Touch ID
 * ```swift
 * import LocalAuthentication
 * let context = LAContext()
 * context.evaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, ...) { ... }
 * ```
 */
@main
struct iOSApp: App {
    var body: some Scene {
        WindowGroup {
            ContentView()
        }
    }
}
