# 桌面端本地模型部署方案（Local LLM 只在电脑端）

> 日期：2026-12-21 ｜ 状态：方案（未实施）
> 范围：生成式 LLM **只在电脑端（Desktop）部署**；Android / iOS 不内置模型、不下载模型，只作为消费端（连电脑或连云端）。

## 0. 结论

- 电脑端用 **Ollama** 做本地推理宿主（macOS / Windows / Linux 通用，自带 OpenAI 兼容 `/v1`）。App 侧现有的 `OpenAiCompatClient`、`OpenAiModelValidator`、`AgentConfigStorage` **协议零改动**。
- 两种用法都支持：
  - 仅电脑端自己用：`baseUrl = http://127.0.0.1:11434/v1`（现有「Ollama 本地」预设已覆盖）。
  - 手机 / 其他设备也连电脑：电脑端以 `OLLAMA_HOST=0.0.0.0:11434` 启动；手机在智能模式「设置」里填 `http://<电脑局域网IP>:11434/v1`、model 同名、**apiKey 留空**（`isLocalOrLanBaseUrl` 已对 192.168/10/172.16-31/127/.local 免 key）。
- 新增的「部署逻辑」全部是 **Desktop 专属**：检测 Ollama、一键启动/停止、枚举与拉取模型、展示电脑局域网连接地址、一键设为当前模型配置。经 `expect/actual` 接入（Desktop 实现；Android/iOS 返回 `null` / 空实现），三端共用代码只多一个**仅 Desktop 可见**的入口，Android/iOS 行为零变化（沿用 `PlatformIme` 的隔离方式）。
- 不改「默认走云端」的定位（见 §7 与 `agent-design.md` §9 的既有结论：Intel Mac 纯 CPU 推理慢、小模型 function-calling 不稳定）。本地模型定位为**可选、离线/隐私场景**；验收以「本地模型能跑通 Agent 工具调用」为准。

## 1. 现状盘点

### 1.1 已具备（直接复用，不重做）

| 能力 | 位置 | 说明 |
|---|---|---|
| OpenAI 兼容流式客户端 | `agent/LlmClient.kt` `OpenAiCompatClient` | 走 `/chat/completions` SSE，`data:` / `[DONE]`，流式正文 + `tool_calls` |
| 局域网免 apiKey | `agent/LlmClient.kt` `isLocalOrLanBaseUrl` / `AgentConfig.isConfigured` | 私有网段 / localhost / `.local` 不填 key 也算已配置 |
| 模型验证 | `agent/ModelValidator.kt` `OpenAiModelValidator` | 先 `GET {baseUrl}/models` 命中即通过，否则极小对话探测；404 带 `ollama pull` 提示 |
| 预设与持久化 | `ProviderPresets.kt`（含「Ollama 本地」）、`AgentConfigStorage.kt`、`ProviderProfiles.kt` | 多组参数保存 / 切换 / 自动回填 |
| 设置弹窗提示 | `ui/AgentScreen.kt`（约 L758） | 已写「OLLAMA_HOST=0.0.0.0 ollama serve / 改局域网 IP / ollama pull」的手动说明 |
| 本机 IP 获取 | `PlatformFileManager.getLocalIpAddress()`（Desktop actual） | 取第一个非 loopback IPv4（注意点见 §7） |

### 1.2 缺失（本次要补的「部署逻辑」）

- 不检测 Ollama 是否安装 / 是否在运行 / 是否已对局域网开放。
- 不能启动 / 停止服务，不能注入 `OLLAMA_HOST`、`OLLAMA_CONTEXT_LENGTH` 等必要环境变量。
- 不能列出本机已拉取模型、不能拉取模型（带进度）。
- 不展示「电脑局域网连接地址」供手机填写，也没有「一键设为当前配置」。
- 没有 Desktop 专属的本地模型界面（三端目前只有同一套手动设置弹窗）。

## 2. 部署拓扑

