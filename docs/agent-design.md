# KMP 文件传输工具 · 内置 AI Agent 设计方案

> 状态：设计草案（已随实施更新）
> 更新日期：2026-12-14
> 范围：在现有 KMP 跨平台文件传输工具中，内置一个由 LLM function-calling 驱动的 AI Agent，支持**自然语言/语音**驱动跨端文件传输、USB 相册导入，并具备**本地相册/文件内容的智能识别与检索**能力。
> 目标平台：Android、iOS、Desktop(macOS/Windows/Linux)，Agent 逻辑在 `commonMain` 共享。

---

## 0. TL;DR（结论摘要）

- **可行性**：项目现有能力（设备发现、文件收发、USB 相册导入、跨端文件读写）本身就是一组「可被编排的工具」，非常适合在其上叠加 Agent 层。
- **架构原则**：**Agent 只做编排，不碰底层**。所有实际动作仍走现有的 `AppViewModel` / `DeviceConnectionManager` / `PlatformFileManager`；Agent、语音、内容识别都是**纯增量、可插拔、可离线单测**的模块，通过 `LlmClient` / `expect-actual` 抽象隔离平台差异。
- **三大能力**分层叠加：
  1. **Agent 编排层**（commonMain）：function-calling 循环 + 工具注册表 + 人在环确认门。
  2. **语音输入层**：STT 适配器，把语音转文字后复用同一个 `AgentEngine`。
  3. **感知/内容识别层**：后台增量索引 + 检索工具，支持「按内容找照片/文件」。
- **模型路线（推荐）**：Desktop 与开发期默认走 **云端 OpenAI 兼容端点**（DeepSeek / 通义千问，低价、tool-calling 可靠）；移动端优先 **系统级端侧模型**（Gemini Nano / Apple Foundation Models，免费、包体≈0），老设备**回退云端 API**；provider 运行时可切。（**不采用** Ollama 等本地 LLM 服务，理由见 §9。）
- **安全红线**：现有 `execCommand` 用 `sh -c` 拼接字符串，一旦参数来自自然语言就是**命令注入**风险；必须先做 argv 化 + 路径白名单校验，写操作一律走**人工确认门**。

---

## 1. 现状盘点（集成锚点）

| 现有能力 | 位置 | Agent 可复用点 |
|---|---|---|
| 设备发现 | `AppViewModel.startDiscovery()` / `discoveredPeers` | 列出局域网设备作为传输目标 |
| 文件发送 | `AppViewModel.pickAndSendFile(peer)` / `FileSender.sendFile(...)` | 发送到指定设备，带进度回调 |
| 文件接收 | `FileServer` + `onFileReceived` / `receivedFiles` | 已收文件按时间排序，可查询 |
| 跨端文件读写 | `PlatformFileManager`(expect/actual) | 读取/保存/元数据（仅有交互式 `pickFiles()`） |
| USB 相册导入 | Desktop `DeviceConnectionManager.detectDevices()/listPhotos()/importPhotos()` | Desktop 专属，按日期分目录、增量跳过 |
| 导航 | `App.kt` `Screen{HOME,FILE_LIST}` + `when` | 轻量导航，易加新页面 |

技术栈：Kotlin 2.0.21 · Compose Multiplatform 1.7.3 · coroutines 1.9.0 · Gradle 8.13 · AGP 8.2.2 · JVM 17 · Android minSdk 26 / compileSdk 34 · iOS 14.1+。依赖用直接字符串声明（无 version catalog）。

> 关键缺口：`PlatformFileManager` 目前只有交互式 `pickFiles()`，**没有可编程枚举文件的方法**，Agent 按条件选文件需要补 `listFiles(...)`。

---

## 2. 整体架构

```
                 语音 ──STT──┐
                            ▼
                 ┌──────── AgentScreen (Compose, commonMain) ────────┐
                 │ 聊天流 / 思考中 / 工具进度 / 危险操作确认弹窗        │
                 └──────────────▲──────────────────────┬─────────────┘
                                │ StateFlow<AgentUiState>│ 输入 / 确认
                 ┌──────────────┴──────────────────────▼─────────────┐
                 │                  AgentViewModel                     │
                 │  ┌────────────── AgentEngine（function-calling 循环）┐│
                 │  │ messages ⇄ LlmClient ⇄ toolCalls ⇄ ToolRegistry   ││
                 │  │        ↑ 人在环确认 gate（CompletableDeferred）    ││
                 │  └───────────────────────────────────────────────────┘│
                 └──────┬───────────────────┬───────────────────┬────────┘
              common tools          platformTools(expect)   perception tools
                        │                   │                   │
     ┌──────────────────▼───┐   ┌───────────▼──────────┐  ┌─────▼──────────────────────┐
     │ 复用 AppViewModel：   │   │ android/ios: 空       │  │ semantic_search             │
     │ list_peers /          │   │ desktop: USB 工具     │  │ analyze_image               │
     │ send_files_to_peer /  │   │  detect_usb_devices / │  │ extract_file_text           │
     │ list_received_files / │   │  list_device_photos / │  │ build_content_index         │
     │ list_local_files      │   │  import_photos        │  └─────┬───────────────────────┘
     └───────────────────────┘   └───────────────────────┘        │
                                                    ┌─────────────▼──────────────────────┐
                                                    │ Perception 感知层 (expect/actual)    │
                                                    │ ContentAnalyzer: labels/ocr/docText │
                                                    │ ContentIndexer → ContentIndex(JSON)  │
                                                    │ ContentSearcher / LabelLexicon       │
                                                    └──────────────────────────────────────┘
        LlmClient = Ktor(OpenAI 兼容 /chat/completions，支持多模态) → 云端(DeepSeek/通义/OpenAI) / 系统级端侧(Gemini Nano/Apple FM)
```

设计要点：
- **编排、语音、感知三层解耦**：语音是 AgentEngine 前的输入适配器；感知层以「新工具 + 后台索引管线」接入，二者都不改动编排/确认/安全设计。
- **平台差异全部走 expect/actual**：`platformTools()`、`ContentAnalyzer`/`ContentIndex`、`SecretStore`、STT 等，与项目现有模式一致。

---

## 3. 模块分层与新增文件清单

路径均在 `shared/src/...`：

| 文件 | 源集 | 职责 |
|---|---|---|
| `agent/dto/ChatModels.kt` | common | `ChatMessage`/`ToolCall`/`ToolSchema`/`ChatResponse`/`ContentPart` DTO（`@Serializable`） |
| `agent/LlmClient.kt` | common | `interface LlmClient` + `OpenAiCompatClient`(Ktor)，支持多模态 content；`chatStream` 解析 SSE 流（默认实现回退一次性 `chat`） |
| `agent/StreamAccumulator.kt` | common | 聚合流式 `delta.content` 与分片 `tool_calls`，产出完整 `ChatResponse` |
| `agent/AgentTool.kt` | common | `AgentTool` 接口、`ToolResult`、`ToolContext` |
| `agent/ToolRegistry.kt` | common | name→tool 映射，生成 `tools` schema，dispatch |
| `agent/AgentEngine.kt` | common | **核心循环**：调模型→执行工具→回填→收敛；确认门、步数上限 |
| `agent/AgentUiState.kt` | common | sealed：`Idle/Thinking/Streaming/ExecutingTool/AwaitingConfirm/Done/Error` |
| `agent/AgentViewModel.kt` | common | 持有 engine+registry，暴露 `StateFlow<AgentUiState>`，转发确认/进度 |
| `agent/tools/TransferTools.kt` | common | `list_peers`/`list_received_files`/`list_local_files`/`send_files_to_peer` |
| `agent/PlatformTools.kt` | common | `expect fun platformTools(ctx): List<AgentTool>` |
| `agent/PlatformTools.android.kt` / `.ios.kt` | android/ios | 移动端专属工具：`list_device_photos`（本机相册：Android MediaStore / iOS PHAsset，原图导出到应用缓存，路径可直接发送） |
| `agent/tools/MobilePhotoTools.kt` | android/ios | 相册查询与导出实现（权限校验/授权弹窗、since/limit、缓存去重） |
| `agent/tools/UsbImportTools.kt` + `PlatformTools.desktop.kt` | desktop | `detect_usb_devices`/`list_device_photos`/`import_photos` |
| `platform/SecretStore.kt` + actual×3 | common/各端 | 键值安全存储（Android Keystore AES/GCM + SharedPreferences / iOS Keychain / Desktop 0600 文件） |
| `agent/AgentConfigStorage.kt` | common | provider 配置 JSON 序列化存取（load/save/clear，失败静默降级） |
| `voice/SpeechToText.kt` + actual×3 | common/各端 | STT expect/actual（原生识别 / Whisper / 系统听写兜底） |
| `perception/ContentAnalyzer.kt` + `ContentAnalyzer.android.kt` / `.ios.kt` / `.desktop.kt` | common/各端 | `ContentAnalyzer` 接口（图片打标/OCR/文档正文）+ `expect fun createContentAnalyzer()` 三端 actual |
| `perception/ContentIndex.kt` | common | 索引存储接口（`load/upsert/remove/clear`）+ `InMemoryContentIndex` + 旧 `JsonFileContentIndex` 降级实现；`expect fun perceptionIndexPath()` / `contentIndexDbPath()` / `createContentIndex()` 三端 actual |
| `perception/SqlContentIndex.kt` | common | SQLDelight SQLite 索引实现（`contentItem` / `contentLabel` 两表，标签 position 保序，embedding BLOB，Mutex + 后台调度器，事务批量写入） |
| `perception/LegacyJsonMigratingContentIndex.kt` | common | 旧 `content_index.json` → SQLite 一次性迁移（数据库为空时导入并归档为 `.bak`，损坏/已有数据不阻塞） |
| `perception/db/Content.sq` | common | SQLDelight schema 与查询（select/upsert/remove/clear；标签表按 itemPath+label 主键、label 索引） |
| `perception/LabelLexicon.kt` | common | 中文检索词 → 英文图片标签词典（去填充词；多字词条允许包含匹配，单字仅精确匹配；含季节/主题词如春天→花/植物/花瓣的映射） |
| `perception/ContentIndexer.kt` | common | 增量索引管线（mtime+size 跳过、能力降级、目录内剪枝、单文件失败不中断、进度回调） |
| `perception/ContentSearcher.kt` | common | 离线关键词检索与打分（标签 +3 / OCR·正文 +2 / 文件名 +1；kind/since/topK） |
| `perception/Perception.kt` | common | `class Perception(analyzer, index)` 聚合，注入 `AgentViewModel` 与 `ToolContext` |
| `agent/tools/PerceptionTools.kt` | common | `build_content_index`、`semantic_search`（P-B 已落地；`analyze_image`/`extract_file_text` 属 P-A，未实现） |
| `ui/AgentScreen.kt` | common | 聊天 UI + 确认弹窗 + 进度 |
| `commonTest/agent/AgentEngineTest.kt` | commonTest | 用 `FakeLlmClient` 测循环/确认/收敛（**离线**） |

