# KMP 跨平台文件传输工具

基于 **Kotlin Multiplatform + Compose Multiplatform** 构建的跨平台文件传输应用，支持 Android、iOS、Desktop (macOS/Windows/Linux) 三端运行，可在设备之间互相传输文件，图片文件按创建时间自动排序。Desktop 端还支持通过 USB 连接 Android/iOS 设备，将相册照片按时间顺序导入到电脑指定目录。

---

## 架构概览

```
┌─────────────────────────────────────────────────────────┐
│                    共享模块 (shared/)                      │
│  ┌──────────┐  ┌──────────┐  ┌──────────┐              │
│  │   Model   │  │ Network  │  │    UI    │              │
│  │ 数据模型  │  │ 网络传输  │  │ Compose  │              │
│  └──────────┘  └──────────┘  └──────────┘              │
│  ┌──────────────────────────────────────────┐           │
│  │         expect/actual 抽象层               │           │
│  │  PlatformFile | FileServer | PeerDiscovery│           │
│  └──────────────────────────────────────────┘           │
├──────────┬──────────────┬───────────────────────────────┤
│ Android  │     iOS      │         Desktop               │
│ actual   │    actual    │          actual               │
│ Java IO  │ POSIX Socket │       Java IO                 │
│ MediaStore│ NSFileManager│    Swing/NIO                  │
└──────────┴──────────────┴───────────────────────────────┘
```

### 核心模块说明

| 模块 | 路径 | 职责 |
|------|------|------|
| **数据模型** | `shared/.../model/` | TransferFile, DevicePeer, TransferState, DevicePhoto |
| **网络层** | `shared/.../network/` | FileServer (TCP), PeerDiscovery (UDP), FileSender, DeviceConnectionManager |
| **平台抽象** | `shared/.../platform/` | PlatformFileManager (expect/actual) |
| **业务逻辑** | `shared/.../AppViewModel.kt` | 共享 ViewModel，管理状态和业务流 |
| **UI 层** | `shared/.../ui/` | Compose Multiplatform 共享 UI + Desktop 设备导入页面 |

### 文件传输协议

```
TCP 端口 9527 (文件传输):
  发送端 → 接收端:
    FILE|文件名|文件大小|创建时间戳\n
    <文件二进制数据>

UDP 端口 9528 (设备发现):
  广播消息: PEER|设备名|IP地址|TCP端口\n
```

---

## 克隆后环境准备

### 1. JDK 17+（推荐 21）

```bash
java -version   # 必须 >= 17
```

- **命令行构建**：Gradle 使用 `JAVA_HOME` 或 `PATH` 上的 `java`。
- **Android Studio**：`Settings → Build Tools → Gradle → Gradle JDK` 选择本机的 JDK 17/21。
- `gradle.properties` 中**不要写死 `org.gradle.java.home` 绝对路径**：该路径只在原作者机器上存在，别人 clone 后 Gradle 会直接启动失败。需要固定本机 JDK 时，请用上面两种方式之一（IDE 设置保存在被忽略的 `.idea/` 中，不会污染仓库）。

### 2. Android SDK

用 Android Studio 打开项目会自动生成 `local.properties`（`sdk.dir=...`，已被 `.gitignore` 忽略）。纯命令行构建需自行创建该文件，或设置 `ANDROID_HOME` 环境变量。

### 3. iOS（仅 macOS）

- Xcode 15+；先执行 `./gradlew :shared:linkDebugFrameworkIosSimulatorArm64`（真机用 `linkDebugFrameworkIosArm64`）。
- iOS 运行时测试在 `shared/build.gradle.kts` 中指定了 `testRuns["test"].deviceId = "iPhone 15"`：本机若没有该机型模拟器，请先创建同名模拟器，或把 `deviceId` 改成你已有的机型。
- Intel Mac 执行 `:shared:iosX64Test`，Apple Silicon 执行 `:shared:iosSimulatorArm64Test`（两者共用 `iosTest` 源集）。

### 4. 提交前自检