```
┌────────────── 电脑（Desktop，唯一部署模型的地方）──────────────┐
│  Ollama serve  ← App 检测 / 启动 / 拉模型（desktopMain 专属）    │
│   127.0.0.1:11434（仅本机） 或 0.0.0.0:11434（局域网）           │
│        ▲ OpenAI 兼容 /v1/chat/completions（SSE + tools）         │
│  Desktop App  baseUrl = http://127.0.0.1:11434/v1               │
│  Android/iOS  baseUrl = http://<电脑局域网IP>:11434/v1（同 Wi-Fi）│
└──────────────────────────────────────────────────────────────────┘
```

模型文件由 Ollama 管理（默认 `~/.ollama/models`），**不进 App 安装包**；手机端无任何模型文件与新增依赖。

## 3. P0：零代码手动链路（当天可用，用于验证可行性）

1. 电脑装 Ollama；启动时带环境变量（Ollama 文档确认：默认只绑 `127.0.0.1:11434`，默认上下文 4096）：
   ```bash
   OLLAMA_HOST=0.0.0.0:11434 OLLAMA_CONTEXT_LENGTH=8192 ollama serve
   # macOS 用 Ollama.app 时：launchctl setenv OLLAMA_HOST "0.0.0.0:11434" 后重启 Ollama.app
   ```
   `OLLAMA_CONTEXT_LENGTH=8192` 不能省：App 的 system prompt + 工具 JSON Schema + 历史较长，4k 默认值可能把工具定义截掉导致工具调用异常。
2. `ollama pull qwen2.5:7b`（或更小的 `qwen2.5:3b`，约 1.9GB；7B 约 4.7GB）。
3. 手机智能模式 → 设置 → baseUrl `http://<电脑IP>:11434/v1`、model `qwen2.5:7b`、apiKey 留空 → 验证保存。
4. 跑通一次「有哪些设备 / 我收到过哪些文件」工具调用，确认本地模型的 function-calling 在自家 Agent 循环里可用。

P0 结论直接决定推荐模型名单（见 §4.4）。

## 4. P1：Desktop 本地模型管理（核心开发）

### 4.1 模块划分与文件清单

| 文件 | 类型 | 内容 |
|---|---|---|
| `shared/src/commonMain/.../agent/localmodel/LocalModelHost.kt` | 新增 expect | `expect fun createLocalModelHost(): LocalModelHost?` 及接口/状态数据类 |
| `shared/src/desktopMain/.../agent/localmodel/OllamaHost.kt` | 新增 actual | Ollama 探测、启停、模型列表/拉取、局域网地址；仅用 `ProcessBuilder(argv)` + Ktor（遵守 §11 不用 shell 拼接） |
| `shared/src/androidMain/.../agent/localmodel/LocalModelHost.android.kt` | 新增 actual | `= null`（不实现） |
| `shared/src/iosMain/.../agent/localmodel/LocalModelHost.ios.kt` | 新增 actual | `= null`（不实现） |
| `shared/src/commonMain/.../ui/LocalModelPanel.kt` | 新增 expect | `@Composable expect fun LocalModelHostPanel(viewModel: AgentViewModel, onDismiss: () -> Unit)` |
| `shared/src/desktopMain/.../ui/LocalModelPanel.desktop.kt` | 新增 actual | 面板 UI（状态卡 / 启停 / 模型 / 连接地址 / 一键应用） |
| `shared/src/androidMain|iosMain/.../ui/LocalModelPanel.*.kt` | 新增 actual | 空实现（不渲染） |
| `shared/src/commonMain/.../ui/AgentScreen.kt` | 修改 | 顶栏或设置入口：`createLocalModelHost() != null` 时才显示「本地模型」按钮，点击弹出 `LocalModelHostPanel`；Android/iOS 恒为 null → 无按钮、无变化 |
| `shared/src/desktopTest/.../agent/localmodel/OllamaHostTest.kt` | 新增测试 | Fake 进程 / Ktor MockEngine 覆盖状态机、解析、校验 |

