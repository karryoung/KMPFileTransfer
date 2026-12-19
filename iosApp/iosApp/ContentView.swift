import SwiftUI
import shared

/**
 * iOS 内容视图
 *
 * 使用 UIViewControllerRepresentable 桥接 Compose Multiplatform UI。
 * ComposeView 内部调用 Kotlin 编译的 MainViewController。
 *
 * ## 桥接原理
 * 1. Compose Multiplatform 编译 iOS Framework 时生成 MainViewController
 * 2. MainViewController 内部运行 Compose UI 渲染引擎
 * 3. 通过 UIViewControllerRepresentable 嵌入 SwiftUI 视图树
 *
 * ## 注意事项
 * - 确保 Xcode Build Phase 中包含 "Compile Kotlin Framework" 步骤
 * - Framework 搜索路径需指向 KMP 编译输出目录
 * - iOS Deployment Target 需 >= 14.1
 */
struct ContentView: View {
    var body: some View {
        // 使用 ComposeView 加载 KMP 的 Compose UI
        ComposeView()
            // 忽略安全区域，让 Compose 全屏渲染
            .ignoresSafeArea(.keyboard)
    }
}

/**
 * Compose UI 桥接视图
 *
 * 将 Kotlin 编译的 Compose ViewController 包装为 SwiftUI 可用的视图。
 */
struct ComposeView: UIViewControllerRepresentable {
    /**
     * 创建 Compose ViewController
     *
     * 调用 shared Framework 中的 MainViewControllerKt.MainViewController()
     * 该函数由 Compose Multiplatform 自动生成
     */
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController()
    }

    /**
     * 更新 ViewController（SwiftUI 状态变化时调用）
     * Compose 内部管理自己的状态，此处无需额外操作
     */
    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {
        // Compose 自行管理 UI 更新
    }
}