**改动的现有文件**：
- `App.kt`：`Screen` 加 `AGENT`，`when` 加分支。
- `ui/HomeScreen.kt`：加「AI 助手」入口按钮。
- `platform/PlatformFile.kt`：`PlatformFileManager` 新增 `suspend fun listFiles(dir, ext?, since?): List<TransferFile>`（含三端 actual）。
- Desktop `DeviceConnectionManager.kt`：新增安全执行变体 `execArgv(argv: List<String>)`（见 §11）。
- 根 `build.gradle.kts` 与 `shared/build.gradle.kts`：加插件与依赖（见 §12）。

---

## 4. 技术选型

| 关注点 | 选型 | 理由 |
|---|---|---|
| 跨端 HTTP | **Ktor Client 3.0.x**（Android=OkHttp / iOS=Darwin / Desktop=CIO） | KMP 官方方案，一套 `LlmClient` 三端复用 |
| JSON | **kotlinx-serialization-json 1.7.3** | 与 Ktor content-negotiation 无缝，DTO 全 `@Serializable` |
| LLM 协议 | **OpenAI 兼容 `/v1/chat/completions` + `tools`**（可选多模态 `image_url`） | 最大公约数：DeepSeek / 通义 / OpenAI 等均兼容，一套 `LlmClient` 通吃 |
| 编排范式 | Function-calling 循环 | 结构化、可靠、易测试 |
| 本地索引存储 | **P-B 用单 JSON 文件**（`JsonFileContentIndex`）；规模化/向量检索再上 SQLDelight（+ 暴力余弦 / sqlite-vec/usearch） | P-B 只存标签/OCR/正文文本，无 SQL 查询需求，避免 SQLDelight 跨端驱动与 native 依赖；`IndexedItem.embedding` 字段已预留 |
| 端侧 ML | Android ML Kit/MediaPipe · iOS Vision/CoreML/NL · Desktop DJL/ONNX/Tesseract | 分平台 expect/actual，允许降级 |
| Provider 配置 | baseUrl/model/apiKey 运行时可配 | 切换 provider 不动编排层 |

---

## 5. Agent 引擎设计

### 5.1 工具接口

```kotlin
interface AgentTool {
    val name: String
    val description: String                 // 给模型看的用途说明
    val parameters: JsonObject              // JSON Schema
    val requiresConfirmation: Boolean       // 有副作用/危险 → true
    suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult
}

data class ToolResult(val ok: Boolean, val content: String)   // content 回填给模型（超长需截断）

class ToolContext(
    val viewModel: AppViewModel,
    val onProgress: (Float) -> Unit,
    val confirmationGate: ConfirmationGate,   // 人在环
    val platform: PlatformKind,
)
```

### 5.2 引擎循环（骨架）

```kotlin
class AgentEngine(
    private val llm: LlmClient,
    private val registry: ToolRegistry,
    private val ctx: ToolContext,
    private val maxSteps: Int = 12,   // 最后一步禁用工具，引导模型直接收尾
) {
    private val messages = mutableListOf<ChatMessage>()

    suspend fun run(userInput: String, emit: (AgentUiState) -> Unit) {
        if (messages.isEmpty()) messages += ChatMessage.system(SYSTEM_PROMPT)   // 角色 + 可用工具 + 安全约束
        messages += ChatMessage.user(userInput)                                  // 历史跨轮保留
        repeat(maxSteps) {
            emit(AgentUiState.Thinking)
            val resp = llm.chat(messages, registry.schemas())
            val msg = resp.firstChoiceMessage
            messages += msg
            val calls = msg.toolCalls
            if (calls.isNullOrEmpty()) { emit(AgentUiState.Done(msg.content)); return }
            for (call in calls) {
                val tool = registry[call.function.name] ?: continue
                val args = call.function.argumentsJson
                if (tool.requiresConfirmation) {
                    emit(AgentUiState.AwaitingConfirm(tool, args))
                    if (!ctx.confirmationGate.await()) {          // 挂起等 UI 批准
                        messages += ChatMessage.toolResult(call.id, "用户取消了该操作"); continue
                    }
                }
                emit(AgentUiState.ExecutingTool(tool.name))
                val r = runCatching { tool.execute(args, ctx) }
                    .getOrElse { ToolResult(false, "执行异常: ${it.message}") }
                messages += ChatMessage.toolResult(call.id, r.content.truncate(MAX_RESULT_CHARS))
            }
        }
        emit(AgentUiState.Error("已达最大步数，请细化指令"))
    }
}
```

- `AgentViewModel` 把 `emit` 收敛成 `StateFlow<AgentUiState>`，与现有 `_transferProgress`/`_statusMessage` 模式一致。
- `ConfirmationGate` = `CompletableDeferred<Boolean>`，UI 点「允许/取消」时 complete。
- **步数护栏（已优化）**：默认 `maxSteps` 从 8 提升到 12（每次模型回复算 1 步，同一条回复里的多个并行工具调用只占 1 步）；最后一步不再向模型提供工具 schema，引导模型基于已有工具结果直接收尾，通常不再出现完成查询却因步数耗尽报错的情况。`SYSTEM_PROMPT` 鼓励把互不依赖的调用放进同一回复并行发起，减少往返轮次。
- **多轮上下文治理**（已实现）：历史按 `maxHistoryChars`（默认 24k 字符，≈token 预算代理）裁剪——只在 `user` 轮次边界整轮丢弃，system 与最近一轮始终保留，`assistant(tool_calls)→tool` 配对不被拆散；`run` 的 `finally` 里修复异常中断（如确认挂起被取消）留下的悬空 `tool_calls`，避免下一轮请求被端点拒绝。

### 5.3 UI 状态机

`Idle → Thinking →（ExecutingTool | AwaitingConfirm）→ …循环… → Done | Error`

---

## 6. 工具（Tool）设计

### 6.1 清单

| tool | 平台 | 确认 | 映射 |
|---|---|---|---|
| `list_peers` | 全端 | 否 | `AppViewModel.discoveredPeers.value` |
| `list_received_files` | 全端 | 否 | `AppViewModel.receivedFiles.value` |
| `list_local_files(dir, ext?, since?)` | 全端 | 否 | 新增 `PlatformFileManager.listFiles` |
| `send_files_to_peer(peerId, filePaths)` | 全端 | **是** | `FileSender.sendFile` + 进度 |
| `detect_usb_devices` | Desktop | 否 | `DeviceConnectionManager.detectDevices()` |
| `list_device_photos(deviceId?, since?, limit?)` | Desktop / Android / iOS | 否 | Desktop：USB 设备相册 `listPhotos()`；移动端：本机相册（MediaStore / PHAsset）查询并导出缓存副本 |
| `import_photos(deviceId, photoPaths, targetDir)` | Desktop | **是** | `importPhotos(onProgress=…)` |
| `search_photos(query, kind?, topK?, since?)` | 全端 | 否 | Android MediaStore / iOS Photos / Desktop DCIM 元数据检索 |
| `semantic_search(query, kind?, since?, topK?)` ✅ | 全端 | 否 | 感知层 `ContentSearcher.search`（离线关键词/标签检索，索引未建时引导先 build） |
| `analyze_image(path)` ⬜（P-A） | 全端 | 否 | 按需理解：端侧打标/OCR 或云端 VLM |
| `extract_file_text(path)` ⬜（P-A） | 全端 | 否 | `ContentAnalyzer.extractDocText` / OCR，可接 LLM 总结 |
| `build_content_index(dir?, limit?)` ✅ | 全端 | 否(重计算，进度回传) | `ContentIndexer.run`，默认应用接收目录，只写本机索引；重复调用自动增量跳过已索引未变文件 |

### 6.2 Schema 示例（`import_photos`）

```json
{"type":"function","function":{
  "name":"import_photos",
  "description":"把已连接 USB 设备相册中的照片按日期导入到电脑目录",
  "parameters":{"type":"object","properties":{
    "deviceId":{"type":"string","description":"来自 detect_usb_devices 的设备 id"},
    "photoPaths":{"type":"array","items":{"type":"string"},"description":"来自 list_device_photos 的 devicePath"},
    "targetDir":{"type":"string","description":"绝对路径，必须在用户已授权目录内"}
  },"required":["deviceId","photoPaths","targetDir"]}}}
```