不动的：`LlmClient` / `ModelValidator` / `AgentConfigStorage` / `ProviderPresets` / 三端 `PeerDiscovery`（P2 才考虑） / Android、iOS 任何现有文件。

### 4.2 `LocalModelHost` 状态与探测

```kotlin
sealed interface LocalModelServiceState {
    data object NotInstalled : LocalModelServiceState                         // 找不到 ollama 可执行文件
    data class NotRunning(val binaryPath: String) : LocalModelServiceState    // 已安装未运行
    data class Running(val exposedToLan: Boolean, val baseUrl: String) : LocalModelServiceState
    data class Error(val message: String) : LocalModelServiceState
}

interface LocalModelHost {
    suspend fun detect(): LocalModelServiceState              // 探测 127.0.0.1:11434/v1/models + 二进制路径
    suspend fun startServer(): Result<Unit>                   // 带 env 启动 ollama serve，轮询直到 /v1/models 200
    fun stopServer()                                          // 只停「本应用启动的」子进程
    suspend fun listModels(): List<String>
    fun pullModel(name: String): Flow<PullEvent>              // 进度 / 日志尾部 / 完成 / 失败 / 可取消
    fun lanBaseUrl(port: Int = 11434): String                 // http://<局域网IP>:<port>/v1
    fun isOwned(): Boolean                                    // 是否自启进程（决定退出时是否清理）
}
```

探测顺序：
1. `GET http://127.0.0.1:11434/v1/models` 2xx → 服务在跑；再请求 `http://<lanIp>:11434/v1/models` 判断 `exposedToLan`。
2. 连不上 → 找可执行文件（常见路径 + PATH 查找）：
   - macOS：`/Applications/Ollama.app/Contents/Resources/ollama`、`/opt/homebrew/bin/ollama`、`/usr/local/bin/ollama`
   - Windows：`%LOCALAPPDATA%\Programs\Ollama\ollama.exe`
   - Linux：`/usr/local/bin/ollama`、`/usr/bin/ollama`
   找到 → `NotRunning(path)`；找不到 → `NotInstalled`（面板给下载指引，可用 `Desktop.browse` 打开 ollama.com/download，不静默安装）。

### 4.3 启动 / 停止

- `startServer()`：`ProcessBuilder(binaryPath, "serve")`，环境注入 `OLLAMA_HOST=0.0.0.0:11434`、`OLLAMA_CONTEXT_LENGTH=8192`。随后每 300ms 轮询 `GET /v1/models`，最多等 15s；成功 → `Running(exposedToLan=true)`，失败 → 带进程 stderr 尾部报错。
- 外部已有一个只绑本机的 Ollama（Ollama.app 菜单栏启动）占用 11434 时：`startServer()` 会端口冲突失败 → 面板提示「检测到外部 Ollama（仅本机）：退出 Ollama.app 后点一键启动；或用 `launchctl setenv OLLAMA_HOST 0.0.0.0:11434` 后重启 Ollama.app」。
- 停止：只 `destroy()` 自己启动的子进程；外部进程不杀。Desktop App 退出（`onCloseRequest`/`Window` 关闭）时若 `isOwned()` 则 `destroyForcibly()`。
- 模型名白名单校验：`^[A-Za-z0-9._:/-]+$`，参数一律 argv 传入，绝不走 `sh -c`。

### 4.4 模型管理