```bash
./gradlew :shared:desktopTest :shared:compileDebugKotlinAndroid \
          :shared:compileKotlinIosArm64 :shared:compileKotlinIosSimulatorArm64
```

---

## 各平台运行指南

### Android 平台

#### 环境要求
- Android Studio Hedgehog (2023.1.1) 或更高版本
- JDK 17+
- Android SDK 34
- 最低支持 Android 8.0 (API 26)

#### 运行步骤

```bash
# 1. 用 Android Studio 打开项目
#    File → Open → 选择 kmpTest 目录

# 2. 等待 Gradle 同步完成

# 3. 选择运行配置
#    在顶部工具栏选择 "androidApp" 配置

# 4. 选择目标设备
#    模拟器: 创建 AVD (推荐 Pixel 6, API 34)
#    真机: USB 连接并开启开发者模式

# 5. 点击 Run (▶) 运行
```

#### 代码扩展

**添加原生文件选择器 (推荐)**

在 `MainActivity.kt` 中集成 Activity Result API：

```kotlin
// MainActivity.kt
class MainActivity : ComponentActivity() {
    // 注册文件选择器回调
    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        // uris 是用户选择的文件 URI 列表
        // 可传递给 ViewModel 处理
    }

    fun pickFilesNative() {
        filePickerLauncher.launch("*/*")
    }
}
```

**添加前台服务保持后台运行**

```kotlin
// 新建 FileTransferService.kt
class FileTransferService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = NotificationCompat.Builder(this, "file_transfer")
            .setContentTitle("KMP文件传输")
            .setContentText("正在监听文件传输...")
            .setSmallIcon(R.drawable.ic_notification)
            .build()

        startForeground(1, notification)
        // 启动 FileServer
        return START_STICKY
    }
}
```

**在 AndroidManifest.xml 中注册服务：**

```xml
<service android:name=".FileTransferService"
    android:foregroundServiceType="dataSync" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
```

**添加 EXIF 图片时间读取**

```kotlin
// 在 PlatformActual.kt 中
actual fun getFileCreatedAt(filePath: String): Long {
    return try {
        val exif = ExifInterface(filePath)
        val dateStr = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
        if (dateStr != null) {
            // 解析 EXIF 日期格式: "2024:01:15 14:30:00"
            val sdf = SimpleDateFormat("yyyy:MM:dd HH:mm:ss")
            sdf.parse(dateStr)?.time ?: File(filePath).lastModified()
        } else {
            File(filePath).lastModified()
        }
    } catch (e: Exception) {
        File(filePath).lastModified()
    }
}
```

---

### iOS 平台

#### 环境要求
- macOS 13+
- Xcode 15+
- Kotlin Multiplatform Mobile 插件 (可选)
- iOS 14.1+ 真机或模拟器

#### 运行步骤

```bash
# 1. 先编译 KMP iOS Framework
cd kmpTest
./gradlew :shared:linkDebugFrameworkIosSimulatorArm64
# 真机用: linkDebugFrameworkIosArm64

# 2. Framework 输出位置:
#    shared/build/xcode-frameworks/debug/

# 3. 在 Xcode 中创建 iOS 项目
#    File → New → Project → iOS → App
#    Product Name: iosApp
#    Interface: SwiftUI
#    Language: Swift

# 4. 配置 Framework 搜索路径
#    在 Xcode 项目设置中:
#    Build Settings → Framework Search Paths → 添加:
#    $(SRCROOT)/../shared/build/xcode-frameworks/debug/

# 5. 添加 Build Phase
#    在 Build Phases 中添加 "Run Script":
#    cd "$SRCROOT/.."
#    ./gradlew :shared:embedAndSignAppleFrameworkForXcode

# 6. 将 Swift 源文件拖入 Xcode 项目
#    - iosApp/iosApp/iOSApp.swift
#    - iosApp/iosApp/ContentView.swift

# 7. 选择模拟器/真机，点击 Run (▶)
```

#### 代码扩展

**添加 PHPicker 原生文件选择**