> **参数设计原则**：尽量用**枚举/id 引用**（`deviceId`、`photoPaths` 均来自上一步工具输出），避免让模型自由拼字符串——既提升准确率，也是命令注入的第一道防线（§11）。

---

## 7. 语音输入层（STT）

语音只是 `AgentEngine` 前的**输入适配器**：`录音 → 转文字 → agent.run(text)`，不影响编排层。

| 方式 | 收费 | 离线 | 安装包增量 | 落地 |
|---|---|---|---|---|
| **系统输入法听写** | 免费 | 视系统 | **0**（不写代码） | P0 最快验证；Android/iOS 直接可用，Desktop 弱 |
| **平台原生 STT**（expect/actual） | 免费 | Android/iOS 可离线 | 小 | Android `SpeechRecognizer` / iOS `SFSpeechRecognizer` / **Desktop 无原生→Whisper** |
| **云端 STT**（Whisper API 等） | **收费** | 否 | 0 | 三端一致、准确率高，联网+隐私 |

```kotlin
// commonMain voice/SpeechToText.kt（V1 已落地）
interface SpeechToText {
    val isSupported: Boolean                                 // false 时 UI 隐藏麦克风入口
    suspend fun listenAndTranscribe(lang: String = "zh-CN"): String
}
expect fun createSpeechToText(): SpeechToText
```

> 与早期草案（`expect class` + `transcribe(audio: ByteArray)`）的差异：两端原生 API 都是「边录边识别」，因此 V1 把麦克风采集与识别合并进 actual，接口只暴露一次挂起调用；若后续 Desktop 接 Whisper 需要复用录音，再拆独立的录音层。识别结果填入输入框，仍走正常 `send()` 流程。

推荐路径：**P0 用系统听写（零成本验证语音链路）→ P1 接原生 STT**（移动端免费离线，Desktop 可选 Whisper）。录音用 expect/actual 封装麦克风采集。

### 7.1 V0 系统听写验证步骤（零代码链路）

代码侧已打通「听写文本一键提交」：输入框绑定软键盘发送动作（`ImeAction.Send`），Desktop 额外支持 `Cmd/Ctrl+Enter`；提交路径由 `AgentScreenUiTest.imeSendAction_submitsMessageAndClearsInput` 覆盖。

| 平台 | 开启听写 | 验收步骤 |
|---|---|---|
| Desktop（macOS） | 系统设置 → 键盘 → 听写（默认快捷键双击 Fn / 🌐）；本机当前为关闭状态（`AppleDictationAutoEnable=0`） | 智能模式聚焦输入框 → 双击 Fn 说「局域网里有哪些设备」→ 文本入框后按 `Cmd+Enter` 发送 |
| Android | Gboard 键盘麦克风键（需系统语音服务） | 输入框听写 → 键盘「发送」动作直接提交 |
| iOS | 键盘麦克风键（需启用听写） | 输入框听写 → 键盘 Return 提交 |

自动化边界：听写依赖本地麦克风与系统语音服务，无法进 CI；须按上表在三端各人工跑一遍「说 → 文字 → Agent 工具调用」链路。

### 7.2 V1 原生 STT 实现（已落地）

| 平台 | 实现 | 权限 | 说明 |
|---|---|---|---|
| Android | 优先经透明代理 Activity 调起系统语音识别界面（`RecognizerIntent.ACTION_RECOGNIZE_SPEECH`，`EXTRA_PREFER_OFFLINE=true`）并回传 `EXTRA_RESULTS`；无识别界面时回落到应用内 `SpeechRecognizer` | Manifest `RECORD_AUDIO` + `MainActivity` 运行时请求（兜底路径使用） | MIUI 会拦截第三方应用 `bindService` 到系统识别服务（`AutoStart Reject`），走系统界面可绕开且系统识别体验一致；兜底路径通过 PackageManager 校验/解析真实存在的 `RecognitionService` 组件（修复 MIUI 设置指向过期组件）并带 8s 启动看门狗；错误映射为中文提示（权限/网络/无匹配/超时/忙/取消） |
| iOS | `SFSpeechRecognizer` + `AVAudioEngine`（`installTap` 缓冲喂 `SFSpeechAudioBufferRecognitionRequest`） | Info.plist `NSMicrophoneUsageDescription` + `NSSpeechRecognitionUsageDescription`；进页面首次触发语音识别/麦克风两级系统授权 | 回调统一回主线程收敛；取消协程即停引擎、移除 tap、取消任务；iOS 13+ 支持端侧离线模型 |
| Desktop | 无系统原生 API → `isSupported=false` | — | UI 隐藏「语音」按钮，继续用 V0 系统听写 |

UI 行为：`AgentViewModel.toggleVoiceInput()` 首次点击开始识别（按钮变「停止」，占位符「正在听，请说话…」），识别完成后若模型已配置且空闲，自动把识别文本与输入框已有草稿合并后直接 `send()`（说 → 文字 → Agent 执行），发送后清空输入框；若未配置模型或正忙，则把文本追加到输入框等待手动发送（`LaunchedEffect(voiceText)` 取走即复位，避免重组重复处理）；识别中再点「停止」取消并丢弃本次结果；Agent 忙碌时按钮禁用；失败以系统消息入会话（如「语音识别失败：缺少麦克风权限…」）。

人工验收：Android/iOS 打开智能模式 → 点「语音」→ 首次按系统弹窗授权麦克风（iOS 另有语音识别授权；Android 若进入系统识别界面则在其中说话/点「说完了」）→ 说「局域网里有哪些设备」→ 识别文本自动发送（未配置模型/忙时回填输入框）。Desktop 无按钮（`desktopActual_hidesMicButton` 覆盖）。

---

## 8. 感知 / 内容识别层

区分两种查询模式：

- **检索式**（"找海边的照片""找含发票的 PDF"）→ 需**预先全量建索引**，查询时向量/关键词检索。
- **按需理解式**（"这张照片里有什么""这份合同讲了啥"）→ 针对**单文件**实时分析，无需索引。

### 8.1 两档实现（取舍）

- **Tier 1（轻，先做）**：端侧**打标 + OCR → 文本化 → 文本检索**。每张图变成 `标签[beach,sunset,person] + OCR文本`，"海边"= 标签/文本匹配。**不需要 CLIP**，模型几 MB~几十 MB，iOS 用系统 Vision **零额外体积**。缺点：受标签体系限制，中文/小众语义弱。
- **Tier 2（重，更强）**：**CLIP/MobileCLIP 跨模态向量检索**。真正"文字查图"，任意语义。代价：每端一个 CLIP 模型（~50~150MB）+ 向量索引 + 碎片化维护。

### 8.2 分平台选型（P-B 实际落地）

| 能力 | Android（已落地） | iOS（已落地，编译验证） | Desktop(JVM)（已落地） |
|---|---|---|---|
| 图像打标(Tier1) | ML Kit Image Labeling `17.0.9`（bundled 模型） | Vision `VNClassifyImageRequest`（系统自带，0 额外体积） | 未实现（`labels=false` 降级） |
| OCR(Tier1) | ML Kit Text Recognition Chinese `16.0.1`（bundled，中英混合） | Vision `VNRecognizeTextRequest`（zh-Hans + en-US，accurate） | 未实现（`ocr=false` 降级） |
| 文档正文 | txt/md 直读；PDF 用 `PdfRenderer` 渲染前 3 页（2x 缩放）→ OCR（`PdfRenderer` 只能光栅化，**不能**直接抽文字层；扫描件与文字版 PDF 同一路径） | txt/md 直读；PDF 用 PDFKit `PDFDocument.string` 取文本层 | txt/md 直读；PDF 用 PDFBox `2.0.37` `PDFTextStripper` |
| 图像向量(Tier2) | 未实现（P-C） | 未实现（P-C） | 未实现（P-C） |
| 文本向量 | 未实现（P-B 采用关键词 + 词典，非向量） | 同左 | 同左 |

- **Android 图片预处理**：按最大边 2048 采样解码（`inSampleSize`），并读取 `android.media.ExifInterface` 应用 90/180/270 旋转，避免大图 OOM 与旋转导致 OCR 失败。
- **Android bundled 模型代价**：不依赖 Google Play 服务（无 GMS 机型可用），但 native OCR pipeline 随 APK 分发（arm64 两个 `.so` 各约 11MB，debug 包含 4 个 ABI 时 `androidApp-debug.apk` 约 96MB）；后续可通过 ABI split / 仅保留 arm64 / release minify 压缩体积。
- **能力降级**：`AnalyzerCapabilities(labels, ocr, docText)` 描述各端实际能力；缺少能力的文件仍写入仅含文件名/大小/时间的元数据条目，并计入 `IndexRunReport.unsupported`。
- **权限/上架**：iOS Info.plist 需声明相册/相机读取说明后再启用 Vision 分析用户相册图片（P-B 当前仅处理调用方传入的本地路径）；Desktop 无新增 native 依赖（PDFBox 纯 Java）。

### 8.3 接口与索引管线（已落地实现）