- 列表：解析 `GET /v1/models` 的 `data[].id`（Ollama 返回带 tag 的 `qwen2.5:7b`）；失败时回退 `ollama list`。
- 拉取：`ProcessBuilder(ollama, "pull", name)`，合并 stdout/stderr，正则抓 `(\d{1,3})%` 更新进度（抓不到就用不确定进度）；记录最后 20 行日志在失败时展示；取消 = 销毁子进程。
- 推荐 chips（拉取前显示「约 x GB」并在空间不足时提示）：按硬件档次给出 2~3 个，**且必须是 P0 工具调用冒烟通过的型号**。候选（以实测为准）：
  - 8~16GB 内存 / 纯 CPU（如本机 Intel i7-9750H）：`qwen2.5:3b`（~1.9GB）、`llama3.2:3b`（~2.0GB）—— 预期慢，仅建议试玩；
  - 16GB+ 且 Apple Silicon / 独显：`qwen2.5:7b`（~4.7GB）或同档支持 tools 的模型；
  - 若工具调用不稳：面板明示「该模型工具调用不稳定，建议改用云端 API」而不是假装支持。
- 面板显示当前选中模型并支持切换；删除模型（`ollama rm`）放 P2，需二次确认。

### 4.5 连接信息与「一键应用」

- 本机连接：`http://127.0.0.1:11434/v1`；[用于本机智能模式] 按钮：
  - 先 `viewModel.validateConfig("http://127.0.0.1:11434/v1", model, "")`，
  - 再 `viewModel.saveConfig(baseUrl, model, apiKey = "", validated)`（与设置弹窗同一路径，写入 `SecretStore` 并记入已保存参数；`AgentViewModel` 立即生效，无需重启 App）。
- 手机连接：`http://<电脑局域网IP>:11434/v1` + [复制]（P2 可选二维码），下方一行引导文案：
  「手机：智能模式 → 右上角设置 → baseUrl 粘贴此地址，model 填 `xxx`，apiKey 留空」。
- 电脑有多个网卡 / 开启 VPN 时展示**所有**候选局域网 IP（过滤 169.254 与虚拟网卡，优先 192.168/10/172.16-31），避免 `getLocalIpAddress()` 取到第一个非 loopback 却不可达的地址。

### 4.6 UI 与入口（三端隔离）

- `AgentScreen` 顶栏新增「本地模型」按钮的条件：`remember { createLocalModelHost() } != null`。Android/iOS actual 为 `null` → 按钮不存在，原有布局、测试、行为完全不变。
- 面板内容（Desktop 弹窗或整页）：
  1. 状态卡：`未安装` / `已安装未运行` / `运行中（仅本机）` / `运行中（局域网可访问）`。
  2. 操作：[一键启动] [重新检测] [停止服务（仅自启时显示）]。
  3. 模型：已下载列表（单选）+ 推荐 chips + [拉取]（进度条/取消）。
  4. 连接：本机地址 + [用于本机智能模式]；手机地址 + [复制]；引导文案。
- 沿用现有 Compose Material3 风格，不引入新依赖（二维码 P2 再评估 ZXing 体积）。

### 4.7 安全

- Ollama 本地 API **无鉴权**：`OLLAMA_HOST=0.0.0.0` 后同网段任何设备都能调用推理。影响范围是「白嫖算力 / 看到模型输出」；**工具执行在客户端 App 的 AgentEngine + 确认门里**（模型只返回 tool_calls），不会让别人直接操作电脑文件。仍提示：只在可信家庭/个人 Wi-Fi 开启；公共 Wi-Fi 用 [停止服务]；macOS 首次启动监听会弹「允许传入连接」。
- 对话数据只发到局域网内的电脑，不出公网（符合本地模型隐私收益）。
- P2 可选加固：Desktop 内置带 Bearer token 的本地反代（手机 apiKey 填 token），现有客户端已支持带 key 的局域网地址。

## 5. 手机端（消费端）如何处理