```swift
// 新建 FilePickerView.swift
import PhotosUI

struct FilePickerView: UIViewControllerRepresentable {
    @Binding var selectedImages: [UIImage]

    func makeUIViewController(context: Context) -> PHPickerViewController {
        var config = PHPickerConfiguration()
        config.selectionLimit = 0
        config.filter = .images
        let picker = PHPickerViewController(configuration: config)
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ vc: PHPickerViewController, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    class Coordinator: NSObject, PHPickerViewControllerDelegate {
        let parent: FilePickerView
        init(_ parent: FilePickerView) { self.parent = parent }

        func picker(_ picker: PHPickerViewController,
                    didFinishPicking results: [PHPickerResult]) {
            picker.dismiss(animated: true)
            for result in results {
                result.itemProvider.loadObject(ofClass: UIImage.self) { object, _ in
                    if let image = object as? UIImage {
                        DispatchQueue.main.async {
                            self.parent.selectedImages.append(image)
                        }
                    }
                }
            }
        }
    }
}
```

**添加图片 EXIF 时间读取**

```swift
// 在 Swift 端读取 EXIF 并传给 Kotlin
import ImageIO

func getImageCreationDate(url: URL) -> Date? {
    guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
          let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any],
          let exif = properties[kCGImagePropertyExifDictionary as String] as? [String: Any],
          let dateStr = exif[kCGImagePropertyExifDateTimeOriginal as String] as? String
    else { return nil }

    let formatter = DateFormatter()
    formatter.dateFormat = "yyyy:MM:dd HH:mm:ss"
    return formatter.date(from: dateStr)
}
```

**添加本地推送通知**

```swift
import UserNotifications

func sendFileReceivedNotification(fileName: String) {
    let content = UNMutableNotificationContent()
    content.title = "文件接收完成"
    content.body = "已接收文件: \(fileName)"
    content.sound = .default

    let request = UNNotificationRequest(
        identifier: UUID().uuidString,
        content: content,
        trigger: nil  // 立即触发
    )
    UNUserNotificationCenter.current().add(request)
}
```

---

### Desktop 平台 (macOS / Windows / Linux)

#### 环境要求
- JDK 17+
- Gradle 8.10+ (项目自带 wrapper)

#### 运行步骤

```bash
# 开发模式运行
cd kmpTest
./gradlew :desktopApp:run

# 打包为原生安装包
./gradlew :desktopApp:packageDmg    # macOS → .dmg
./gradlew :desktopApp:packageMsi    # Windows → .msi
./gradlew :desktopApp:packageDeb    # Linux → .deb

# 打包后文件位置:
# desktopApp/build/compose/binaries/
```

#### 代码扩展

**添加系统托盘图标**

```kotlin
// 在 Main.kt 中
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.Toolkit
import java.awt.PopupMenu
import java.awt.MenuItem

fun setupSystemTray(onQuit: () -> Unit) {
    if (!SystemTray.isSupported()) return

    val image = Toolkit.getDefaultToolkit().getImage("icon.png")
    val popup = PopupMenu()
    popup.add(MenuItem("退出").apply {
        addActionListener { onQuit() }
    })

    val trayIcon = TrayIcon(image, "KMP文件传输", popup)
    trayIcon.isImageAutoSize = true
    SystemTray.getSystemTray().add(trayIcon)
}
```

**添加文件拖放支持**

```kotlin
// 在 Main.kt 的 Window 中
import java.awt.dnd.*
import java.io.File

fun enableDragAndDrop(window: java.awt.Window, onFilesDropped: (List<File>) -> Unit) {
    val dropTarget = DropTarget(window, object : DropTargetAdapter() {
        override fun drop(dtde: DropTargetDropEvent) {
            dtde.acceptDrop(DnDConstants.ACTION_COPY)
            @Suppress("UNCHECKED_CAST")
            val files = dtde.transferable
                .getTransferData(DataFlavor.javaFileListFlavor) as List<File>
            onFilesDropped(files)
        }
    })
}
```