```kotlin
// commonMain 感知层 expect/actual
data class AnalyzerCapabilities(val labels: Boolean = false, val ocr: Boolean = false, val docText: Boolean = false)
data class ImageAnalysis(val labels: List<String> = emptyList(), val ocrText: String = "")
interface ContentAnalyzer {
    val capabilities: AnalyzerCapabilities
    suspend fun analyzeImage(path: String): ImageAnalysis
    suspend fun extractDocText(path: String): String?
}
expect fun createContentAnalyzer(): ContentAnalyzer

@Serializable
data class IndexedItem(
    val path: String, val name: String, val size: Long, val mtime: Long, val kind: String, // photo / document
    val labels: List<String> = emptyList(), val ocrText: String = "", val docText: String = "",
    val embedding: List<Float>? = null, // 预留给 P-C
)
interface ContentIndex {
    suspend fun load(): List<IndexedItem>                 // SqlContentIndex（SQLite；旧 JsonFileContentIndex 仅作降级）
    suspend fun upsert(items: List<IndexedItem>)          // 按 path 事务更新主表与标签
    suspend fun remove(paths: Set<String>)
    suspend fun clear()
}
expect fun perceptionIndexPath(): String                  // 旧 JSON 路径（迁移来源）
expect fun contentIndexDbPath(): String                   // SQLite 路径
expect fun createContentIndex(): ContentIndex             // SQLDelight 驱动 + 旧 JSON 迁移包装

class ContentIndexer(analyzer, index, maxTextChars = 2000, maxLabels = 12) {
    suspend fun run(files: List<TransferFile>, scopeDir: String? = null, force: Boolean = false,
                    pruneStale: Boolean = true,
                    onProgress: (done: Int, total: Int) -> Unit): IndexRunReport
}
class ContentSearcher(index, maxTopK = 30) {
    suspend fun search(query: String, kind: String? = null, since: Long? = null, topK: Int = 10): List<SearchHit>
}
```

**索引存储（SQLite / SQLDelight 2.1.0）**：`Content.sq` 定义 `contentItem`（path 主键、name/size/mtime/kind/ocrText/docText/embedding BLOB/updatedAt）与 `contentLabel`（itemPath+label 主键、position 保持原始标签顺序、label 索引）；`SqlContentIndex` 通过事务批量写入、只更新变化行、Mutex 串行化并切后台调度器。三端驱动：Android `AndroidSqliteDriver`、Desktop `JdbcSqliteDriver`（数据库不可用时降级旧 JSON）、iOS `NativeSqliteDriver`（系统 SQLite/SQLiter）。
路径：Android `databases/content_index.db`；iOS `Application Support/databases/content_index.db`；Desktop `~/.kmp-filetransfer/content_index.db`。旧 JSON 路径保持 `filesDir/content_index.json` / `Application Support/KMPFileTransfer/content_index.json` / `~/.kmp-filetransfer/content_index.json`，`LegacyJsonMigratingContentIndex` 在首次访问且数据库为空时一次性导入旧记录并归档为 `.bak`，不触发重新识别。
**增量判定**：同 path 且 `kind`、`mtime`（`TransferFile.createdAt`）、`size` 未变则跳过（不做全文件 hash，MVP 取最低成本近似），直接复用本地持久化索引中的标签/OCR/正文，不重新跑端侧识别也不重写索引文件；新增/修改的文件才分析并增量写回。剪枝仅清理 `scopeDir`/本批文件所在目录内已消失的旧条目；当本批文件数达到 `limit`（列表可能被截断）时传 `pruneStale=false`，避免误删已有索引。`ContentIndexer.force=true` 仅保留给内部/未来设置页重建，不再向模型暴露。
**检索**：`LabelLexicon` 把「海边/发票/合同/猫…」映射到图片标签英文词（如 海边→beach/sea/ocean/coast/sand…），也把季节/主题词映射为画面线索（春天→spring/flower/blossom/petal/plant…，樱花→flower/blossom/petal/branch/plant…），并允许语音转写同音错词中提取主题词（如“葱樱花”命中“樱花”）；去掉「帮我找」「的照片」等填充词；多字词条允许包含匹配，**单字词条只允许精确匹配**（避免"上海"误扩展出 sea/beach）。打分：标签命中 +3、OCR/正文子串（关键词长度 ≥2）+2、文件名子串 +1；多 token OR，按 score 降序、mtime 降序取 topK；`kind=photo/document`、`since` 过滤 mtime。

**工具**（`PerceptionTools.kt`，与其它工具同注册表；只读用户文件、只写本机私有索引，**无需确认门**；命中路径传给 `send_files_to_peer` 时仍走确认门）：
- `build_content_index(dir?, limit?=200 上限 500)`：默认目录为应用接收文件目录；不暴露 `force`，模型重复调用也会自动增量跳过已索引且未变化的文件（忽略模型额外传入的 `force`），避免普通搜索反复全量打标/OCR；进度经 `ToolContext.perception` + `ctx.onProgress` 回传 UI；摘要含扫描/索引/跳过（复用本地索引）/清理/不支持/失败数。
- `semantic_search(query, kind?=photo|document, since?, topK?=10 上限 30)`：索引为空时返回「尚未建立内容索引，请先调用 build_content_index」引导模型补建；命中返回 `- 名称（kind，size 字节，时间=mtime）路径=... 命中：标签[...]/文字命中“...”/文件名命中“...”`；命中的图片（`kind=photo`）路径同时经 `ToolResult.imagePaths` 回传，由 `AgentEngine` 去重累积到 `AgentUiState.Done.images` → `UiChatMessage.images`，对话气泡直接渲染缩略图条与「查看全部 N 张图片」按钮（点击弹出双列图片列表弹窗；点某项进入 `ImageViewerPage` 全屏详情页展示完整大图 + 底部信息行：文件名/路径/格式/大小/尺寸/拍摄时间/地点/修改时间；列表顶部可按「拍照时间/地点/文件名/大小/修改时间」排序并切换降序/升序，缺少时间或 GPS 的项始终排最后，EXIF 解析由纯 Kotlin `ui/ExifParser.kt` + 三端 `ui/ImageInfo.kt` actual 提供，地点当前仅展示 EXIF GPS 经纬度不做逆地理编码）；本地图片解码由 `ui/LocalImage.kt` 的 `expect fun decodeLocalImage` 三端 actual 实现（Android BitmapFactory+ExifInterface、Desktop/iOS Skia）。
- `SYSTEM_PROMPT` 第 5 条约束：按内容找照片/文件先 `semantic_search`，提示未建索引或刚新增相册照片时先 `list_device_photos` 导出再对目录调用 `build_content_index` 做增量同步；第 6 条鼓励并行工具调用、达到目标立即收尾。`semantic_search` 无命中提示也不再引导 `force=true`，而是提示增量同步新增文件。

**按需理解（P-A，未实现）**：`analyze_image` / `extract_file_text` 走云端 VLM 的部分尚未落地；如需多模态 `LlmClient`，预留扩展方向如下：

```kotlin
sealed interface ContentPart {
    data class Text(val text: String) : ContentPart
    data class ImageBase64(val data: String) : ContentPart
    data class ImageUrl(val url: String) : ContentPart
}
// ChatMessage.content 支持 List<ContentPart>
```

### 8.4 典型流程

- **检索式（离线，已落地）**："找海边的照片发给张三" → `semantic_search(query=海边, kind=photo)`（未建索引时先 `build_content_index`）→ 命中列表 →（**确认门**）`send_files_to_peer(张三, paths)`。
- **按需理解（P-A 待做）**："这份 PDF 合同讲了啥" → `extract_file_text(path)` →（可选）VLM/LLM 总结 → 回答。
- **待办（B6）**：相册根目录接入、自动/后台增量索引、设置页索引管理（条数/清理/重建）。

> `semantic_search` 返回的路径会喂给 send/import 工具，**确认门 + 路径校验依然生效**。隐私：索引与识别结果只存本机、不上传；P-B 全链路无任何云端调用。

---

## 9. 模型部署形态与选型

`LlmClient` 是接口，切换 provider 不动编排层。生成式 LLM 只在三种形态中选（尤其看安装包体积）：

| 形态 | 收费 | **安装包体积增量** | 离线 | 隐私 | 移动端可行性 | 设备门槛 |
|---|---|---|---|---|---|---|
| **云端 API**（DeepSeek/通义/OpenAI） | **按 token 收费** | **0** | 否 | 数据出端 | 好 | 无 |
| 端侧内置模型（llama.cpp/MLC 打进 App） | 免费 | **+1~2.5GB** | 是 | 最好 | 差（重/发热/OOM） | 中高端机 |
| **系统级端侧模型**（Gemini Nano / Apple FM） | **免费** | **≈0**（系统自带） | 是 | 好 | **好** | **仅新机型** |

**关键澄清**：
1. **不自内置 GB 级生成模型**：把模型塞进 App 会让安装包暴涨（4-bit 小模型量级参考：Qwen2.5-1.5B≈1GB、Gemma-2B≈1.3GB、Qwen2.5-3B/Phi-3-mini≈2~2.5GB，随版本浮动）。因此生成式 LLM 只走「云端」或「系统级端侧」两条路，不自行打包模型。
2. **移动端强烈建议走系统级端侧模型**（契合"移动端负责人"叙事）：
   - **Android：Gemini Nano**（ML Kit GenAI API / AICore）——系统自带、包体≈0、免费、离线，门槛高（Pixel 8+/Galaxy S24+ 等新机型）。
   - **Apple：Foundation Models framework**（Apple Intelligence，端侧 ~3B）——iOS 26 / Apple Silicon Mac，零包体、免费、离线，仅 iPhone 15 Pro+ / M 系列。
   - 二者规避"体积暴涨"与"按量收费"，代价是仅覆盖新设备，老机型**回退云端 API**。
3. **已评估但不采用：本地 LLM 服务（Ollama / LM Studio）**。理由：在 Intel Mac 上为**纯 CPU 推理**（Metal GPU 加速仅 Apple Silicon 有），实测机器 i7-9750H / 16GB 跑 3B Q4 仅个位数 tok/s，开发期多轮 tool-calling 往返很慢；且小尺寸本地模型 **function-calling 不稳定**，与 P0「验证工具调用闭环」的目标冲突，难以区分是代码 bug 还是模型能力问题。故移除，Desktop 统一走云端 OpenAI 兼容端点。

**内容识别模型体积对比**（远轻于生成式 LLM）：