- **P1：不改手机端代码**。电脑端面板复制局域网地址 → 手机设置手工填 baseUrl / model、apiKey 留空 → 现有 `OpenAiModelValidator` GET `/models` 命中直接通过 → 正常流式对话与工具调用。
- iOS 的 ATS 已 `NSAllowsArbitraryLoads=true`，Android 的 `network_security_config` 已 `cleartextTrafficPermitted=true`，`http://局域网IP:11434` 无需额外配置。
- **P2（可选）自动发现**（需单独评审，避免破坏现有设备发现）：Desktop 在现有 UDP 9528 广播 `PEER|name|ip|port` 之外追加一条独立消息（如 `LLM|name|http://ip:11434/v1|model`；旧解析只认 `parts[0]=="PEER"` 且 `parts.size>=4`，不会受影响）；三端各自 `PlatformActual.kt` 的 `PeerDiscovery` 监听线程识别新消息 → 手机设置弹窗顶部显示「发现电脑上的模型服务：<PC 名> · <model> [一键填入]」。改动会触及三端 discovery 解析（iOS/Android 都要动），故放 P2 并锁定「不改变 PEER 消息本身」。

## 6. P2 增强（按需再做）

- 手机端自动发现电脑模型服务（上节）。
- 带 token 的访问控制（Desktop 本地反代）。
- 二维码展示手机连接地址。
- 删除/清理模型、多 backend 抽象（LM Studio / llama.cpp server，先只做 Ollama）。
- 模型上下文 / 端口等高级参数暴露到面板。

## 7. 兼容性与风险（如实呈现）

1. **与 `agent-design.md` §9 既有结论的关系**：§9 写「已评估但不采用 Ollama / LM Studio」（Intel Mac 纯 CPU 慢、小模型工具调用不稳）。本方案不改默认走云端，只把本地模型做成 Desktop 可选能力；需在文档中补一句「桌面端可选本地宿主（默认不启用），Intel Mac 预期个位数 tok/s」。
2. **工具调用兼容**：`OpenAiCompatClient` 依赖 OpenAI SSE（`choices[0].delta.content` / `delta.tool_calls` / `[DONE]`），`StreamAccumulator` 按 `tc.index` 归并。Ollama `/v1/chat/completions` 声明兼容 stream 与 tools，但不同 Ollama 版本/模型存在差异（如 tool_calls 分片方式、index 缺失）→ 实现阶段用目标 Ollama 版本实测 `list_peers` / `list_received_files` / `import_photos` / `send_files_to_peer` 的完整确认门闭环；必要时只改 `StreamAccumulator` 并保持三端共享单测全绿。
3. **上下文默认 4096**：必须由启动参数 `OLLAMA_CONTEXT_LENGTH=8192` 抬升（Ollama 文档确认默认值），否则工具定义可能被截断。
4. **超时**：客户端流式 `socketTimeoutMillis=120_000`（空闲超时）；CPU 推理 prompt 处理长时首 token 可能偏慢，推荐 ≤3B 或 Apple Silicon/独显 + 面板给速度预期。
5. **多网卡 / VPN**：Desktop 现有 `getLocalIpAddress()` 取遍历到的第一个非 loopback IPv4，VPN 虚拟网卡可能干扰；面板列出所有私有网段候选 IP 由用户选/复制（不直接改现有设备发现用的 IP 逻辑，除非另做评估）。
6. **端口冲突**：外部 Ollama.app 已占用 11434 时启动失败 → 引导退出外部实例或用 launchctl 方案；P1 固定 11434。
7. **依赖**：面板不新增三方库；`ollama` 可执行文件由用户自行安装，App 不静默下载安装。

## 8. 测试与验收

- 单测（`shared/src/desktopTest`，Fake 进程 + Ktor MockEngine，不依赖真 Ollama）：探测状态映射（未安装/未运行/仅本机/局域网）、`/v1/models` 解析（含带 tag id）、pull 进度正则、模型名白名单拒绝注入字符、候选 IP 过滤、`lanBaseUrl` 生成、stop 仅动自启进程。
- UI：`LocalModelPanel` 状态展示与按钮可用性（可选 Compose Desktop 测试）；既有 `AgentScreenUiTest` 不回归。
- 回归：`desktopTest` / `iosX64Test` 全绿；`compileDebugKotlinAndroid` / `compileKotlinIosArm64` / `compileKotlinIosSimulatorArm64` / `desktopApp` / `androidApp` 编译通过；三端手工确认 Android/iOS 设置与对话界面无「本地模型」入口。
- 手工验收（Desktop）：未安装 → 引导；安装未运行 → 一键启动后 `GET /v1/models` 200 且 `exposedToLan=true`；拉取模型进度到完成；[用于本机智能模式] 后直接对话成功；手机填局域网地址验证通过并完成一次工具调用对话；退出 Desktop 后自启进程被清理。
- 真机（可选）：iPhone/Android 实机与电脑同 Wi-Fi 连续调用无超时；电脑停服务后手机给出可理解的连接错误。