**添加菜单栏**

```kotlin
// 在 Main.kt 中
import androidx.compose.ui.window.MenuBar

fun main() = application {
    Window(onCloseRequest = ::exitApplication, title = "KMP 文件传输") {
        MenuBar {
            Menu("文件", mnemonic = 'F') {
                Item("选择文件...", onClick = { /* 打开文件选择器 */ })
                Separator()
                Item("退出", onClick = { exitApplication() })
            }
            Menu("帮助", mnemonic = 'H') {
                Item("关于", onClick = { /* 显示关于对话框 */ })
            }
        }
        App()
    }
}
```

**自定义窗口行为**

```kotlin
import androidx.compose.ui.window.*
import androidx.compose.ui.unit.dp

fun main() = application {
    val state = rememberWindowState(
        width = 800.dp,
        height = 600.dp,
        position = WindowPosition.Aligned(Alignment.Center)
    )

    Window(
        onCloseRequest = ::exitApplication,
        state = state,
        title = "KMP 文件传输",
        resizable = true
    ) {
        // 设置最小窗口尺寸
        window.minimumSize = java.awt.Dimension(400, 500)
        App()
    }
}
```

---

### USB 设备照片导入 (Desktop 专属)

Desktop 端支持通过 USB 连接 Android/iOS 设备，将设备相册中的照片按时间顺序复制到电脑指定目录。

#### 工作原理

```
┌──────────┐     USB      ┌──────────┐
│  Android  │◄───ADB──────│ Desktop  │
│  iOS      │◄─ifuse/idevice│  App   │
└──────────┘              └──────────┘
                           │
                           ▼
                    目标目录/
                    ├── 2024-01-15/
                    │   ├── IMG_001.jpg
                    │   └── IMG_002.jpg
                    └── 2024-01-16/
                        └── IMG_003.jpg
```

#### Android 设备前置条件

1. **安装 ADB** (Android Debug Bridge)：
   ```bash
   # macOS
   brew install android-platform-tools

   # 或通过 Android SDK Manager 安装
   # Android Studio → SDK Manager → SDK Tools → Android SDK Platform-Tools
   ```

2. **设备设置**：
   - 进入「设置 → 关于手机」，连续点击「版本号」7 次开启开发者模式
   - 进入「设置 → 开发者选项」，开启「USB 调试」
   - USB 连接电脑后，在设备上点击「允许 USB 调试」

3. **验证连接**：
   ```bash
   adb devices
   # 应显示类似: XXXXX123  device
   ```

#### iOS 设备前置条件

1. **安装工具链**：
   ```bash
   brew install libimobiledevice
   brew install ifuse
   brew install --cask macfuse  # macOS 需要 macFUSE
   ```

2. **设备设置**：
   - USB 连接电脑
   - 在设备上点击「信任此电脑」并输入密码

3. **验证连接**：
   ```bash
   idevice_id -l
   # 应显示设备 UDID
   ```

#### 使用步骤

1. 启动 Desktop 应用 (`./gradlew :desktopApp:run`)
2. 通过 USB 连接手机
3. 点击底部「导入照片」按钮
4. 选择目标设备
5. 选择目标目录（照片将按日期分文件夹存放）
6. 点击「导入」开始复制

#### 扩展开发

**添加视频导入支持**

修改 `DeviceConnectionManager.kt` 中的文件过滤：

```kotlin
// 在 listPhotos() 中扩展文件类型
val extensions = setOf(
    "jpg", "jpeg", "png", "gif", "bmp", "webp", "heic",
    "mp4", "mov", "avi", "mkv"  // 添加视频格式
)
```

**添加缩略图预览**

```kotlin
// Android: 通过 ADB 获取缩略图
suspend fun getThumbnail(device: ConnectedDevice, photoPath: String): ByteArray {
    return withContext(Dispatchers.IO) {
        val adb = device.adbPath
        // 读取 DCIM 目录中的 .thumbnails 缓存
        val thumbPath = photoPath.replace("DCIM", ".thumbnails")
            .replaceAfterLast('.', "thumb.jpg")
        execCommand("$adb -s ${device.id} pull $thumbPath /tmp/thumb.jpg")
        File("/tmp/thumb.jpg").readBytes()
    }
}
```