| 项 | 体积/成本 | 处置 |
|---|---|---|
| iOS Tier1（Vision 打标+OCR） | **≈0**（系统自带） | 直接用 |
| Android Tier1（ML Kit） | 几 MB~几十 MB | bundled 或 Play 下发 |
| Tier2 CLIP 模型 | ~50~150MB | **首启按需下载** |
| Desktop OCR+ONNX native | 几十~百 MB | 打进 Desktop 包或按需下载 |
| 云端 VLM 按需理解 | 安装包 **0**，按量**收费** | 单项、用户同意后调用 |
| 向量+索引存储 | 随相册增长（512 维≈2KB/张，1 万张≈20MB） | 应用数据区，**不进安装包** |

> **离线能力说明**：内容识别的「检索式」链路（端侧打标/OCR/向量索引 + `semantic_search`）**本身离线**，不依赖 LLM。去掉 Ollama 后，Desktop 的**自然语言编排需联网**（云端 LLM），但「离线找照片/文件」的能力仍保留（感知层在端侧）；移动端离线编排待 P2 接入系统级端侧模型后获得。

**推荐组合**：
- **开发期 & Desktop**：云端 OpenAI 兼容端点（**DeepSeek / 通义千问**，低价、tool-calling 可靠）；按需理解走**云端 VLM**。provider 通过 `SecretStore` + preset 运行时可切。
- **移动端**：先复用同一云端 `LlmClient`（Ktor 在 Android/iOS 直接可跑）；**P2** 再接**系统级端侧模型**（Gemini Nano / Apple FM）做离线/隐私，老设备回退云端。
- **不采用**：Ollama / LM Studio 本地服务；不自内置 GB 级生成模型。

---

## 10. UI 接入

- `App.kt`：`enum Screen { HOME, FILE_LIST, AGENT }`，`when` 加分支渲染 `AgentScreen(viewModel)`。
- `HomeScreen`：顶部加「AI 助手」按钮 → `onNavigateToAgent`。
- `AgentScreen`：
  - `LazyColumn` 渲染消息流；底部输入框（文本 + 麦克风按钮触发 STT）。
  - 依据 `AgentUiState` 显示"思考中 / 正在执行 import_photos / 进度 45%"。
  - `AwaitingConfirm` 弹 `AlertDialog`（展示解析后的**真实路径/设备/文件数**供核对，允许/取消）。
  - 首次进入若无 key，弹设置框输入 baseUrl/model/apiKey（存 `SecretStore`）。

---

## 11. 安全与隐私（红线）

1. **命令注入（最高优先级）**：Desktop `DeviceConnectionManager.execCommand` 现用 `Runtime.exec(arrayOf("sh","-c", command))` 且把 `targetDir`/`devicePath` 直接字符串插值。一旦值来自自然语言解析，`targetDir="/tmp/x; rm -rf ~"` 即灾难。**整改**：
   - 新增 `execArgv(argv: List<String>)`，**以 argv 数组执行、不经 shell**；Agent 路径一律走它。
   - 工具入口做**参数校验**：路径必须绝对、`File.canonicalPath` 落在**用户授权根目录白名单**内、拒绝含 shell 元字符（`; | & $ \` > < ( )` 等）。
   - 危险操作确认弹窗展示解析后的真实命令/路径。
2. **写操作一律 `requiresConfirmation=true`**：读操作静默，发送/导入/删除类必须人工批准。
3. **API Key 安全**：走 `SecretStore`（Android Keystore AES/GCM 加密 + 私有 SharedPreferences / iOS Keychain / Desktop 0600 文件），**绝不硬编码、绝不进 git**；prompt 与日志不打印 key。
4. **隐私**：文件名/路径/照片会发给模型 → 默认**端侧索引**；云端 LLM/VLM 仅按需调用、VLM 仅**单项且用户明确同意**；README/设置页明示数据流向；移动端离线编排待 P2 接入系统级端侧模型后提供。
5. **步数与成本护栏**：`maxSteps` 上限、工具结果 `content` 截断（照片列表只回前 N 条+总数）、失败重试上限。
6. **模型许可合规**：若内置模型，遵守其许可证（Llama 社区许可、Gemma 条款等），随包附声明。

---

## 12. 构建与依赖改动

根 `build.gradle.kts`：
```kotlin
plugins {
    // …现有…
    kotlin("plugin.serialization") version "2.0.21" apply false
}
```

`shared/build.gradle.kts`：
```kotlin
plugins {
    // …现有…
    id("org.jetbrains.kotlin.plugin.serialization")
    // 若用 SQLDelight: id("app.cash.sqldelight")
}
kotlin {
  sourceSets {
    commonMain.dependencies {
        implementation("io.ktor:ktor-client-core:3.0.3")
        implementation("io.ktor:ktor-client-content-negotiation:3.0.3")
        implementation("io.ktor:ktor-serialization-kotlinx-json:3.0.3")
        implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
        // implementation("app.cash.sqldelight:coroutines-extensions:2.0.2")
    }
    androidMain.dependencies { implementation("io.ktor:ktor-client-okhttp:3.0.3") }
    iosMain.dependencies     { implementation("io.ktor:ktor-client-darwin:3.0.3") }
    desktopMain.dependencies { implementation("io.ktor:ktor-client-cio:3.0.3") }
  }
}
```
> 版本以落地时最新稳定版为准；Desktop 若打包 ONNX/Tesseract，需在 `desktopApp` 的 `nativeDistributions` 里带上对应 native 资源。

**P-B 实际改动（2026-12-14）**：索引未引入 SQLDelight，改为 `JsonFileContentIndex`（单 JSON 文件），因此无新增插件。
```kotlin
// shared/build.gradle.kts（实际版本常量）
val mlkitImageLabelingVersion = "17.0.9"
val mlkitTextRecognitionChineseVersion = "16.0.1"
val pdfboxVersion = "2.0.37"
val androidxTestJunitVersion = "1.3.0"
val androidxTestRunnerVersion = "1.7.0"
val androidxTestCoreVersion = "1.7.0"

androidMain.dependencies {
    implementation("com.google.mlkit:image-labeling:$mlkitImageLabelingVersion")
    implementation("com.google.mlkit:text-recognition-chinese:$mlkitTextRecognitionChineseVersion")
}
desktopMain.dependencies {
    implementation("org.apache.pdfbox:pdfbox:$pdfboxVersion")
}
androidInstrumentedTest.dependencies { // KMP 2.0 源集名，对应 src/androidInstrumentedTest
    implementation(kotlin("test"))
    implementation("androidx.test.ext:junit:$androidxTestJunitVersion")
    implementation("androidx.test:runner:$androidxTestRunnerVersion")
    implementation("androidx.test:core:$androidxTestCoreVersion")
}
android {
    defaultConfig { testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    sourceSets["androidTest"].assets.srcDir("src/androidInstrumentedTest/assets") // 测试夹具：beach.jpg / invoice.png
}
```
Android 仪器化测试源集位于 `shared/src/androidInstrumentedTest/kotlin/.../AndroidPerceptionTest.kt`（6 个用例，真实 ML Kit 模型，不 Mock）与 `AndroidSqlContentIndexTest.kt`（3 个用例，隔离临时 SQLite 库/JSON 验证 Android 驱动与旧 JSON 迁移）。

---

## 13. 分阶段路线图

> **实施状态（2026-12-18）**：P0 ✅、P1 ✅（Desktop 166 个单测通过，含 Compose UI 测试；Android/iOS 目标编译验证；iOS 模拟器运行验证见 §14）。
> P2 🚧（SecretStore 持久化 ✅、SSE 流式输出 ✅、多轮上下文 ✅ 均已端到端验证；移动端本地文件工具 ✅ 编译验证；Provider 预设 ✅、错误恢复 ✅）、语音 V0 🚧（链路就绪，待三端人工听写验收）、V1 ✅（原生 STT 三端落地 + 编译验证）、感知层 **P-B ✅**（端侧打标+OCR+文档正文 → SQLite 索引（SQLDelight，旧 JSON 自动迁移）→ `semantic_search`；Desktop 单测 + Android 真机 Redmi Note 7 / API 29 仪器化测试 6/6 通过，`AndroidSqlContentIndexTest` 3/3 通过；iOS 模拟器运行验证通过；真机受 Xcode 15.1 无法挂载 iOS 27 DDI + 描述文件过期限制未部署）、P-A/P-C 待启动。
> **iOS 端与 Android 对齐（2026-12-21）✅**：真机 iPhone 7 Plus（iPhone9,2 / iOS 15.8.8）已可部署并验证——FileServer（bind/listen/accept 失败上报 + 每连接独立线程）、FileSender（sendAll 部分写处理 + errno 提示）、PeerDiscovery（失败日志/EINTR/资源释放）、设备名（`UIDevice.name` 回退 hostName）与本机 IP（优先 en0、跳过 127./169.254.）均与 Android 对齐；`AppViewModel` 收到文件/发现设备回调改为 `MutableStateFlow.update` 原子更新（修复 iOS 并发连接丢更新）；HEIC EXIF 改走 CoreImage/ImageIO；语音 `isSupported` 改为看系统支持的中文 locale（不再依赖未授权时为 false 的 `recognizer.available`）。新增 `iosTest` 运行时用例（`ImageInfoIosTest` 4/4、`SpeechToTextIosTest` 1/1，Intel Mac 经 `iosX64Test` 执行）。验证明细与遗留见 §14。