## 9. 工作量粗估与顺序

| 阶段 | 内容 | 粗估 |
|---|---|---|
| P0 | 手工链路实测 + 确定推荐模型名单 + 文档 §9 更新 | 0.5 天 |
| P1 | `LocalModelHost` expect/actual + `OllamaHost` + `LocalModelHostPanel`（Desktop）+ AgentScreen 入口 + 单测 + 回归 | 1~1.5 天 |
| P2 | 手机自动发现 / token 反代 / 二维码 / llama.cpp、LM Studio backend | 各 0.5~1 天，按需 |

## 10. 待确认

1. 定位：本地模型作为 Desktop **可选增强**（默认仍云端）是否认可？还是希望手机默认连电脑模型？
2. 主要运行该模型的电脑硬件（Intel Mac / Apple Silicon / Windows 独显）——决定推荐模型档位与是否值得投入 P1。
3. P2 的「手机自动发现电脑模型」是否需要现在就排期。

## 11. 附：当前电脑评估（2026-12-21 查询）

- 硬件：MacBook Pro 16" 2019（MacBookPro16,1），Intel i7-9750H（6 核 12 线程），16GB 内存，Intel UHD 630 + AMD Radeon Pro 5300M 4GB，macOS 14.2.1，启动盘剩余约 101GB。
- Ollama 支持情况（官方文档 `docs.ollama.com/macos`）：要求 macOS 14 Sonoma 及以上；**Apple M 系列 CPU+GPU 加速，x86 仅 CPU**。本机满足系统版本，但推理为纯 CPU（AMD 独显不参与）。
- 实测参考（本文档 §7 / `agent-design.md` §9 已记录，同一台机器）：3B Q4 模型约个位数 tok/s；7B 更慢，且 16GB 内存要同时留给系统/IDE，8k 上下文 KV cache 再占数百 MB～1GB。结论：**能装能跑小模型（≤3B Q4），但只适合离线/演示，不适合日常 Agent 多轮工具调用**；日常仍建议云端 API。
- 安装占用：App 包体增量仅为代码（整个 `shared-desktop.jar` 才 1.09MB，新增管理面板预计几十 KB）；Ollama 需单独安装（最新 v0.40.25 的 macOS 包约 186MB tgz / 227MB zip）；模型按需拉取：qwen2.5:1.5b ≈ 986MB、qwen2.5:3b ≈ 1.9GB、llama3.2:3b ≈ 2.0GB、qwen3:4b ≈ 2.5GB、qwen2.5:7b ≈ 4.7GB、视觉模型 qwen2.5vl:3b ≈ 3.2GB（尺寸取自 ollama.com/library，2026-12-21）。
- 对「图片/文件识别速度」的影响：无改善。Desktop 识别由感知层完成（txt/md 直读 + PDFBox 抽 PDF 文本；图片标签/OCR 当前未实现，仅元数据），检索是本地 SQLite + 关键词打分，均不经过 LLM；LLM 只负责 Agent 编排。本地 CPU 模型只会让编排变慢，不会加快识别。若要让电脑端具备图片理解能力，需补 Desktop Tier1（本地 OCR/打标小模型）或 P-A 云端 VLM 按需理解；本地 VLM 在本机 CPU 上单张图耗时远高于云端 VLM，不推荐。