**添加 WiFi 无线连接**

```kotlin
// 通过 ADB WiFi 连接（无需 USB）
suspend fun connectWirelessly(ip: String) {
    execCommand("adb connect $ip:5555")
}
```

---

## 项目结构

```
kmpTest/
├── build.gradle.kts              # 根构建脚本（插件版本声明）
├── settings.gradle.kts           # 项目设置（模块注册）
├── gradle.properties             # Gradle 属性配置
├── gradle/wrapper/               # Gradle Wrapper
│
├── shared/                       # ★ 核心共享模块
│   ├── build.gradle.kts          # KMP 多平台配置
│   └── src/
│       ├── commonMain/           # 共享代码（三端通用）
│       │   └── kotlin/com/kmp/filetransfer/
│       │       ├── model/        # 数据模型
│       │       ├── network/      # 网络传输（expect 声明）
│       │       ├── platform/     # 平台抽象（expect 声明）
│       │       ├── ui/           # Compose UI 组件
│       │       ├── App.kt        # UI 入口
│       │       └── AppViewModel.kt  # 业务逻辑
│       ├── androidMain/          # Android actual 实现
│       ├── iosMain/              # iOS actual 实现 (POSIX Socket)
│       └── desktopMain/          # Desktop actual 实现
│           └── kotlin/com/kmp/filetransfer/
│               ├── model/        # DevicePhoto (照片数据模型)
│               ├── network/      # DeviceConnectionManager (USB 设备管理)
│               └── ui/           # DeviceImportScreen (导入页面)
│
├── androidApp/                   # Android 应用入口
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml
│       └── kotlin/.../MainActivity.kt
│
├── iosApp/                       # iOS 应用入口 (Swift)
│   └── iosApp/
│       ├── iOSApp.swift
│       ├── ContentView.swift
│       └── Info.plist
│
└── desktopApp/                   # Desktop 应用入口
    ├── build.gradle.kts
    └── src/main/kotlin/.../Main.kt
```

## 技术栈

| 组件 | 版本 | 说明 |
|------|------|------|
| Kotlin | 2.0.21 | KMP 核心 |
| Compose Multiplatform | 1.7.3 | 跨平台 UI |
| kotlinx.coroutines | 1.9.0 | 异步编程 |
| Android SDK | 34 | Android 平台 |
| iOS Deployment | 14.1+ | iOS 平台 |
| JDK | 17 | Desktop 运行时 |

## 常见问题

**Q: 设备之间无法发现对方？**
- 确保所有设备连接在同一 WiFi 网络
- 检查防火墙设置，确保 UDP 9528 端口未被阻止
- 点击"刷新设备"按钮重新扫描

**Q: 文件传输失败？**
- 确认接收端应用正在运行（服务器已启动）
- 检查 TCP 9527 端口是否被占用
- 查看控制台日志获取详细错误信息

**Q: iOS 编译报错？**
- 确保先运行 `./gradlew :shared:linkDebugFrameworkIosSimulatorArm64`
- 检查 Xcode Framework Search Paths 配置
- 确认 Build Phase 中包含 KMP Framework 编译脚本

**Q: Desktop 检测不到 USB 设备？**
- Android: 确认 `adb devices` 能显示设备，且状态为 `device`（非 `unauthorized`）
- iOS: 确认 `idevice_id -l` 能显示设备 UDID，且设备已信任此电脑
- 检查 USB 线是否支持数据传输（非仅充电线）

**Q: 导入照片时部分文件失败？**
- 某些 Android 设备对 `find -printf` 命令支持不完整，程序会自动回退到 `ls -lR` 解析
- 已导入的照片会自动跳过（增量导入），重新运行即可补全失败的文件
- 查看控制台输出获取具体失败原因