**Agent 主线**
- **P0 骨架跑通（先 Desktop，纯只读，最安全）✅**：Ktor+serialization、`LlmClient`、`AgentEngine`、`ToolRegistry`、只读工具（`list_peers`/`list_received_files`/`detect_usb_devices`）、`AgentScreen`、key 输入、`AgentEngineTest`。验收：问"局域网有哪些设备/连了什么手机"能正确回答。
- **P1 写操作 + 人在环 ✅**：`send_files_to_peer`、`list_local_files`、`list_device_photos`/`import_photos`（确认+进度）、新增 `PlatformFileManager.listFiles/fileInfo`（三端 actual）、`DeviceConnectionManager` 全面改 `execArgv`（去 `sh -c`）、桌面目标目录白名单（`DesktopPathGuard`）。验收："把我 iPhone 昨天的照片导到 ~/Pictures/导入，按日期分好"。
- **P2 体验/稳健 🚧**：
  - **SecretStore 持久化 ✅**：`SecretStore` 接口（Android Keystore AES/GCM + 私有 SharedPreferences、iOS Keychain、Desktop 0600 文件）+ `AgentConfigStorage` JSON 存取；启动自动恢复配置，保存失败在对话中提示。
  - **SSE 流式输出 ✅**：`LlmClient.chatStream` 走 `stream: true` 逐行解析 SSE（`data: {…}` / `data: [DONE]`），`StreamAccumulator` 聚合 `delta.content` 与分片 `tool_calls`；引擎发 `AgentUiState.Streaming` 实现打字机效果 + 尾部光标，流结束归档为完整消息（tool_calls 仍走原确认门）。默认实现回退一次性 `chat()`，测试 Fake 无需改动。
  - **多轮上下文 ✅**：跨轮保留 user/assistant/tool 全量历史（支持「它/刚才那个」指代，页面导航不丢失，`viewModel(key="agent")` 持有）；按 24k 字符预算在 `user` 边界整轮裁剪，system 与最近一轮始终保留；异常中断后自动补齐悬空 `tool_calls` 结果。
  - **移动端本地文件工具 ✅**：Android/iOS `list_device_photos` 读本机相册（MediaStore / Photos 框架），支持 `since`/`limit`；`content://`/`PHAsset` 无文件路径，查询时按需把原图导出到应用缓存（`agent_photos`，Android 按 id 去重、iOS 按拍摄时间命名），返回的 `path` 可直接传给 `send_files_to_peer`。Android 声明并请求 `READ_MEDIA_IMAGES`（33+）；iOS 用 Info.plist 已有 `NSPhotoLibraryUsageDescription`，首次调用弹系统授权（支持 Authorized/Limited）。
  - **Provider 预设 ✅**：`providerPresets` 内置 DeepSeek / 通义千问 / 智谱 GLM / Kimi / OpenAI / 本地 Ollama；设置弹窗 FilterChip 一键填充 baseUrl+model（apiKey 仍需自填），选中态随字段内容匹配高亮。
  - **错误恢复 ✅**：`OpenAiCompatClient` 对 429/5xx/网络异常指数退避重试（默认 2 次，已向 UI 输出增量后不重试以免重复文本）；HTTP 错误码转中文可操作提示（401/403→apiKey、404→baseUrl/model、429→限额、5xx→服务端）；`AgentEngine` 取消异常透传 + 新增 `retryLast()`（不重复 user 消息重跑编排循环）；失败后输入框上方出现「重试」横幅。
  - **模型设置校验与参数复用 ✅**：「模型设置」点击保存前调用 `ModelValidator`（`GET /models`，不支持/不含目标 model 时回退 `max_tokens=1` 最小对话探测；401/403 直接提示 apiKey；超时 5s/8s、不重试）。验证通过 → 保存配置并记入 `ProviderProfile` 列表（同 baseUrl+model+apiKey 去重更新 `lastValidatedAt/lastUsedAt`，最多 20 条，旧单配置自动迁移）；验证失败 → 弹出「是否仍要保存」确认，同意则保存但 `lastValidatedAt` 不更新。切换模型（点预设/改 baseUrl 或 model）时按 `baseUrl+model` 分组回填：单条自动填入 apiKey 并提示；多条展示列表（展示名取 model 内容，重复自动追加 ` (2)`/` (3)`…，附脱敏 key 后四位）由用户点选后填入；切到无记录模型清除旧自动填充 key。`AgentScreenUiTest` 新增 6 个用例，`ModelValidatorTest` 8 个。
  - **待办 ⬜**：移动端系统级端侧模型（Gemini Nano / Apple FM）接入——依赖特定设备与新版系统 SDK，暂缓。

**语音**
- **V0 🚧 链路就绪**：系统输入法听写（零成本验证链路）。输入框已绑定 `ImeAction.Send` 软键盘发送动作与 Desktop `Cmd/Ctrl+Enter`，听写文本可一键提交，UI 测试覆盖提交路径；待按 §7.1 在三端人工听写验收（macOS 需先在系统设置开启听写）。
- **V1 ✅ 原生 STT**：`voice/SpeechToText.kt`（interface + `expect fun createSpeechToText()`）+ 三端 actual：Android 优先经透明代理 `SpeechProxyActivity` 调起系统识别界面回传结果（绕开 MIUI AutoStart 对第三方 bindService 的拦截），无识别界面时回落应用内 `SpeechRecognizer`（组件校验 + 启动看门狗 + 错误码中文映射）、iOS `SFSpeechRecognizer`+`AVAudioEngine`（两级授权、回调回主线程、取消即清理）、Desktop 不支持桩（`isSupported=false` 隐藏入口）。输入框新增「语音/停止」按钮，识别完成后在模型已配置且空闲时自动发送（合并草稿；未配置/忙时回填输入框）；Android 声明并请求 `RECORD_AUDIO`，iOS Info.plist 增加麦克风/语音识别 usage key。三端编译通过，Desktop UI 测试覆盖入框/取消/失败/隐藏 4 条路径；真机麦克风链路待人工验收（§7.2）。

**内容识别（感知层）**
- **P-A ⬜ 按需理解（最快见效，无索引基建）**：`analyze_image`/`extract_file_text` 走**云端 VLM** → 回答"这张/这份讲了啥"。
- **P-B ✅ 离线检索 MVP（Tier1）**：`ContentAnalyzer`（Android ML Kit bundled 打标+中文 OCR、PDF 经 PdfRenderer→OCR；iOS Vision+PDFKit；Desktop PDFBox 仅文档正文并降级图片能力）→ `ContentIndexer` 增量索引 → `SqlContentIndex`（SQLite，SQLDelight 三端驱动；旧 `JsonFileContentIndex` 保留为迁移来源/Desktop 降级）→ `ContentSearcher`（`LabelLexicon` 中文→英文标签 + OCR/正文/文件名关键词打分）→ 工具 `build_content_index`/`semantic_search`。验证：Desktop 单测全绿；Android 真机（Redmi Note 7，Android 10/API 29）`AndroidPerceptionTest` 6/6 通过——海边图标签命中 `beach`、发票 PNG/PDF OCR 含「发票」、txt 正文、索引持久化重载、增量跳过；`androidApp-debug.apk` 安装启动无崩溃。对话检索结果图片展示：`semantic_search` 命中的图片路径随 `Done.images` 进入对话气泡缩略图条，支持「查看全部 N 张图片」图片列表弹窗、点击查看全屏大图与完整信息（文件名/路径/格式/大小/尺寸/EXIF 拍摄时间/GPS 地点/修改时间），以及按拍照时间/地点/文件名/大小/修改时间升降序排序（Desktop UI 测试 + Android APK 编译/启动验证）。iOS 仅 `compileKotlinIosSimulatorArm64` 编译验证（2026-12-18 在 iOS 模拟器完成 Agent/传输运行时验证，见 §14，Vision/PDFKit 感知链路尚未在模拟器跑通）。**待办（B6）**：相册根接入、自动增量索引、设置页索引管理、ABI split 控包体。
- **P-C ⬜ 真跨模态（Tier2）**：CLIP 向量 + 向量检索(暴力→ANN) + 后台增量索引管线，云端 VLM 兜底难例。

**闭环示意**：语音 → 文字 → `semantic_search`（感知层索引）→ 确认门 → `send_files_to_peer` / `import_photos`。

---

## 14. 测试与验证

```bash
./gradlew :shared:compileKotlinDesktop                 # common+desktop 编译
./gradlew :shared:allTests                             # AgentEngineTest（FakeLlmClient，离线）
./gradlew :shared:desktopTest                          # Desktop 166 个用例（含 Compose UI 测试）
./gradlew :desktopApp:run                              # 打开"AI 助手"实测自然语言编排
./gradlew :androidApp:assembleDebug                    # Android 编译+打包（含相册工具、权限声明与 ML Kit 模型）
./gradlew :shared:connectedDebugAndroidTest            # Android 真机仪器化测试（部分 MIUI 设备会拦截 Gradle 安装，见下）
./gradlew :shared:linkDebugFrameworkIosSimulatorArm64  # 确认 iOS 未被 Ktor/serialization 破坏
./gradlew :shared:iosX64Test                           # iOS 模拟器运行时测试（Intel Mac 跑 iosX64Test；Apple Silicon 跑 iosSimulatorArm64Test，共用 iosTest 源集）
```

Android 真机仪器化测试在 MIUI（Redmi Note 7）上 Gradle/UTP 安装报 `INSTALL_FAILED_USER_RESTRICTED`，可手动安装后用 `am instrument` 执行：
```bash
adb install -r shared/build/outputs/apk/androidTest/debug/shared-debug-androidTest.apk
adb shell am instrument -w -e class com.kmp.filetransfer.perception.AndroidPerceptionTest \
  com.kmp.filetransfer.shared.test/androidx.test.runner.AndroidJUnitRunner
```

- **单测重点**：用 `FakeLlmClient` 断言引擎正确 dispatch 工具、处理确认门（批准/取消）、收敛与超步数；感知层用固定样本断言索引增量跳过与检索命中。
- **流式测试**：`StreamAccumulatorTest` 覆盖正文累积、分片 `tool_calls` 拼装（按 index 排序、缺 id 兜底）、空块忽略；`AgentEngineTest` 用 `FakeStreamingLlmClient` 断言 `Streaming` 逐段递增且最终归档 `Done`。端到端用本地假 SSE 服务器（逐字输出）连拍验证打字机效果与收尾归档。
- **多轮测试**：`AgentEngineTest` 用 `ScriptedLlmClient` 记录每次请求断言第二轮带上第一轮 Q/A；超预算断言只保留 system + 最近一轮、无孤儿 tool 消息；确认挂起抛 `CancellationException` 后断言悬空 `tool_calls` 被补齐。端到端用假服务回显请求角色序列（`n=4 [system,user,assistant,user]`）验证历史透传。
- **Provider 预设/错误恢复测试**：`OpenAiCompatClientTest` 用 Ktor MockEngine 断言：429 后自动重试且增量只输出一次、网络异常重试、401 不重试且提示含 apiKey、5xx 重试耗尽后转为中文错误；`AgentEngineTest` 断言失败后 `retryLast` 不重复 user 消息、取消异常透传不被吞成 Error；`ProviderPresetsTest` 校验预设格式与默认配置一致性、本地/局域网 baseUrl 识别与本地地址免 apiKey；`OpenAiModelValidator`/`OpenAiCompatClient` 断言本地 Ollama 空 apiKey 不带 Authorization、模型未拉取的 404 给出 `ollama pull` 提示；`pickInitialProfile` 与设置弹窗测试确认「验证失败仍要保存」后再次打开优先回填上次验证通过的参数，完全无验证记录时才回退当前配置；跨模型切换测试确认每个模型下多组已保存参数可反复显示列表并手动切换回填。
- **UI 测试**：`AgentScreenUiTest`（Compose Desktop UI Test）真实渲染断言：设置弹窗展示预设 chip、点击后 baseUrl/model 字段被填充；请求失败后出现「重试」横幅，点击重试重跑上一轮且 user 消息不重复；模型保存校验通过/失败确认/多参数列表回填 6 条路径；`MessageBubble` 带图片时渲染缩略图与「查看全部 N 张图片」，点击弹窗展示「图片列表（N 张）」与文件名并可关闭；点击列表项触发 `onOpenImage`；`ImageViewerPage` 展示「图片详情」、大图 contentDescription 与全部信息行并能返回；排序菜单切换「地点」与降序/升序后网格顺序变化。
- **语音 V0 链路测试**：`AgentScreenUiTest.imeSendAction_submitsMessageAndClearsInput` 用 `performImeAction` 断言软键盘「发送」动作提交消息且输入框清空；听写本身依赖系统语音服务，按 §7.1 人工验收。
- **语音 V1 STT 测试**：`AgentScreenUiTest` 注入 `FakeSpeechToText`（可控 gate/错误）断言：「语音」点击后进入「停止/正在听」态，放行后模型已配置且空闲时自动发送识别文本（并与输入框草稿合并）、未配置时追加进输入框；识别中点「停止」取消且结果不落框；识别失败出现「语音识别失败：…」系统消息；Desktop actual（`isSupported=false`）不渲染「语音」按钮。真机麦克风/授权链路按 §7.2 人工验收。
- **移动端工具验证**：`list_device_photos` 的 Android/iOS 实现已通过 `:androidApp:assembleDebug` 与 `:shared:compileKotlinIosSimulatorArm64` 编译验证；2026-12-14 真机（Redmi Note 7，API 29）运行 `AndroidPerceptionTest` 6/6 通过（见下条），但 `list_device_photos`/`import_photos` 的端到端授权与传输链路仍待人工走查。
- **iOS 运行时验证（2026-12-18，iPhone 15 模拟器 / iOS 17.2，Xcode 15.1 构建）**：
  - 真机 `Xiang的iPhone`（iOS 27.2.1）未完成部署：Xcode 15.1 无法挂载 iOS 27 DDI（错误 12040）、且本机描述文件已过期且不含设备 UDID；需升级 Xcode 并配置有效签名后再验真机（含 UDP 广播、本地网络权限弹窗）。
  - 模拟器已验证：首页/服务器启动、UDP 发现（单播 PEER 模拟对端）、TCP 接收保存（Documents/KMPFileTransfer）+ 收到回调 + Snackbar + 已接收文件列表、UIDocumentPicker 多选/取消（`asCopy=true`，SwiftUI 场景窗口兜底）、`pickFiles` 沙箱副本 + `FileSender` 发送文本/PNG 字节一致；智能模式模型设置（本地 127.0.0.1 免 apiKey 校验 `GET /v1/models`、保存并重启后从 Keychain 恢复配置与已保存参数列表）、SSE 流式对话、`list_peers` 与 `list_device_photos`（系统相册授权「允许完全访问」→ 7 张照片导出至 Caches/agent_photos → 结果回传模型给出最终答复）；`send_files_to_peer` 确认弹窗（允许 → 经 FileSender 发到模拟对端且接收字节一致 → 工具结果回传模型给出最终答复）；语音按钮完成语音识别→麦克风两级授权弹窗（usage 文案正确）、聆听态（占位文案/跳动指示/停止）与停止取消复原，实际人声转写未验。
  - 期间修复：三端 `FileServer.handleClientConnection` 从未调用 `onFileReceived` 回调（收到文件不入列表/不提示）→ 三端补齐；`AppViewModel.onFileReceived` 改为按路径去重避免同名重传重复项；`IosDocumentPicker.topViewController` 在 `keyWindow` 为空时回退 `connectedScenes` 窗口；`AgentScreen` 对话列表补齐新消息/流式输出自动滚动到底部（原先长对话超过一屏后新回复不可见，三端共用 UI 均受影响）；`IosKeychainStore.write` 原先未设置 `kSecAttrAccessible` 且忽略 `SecItemAdd` 返回码（模拟器上写入静默失败导致重启后配置丢失且无提示）→ 补 `kSecAttrAccessibleAfterFirstUnlock` 并检查 OSStatus，失败时抛出使 `AgentConfigStorage.save` 返回 false、对话内提示「保存到本地失败」；修复后模拟器保存配置并重启恢复通过。
  - 未覆盖/遗留：iOS 真机 UDP 广播与本地网络权限、Vision/PDFKit 感知链路模拟器运行、HEIC EXIF 仅 JPEG 解析、语音识别麦克风真机链路。
- **iOS 端对齐 Android 与真机验证（2026-12-21，iPhone 7 Plus（iPhone9,2）/ iOS 15.8.8 (19H422)，Xcode 15.1 自动签名构建）**：
  - 真机部署链路修正：此前 `instproxy_install` 直接传 Mac 路径被设备拒绝（syslog：`Path supplied to install … is not in an allowed location`），所谓"已装新包"实为旧包。改为自写 libimobiledevice 工具：AFC 上传 ipa 到设备 `PublicStaging/` → `installation_proxy` 用设备端相对路径安装并等待 `status=Complete`（约 30s+）。之前真机看到的「服务器未启动/设备名 xxx.local」均为旧包表现。
  - 启动崩溃定位与修复：新包在真机启动 ~0.4s 即 SIGSEGV（`idevicecrashreport` 栈：`NSLog → _NSLogv → _CFStringAppendFormatCore → objc_opt_respondsToSelector`）。根因 K/N 以可变参数调 `NSLog("%@", message)` 在 arm64 真机 ABI 不兼容（x86_64 模拟器不暴露）。改为单参数 `NSLog(message.replace("%", "%%"))` 后真机正常存活（`idevicedebug run` 与 `--detach` 非调试器附加启动均稳定，syslog 中可见 `[FileServer] 开始在 TCP 9527 上监听` / `[PeerDiscovery] 开始在 UDP 9528 上监听`）。
  - 对照 Android 补齐的 iOS actual：`FileServer`（socket/bind/listen/accept 失败抛带 errno 的中文异常并回写 `服务器未启动`；accept 非致命错误退避重试；每个连接独立 `NSThread` 并发处理；处理异常日志）；`FileSender`（`inet_pton` 校验、connect 失败带 errno、`sendAll` 循环写处理部分发送，去掉逐块 `copyOfRange`）；`PeerDiscovery`（socket/bind/sendto/recv 失败日志、EINTR 续读、stop 置 -1 防重复 close）；`PlatformFileManager.getDeviceName` 用 `UIDevice.name`（回退 hostName）；`getLocalIpAddress` 优先 en0、跳过 127./169.254.、否则回退其他网卡；`AppViewModel` 启动失败打印日志并兜底"未知错误"。
  - 并发修复：iOS 每连接一线程后，`AppViewModel.onFileReceived`（以及发现回调）的读-改-写在并发回调下会丢更新（模拟器实测同时发 2 个文件只显示 1 个）→ 改为 `MutableStateFlow.update` 原子更新；修复后同时发 `exif_test.heic` + `exif_test.jpg` 列表显示 2 个。真机复验：Mac 并发/顺序发送 2MB 随机二进制 `dev_big.bin`（2109497B）与 `dev_small.txt`（25B）到 `192.168.71.79:9527`，经 house_arrest（`VendDocuments`，App 已开 `UIFileSharingEnabled`）读回真机 `Documents/KMPFileTransfer/`，MD5 与 Mac 端一致。
  - 真机 UI 与发现：首页显示设备名、`IP: 192.168.71.79`、「文件服务器运行中」（绿）；真机发现模拟器端「iPhone 15 / 192.168.71.24」，模拟器同时发现真机「设备名 / 192.168.71.79」（双向 UDP 广播 + 本地网络权限正常）。
  - HEIC/JPEG EXIF（CoreImage/ImageIO）与语音支持性：新增 `iosTest` 运行时用例（`ImageInfoIosTest` 4/4：HEIC/JPEG 均解析出 160×120、DateTimeOriginal=2026:12:20 18:30:45、GPS 39.9042N/116.4074E；文本文件与缺失文件兜底。`SpeechToTextIosTest` 1/1：`isSupported` 在未授权状态下为 true），Intel Mac 经 `./gradlew :shared:iosX64Test` 全部通过；回归 `desktopTest` 166/166 通过，`compileDebugKotlinAndroid` / `compileKotlinIosArm64` / `compileKotlinIosSimulatorArm64` 编译通过；模拟器重建后启动/日志/并发接收回归通过。
  - 说明与遗留：最后包含竞态修复的真机包（12:00 安装）已验证非调试器启动存活 10s+ 与首页 UI 正常；随后真机掉线（USB 仍枚举到序列号但 usbmuxd 不可见、ping/ARP 失败，疑似锁屏重启/线缆），故竞态修复后的真机并发发送复验只在模拟器完成。真机上仍未人工点验的项目：智能模式对话（模型设置/Keychain 重启持久化）、语音授权与转写（按钮可见性与 isSupported 已由用例覆盖）、`list_device_photos` 授权导出、Vision/PDFKit 感知链路、真机↔模拟器互传文件（需在真机点设备行选文件）。
- **iOS 智能模式软键盘遮挡顶栏修复（2026-12-21，iPhone 15 模拟器 + 375×667 小屏模拟器验证）**：
  - 现象与根因：iOS 智能模式下点输入框弹出软键盘后，顶栏（返回/清空/设置）被顶出屏幕，用户无法点返回回到首页。根因是 CMP 1.7.3 iOS 默认 `ComposeUIViewControllerConfiguration.onFocusBehavior = OnFocusBehavior.FocusableAboveKeyboard`，键盘弹出时 `ComposeSceneMediator.FocusAboveKeyboardIfNeeded` 会给整个 Compose 场景套上底部偏移的 `OffsetToFocusedRect` 把场景整体上推（Android 为非 edge-to-edge + `adjustResize`，窗口自身收缩、顶栏不动）。
  - 修复（iOS-only，三端显式隔离）：`MainViewController` 配置 `onFocusBehavior = OnFocusBehavior.DoNothing`（场景不平移）；新增 expect `Modifier.platformImePadding(scaffoldPadding: PaddingValues)`：iOS actual = `consumeWindowInsets(scaffoldPadding).imePadding()`（先消费 Scaffold 已留出的底部安全区，再由 `WindowInsets.ime`（= `LocalKeyboardOverlapHeight`）补足键盘高度，避免 34pt Home 区与键盘高度叠加）；Android actual（`adjustResize` 已由窗口处理）与 Desktop actual 均直接返回 `this`，编译期 no-op，对两端零影响。`AgentScreen` 内容 Column 链式追加 `.platformImePadding(padding)`。Skiko 对话框（`AlertDialogContent` 等）在 `DialogProperties(usePlatformInsets/useSoftwareKeyboardInset = true)` 下由 `RootMeasurePolicy` 按 safeArea ∪ ime 约束并定位，DoNothing 模式下设置弹窗自动抬到键盘上方，无需改动。
  - 模拟器验证：iPhone 15（iOS 17.2）智能模式软键盘弹出并输入时顶栏完整可见、输入行紧贴键盘上沿无安全区空隙、消息区自动收缩；点「返回」一次回到首页；设置弹窗在键盘弹出时整体抬到键盘上方（标题/预设/三个输入框/取消/保存均可点）；接本地 mock LLM SSE 服务点「发送」正常收到流式回复、输入框清空、键盘保持弹出。SE 3rd gen 尺寸（375×667，与 iPhone 7 Plus 几何一致）复测：智能模式输入行避让正常；设置弹窗被压缩到键盘上方后各字段与取消/保存仍可见可用，仅底部长提示文字被裁剪（可接受，与 Android adjustResize 同类表现）。
  - 回归：`desktopTest` 166/166、`iosX64Test`（含 iosTest 新增 ImageInfoIosTest/SpeechToTextIosTest）110/110 通过；`compileDebugKotlinAndroid`、`compileKotlinIosArm64`、`compileKotlinIosSimulatorArm64`、`desktopApp:compileKotlinDesktop`、`androidApp:compileDebugKotlin` 编译通过；真机 arm64 包（Debug-iphoneos）重建通过。
  - 遗留：修复后的真机包尚未安装复验（验证时真机未连接），待重连后安装并在真机点验软键盘场景。

- **感知层 P-B 测试**：
  - `ContentIndexerTest`（10）：增量跳过/变更重分析/force/目录内剪枝/截断时保留未出现在本批的旧条目/跨索引实例复用持久化结果且仅分析变更文件/能力降级仅元数据/单文件失败不中断/文本截断/进度回调。
  - `ContentSearcherTest`（10）：中文标签扩展、OCR 中文命中、正文+kind 过滤、since 过滤、标签分高于文件名分、topK、无命中、季节/主题词按画面线索命中（含语音错词含「樱花」）、词典去填充词与单字不误扩展。
  - `JsonFileContentIndexTest`（4）：upsert 持久化重载、损坏 JSON 回退空后可覆盖、remove/clear 持久化。
  - `SqlContentIndexTest`（8）：SQLDelight 索引字段/标签顺序/embedding 回读、更新替换、删除/清空、跨连接持久化、旧 JSON 一次性迁移并归档（不覆盖非空库、损坏回退不阻塞），以及索引器+检索器联动。
  - `PerceptionToolsTest`（7）：build→search 命中、进度 `[0.5, 1.0]`、未建索引提示、kind 过滤/缺 query、空目录提示扩展名、无 Perception 能力报错。
  - `DesktopContentAnalyzerTest`（6）：Desktop 能力位、txt/md、PDFBox 生成 PDF 再提取、缺失/不支持返回 null、图片降级空结果、索引路径。
  - `AndroidPerceptionTest`（仪器化，真机 6/6 通过）：能力位全开；海滩图标签 `[beach, sky, vacation, sand, plant, ...]`；发票 PNG OCR 含「增值税发票/金额/客户/日期」；txt 正文；`android.graphics.pdf.PdfDocument` 生成中文 PDF 经 PdfRenderer→OCR 识别出「发票/金额」；端到端索引 3 文件 → `search(海边)` 命中 beach.jpg（标签[beach]）、`search(发票)` 命中 invoice.png（文字命中“发票”）、`search(合同)` 命中 contract.txt，二次运行 3 个 skippedFresh，新建索引实例重载 3 条。真机日志：`adb logcat -s AndroidPerceptionTest:I`。
  - `AndroidSqlContentIndexTest`（仪器化，真机 3/3 通过）：临时 SQLite 库 CRUD/标签更新/检索/删除/清空；临时旧 JSON 迁移并归档 `.bak`、检索「春天」命中；默认 `createContentIndex()` 可初始化 schema 且不写真实数据。
  - 未覆盖：iOS 真机/模拟器运行时（仅编译）；Desktop 图片识别（无实现，按设计降级）；真实 LLM 驱动 `build_content_index`/`semantic_search` 对话闭环；相册根目录批量索引。
- **安全测试**：对 `import_photos` 传入含 `;`/`$()` 的恶意 `targetDir`，断言被校验拒绝。
- **端到端**：真机/真设备跑一次「语音→检索→确认→传输」闭环。

---

## 15. 风险与权衡汇总

| 风险 | 影响 | 缓解 |
|---|---|---|
| 命令注入（Desktop shell 拼接） | 高（可致数据丢失） | argv 化 + 路径白名单 + 确认门 |
| 端侧生成模型体积暴涨 | 高（安装包/存储） | 走云端或系统级端侧模型；不自内置 GB 级模型 |
| 首次全量索引重（算力/耗电） | 中 | 增量(hash+mtime)、后台 idle+充电、用户开关、进度可暂停 |
| 平台 ML 碎片化（GMS/OS 版本/native） | 中 | expect/actual 隔离，每端可降级到云端 VLM |
| 小模型 tool-calling 不稳（漏参/幻觉） | 中 | 枚举化参数 + schema 校验 + 重试 + 回退云端 |
| 隐私（照片/路径出端） | 中高 | 默认端侧；云端仅单项+明确同意；离线模式 |
| 检索准确率（中文/小众概念） | 中 | Tier2 用多语言 CLIP；OCR 中文语言包 |
| 成本（云端按量计费） | 低中 | 选低价端点(DeepSeek/通义)；移动端 P2 用系统级模型；结果截断 + 步数上限控 token |

---

## 附录 A：System Prompt 约束要点（示例）

- 明确角色：文件传输助手，只能调用给定工具，不得编造路径/设备。
- 参数纪律：`deviceId`/`photoPaths` 必须来自前序工具输出，禁止臆造。
- 安全纪律：涉及发送/导入/删除必须先请求用户确认；不确定时先 `list_*` 查询再动作。
- 收敛纪律：无法完成时明确说明原因，不无限尝试。

## 附录 B：术语

- **Function calling / Tool use**：模型返回结构化工具调用，由本地执行后回填结果。
- **人在环（Human-in-the-loop）**：危险操作前暂停，等待用户确认。
- **Tier1/Tier2**：内容检索的两档实现（打标+OCR 轻量 / CLIP 跨模态重量）。
- **VLM**：Vision-Language Model，可理解图像的模型（如 qwen2.5-vl、GPT-4o）。
