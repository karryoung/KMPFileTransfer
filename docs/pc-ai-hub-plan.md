# 电脑端为手机提供 AI 识别能力方案（PC AI Hub，局域网本地推理，手机无需云账号）

> 日期：2026-12-21 ｜ 状态：方案（未实施）
> 关联：[local-model-desktop-plan.md](local-model-desktop-plan.md)（电脑端本地模型部署）
> 目标：手机与电脑连接后，手机端智能模式与「图片/文件识别理解」由电脑端提供模型能力，全部走局域网，不经云端；手机端不需要任何云端模型账号 / API Key。

## 0. 结论

- **可行**。思路：电脑端跑 Ollama（文本 LLM + 视觉 VLM）+ Desktop App 内置一个「AI 能力网关（AI Hub）」HTTP 服务，手机通过局域网访问；手机端只需填电脑的地址（和配对 token），不需要云端 apiKey。
- **先澄清现状**（避免做反）：
  - 手机端「检索式识别」（图片标签、OCR、PDF 正文 → SQLite 索引 → `semantic_search`）**现在就是端侧 ML Kit / Vision 完成，不需要账号、也不上云**（Android bundled ML Kit、iOS 系统 Vision）。这部分没有任何云端依赖，方案中**保持不变**，不要退化成依赖电脑。
  - 真正需要「模型账号」的只有两块：**① 智能模式的 LLM 编排**（对话 / 工具调用，当前必须配 baseUrl + apiKey）；**② P-A 按需理解**（"这张图/这份文件讲了啥"，尚未实现，原规划走云端 VLM）。
  - 本方案就是把这两块交给电脑端：电脑做推理，手机做交互与工具执行。
- 两条接入路线：
  - **轻量直连**：手机 `baseUrl` 直接填电脑 Ollama 的 `http://<电脑IP>:11434/v1`（apiKey 留空）→ 智能模式对话/工具调用零账号可用（现有代码已支持，无需改协议）。
  - **AI Hub 网关（推荐）**：Desktop App 内置 HTTP 网关，统一代理 LLM（SSE 透传）+ 视觉识别接口 `/ai/vision/analyze` + token 鉴权 + 模型路由；手机只记一个地址，不需要知道电脑上有几个模型。

## 1. 现状与目标对照

| 能力 | 现在手机端怎么做的 | 要云账号吗 | 本方案之后 |
|---|---|---|---|
| 图片打标 / OCR / 文档正文 | Android ML Kit（bundled）、iOS Vision + PDFKit（端侧） | 否 | **不变**（端侧离线，最快）；可选「电脑增强」 |
| `semantic_search` 检索 | 本地 SQLite + 关键词/词典打分 | 否 | 不变 |
| 智能模式对话 / 工具调用 | `OpenAiCompatClient` 调云端 OpenAI 兼容 API | 是（apiKey） | 指向电脑（直连 Ollama 或经 AI Hub） |
| 按需理解 `analyze_image`（P-A，未做） | 原规划走云端 VLM | 是 | 指向电脑 VLM（经 AI Hub） |
| 文件内容问答（P-A 文件侧） | 端侧已能抽正文，缺 LLM 汇总 | 是 | 正文发电脑 LLM 汇总/问答 |
| Desktop 端图片识别 | 未实现（`labels=false, ocr=false`） | — | 可顺带用本机 VLM 补上 |

## 2. 目标架构

```
手机 App（Android / iOS）
 ├─ 端侧 Tier1（无账号、离线）：ML Kit / Vision 打标+OCR+PDF 文本 → SQLite 索引 → semantic_search
 ├─ 智能模式 Agent（AgentEngine、工具在手机执行 + 确认门）
 │      └─ OpenAiCompatClient ──HTTP(局域网)──┐
 ├─ 按需理解 analyze_image（手机压缩成 JPEG，≤1024px）  │
 │      └─HTTP(局域网)──────────────────────┤
 └─ 可选：索引时「电脑增强识别」                ▼
                                  电脑 Desktop App
                                   ├─ AI Hub 网关（0.0.0.0:11435，Bearer token）
                                   │    ├─ GET  /v1/models             聚合本机模型（标注 vision）
                                   │    ├─ POST /v1/chat/completions   → 转发 Ollama LLM（SSE 流式透传）
                                   │    └─ POST /ai/vision/analyze     收图 → 调 Ollama VLM → {caption, labels, ocrText}
                                   └─ Ollama serve（127.0.0.1:11434）
                                        ├─ LLM 如 qwen2.5:3b（编排/对话）
                                        └─ VLM 如 qwen3-vl:2b / gemma3:4b / qwen3-vl:4b（看图理解）
```

- 手机端工具（读相册、发文件、确认门）**仍在手机上执行**，电脑只做推理，不接触手机上的文件系统；图片仅经局域网 HTTP 发到电脑做推理，不出公网。
- AI Hub 只监听局域网、只转发到本机 Ollama，**不做任意 URL 代理**。

## 3. 电脑端设计（全部 desktopMain，Android/iOS 零改动）

### 3.1 AI Hub 网关（`desktopMain/.../aihub/AiHubServer.kt`）

- 用 JDK 自带 `com.sun.net.httpserver.HttpServer`（零新增依赖，JDK 21 可用，chunked 流式逐行 flush 可行）。
- 监听 `0.0.0.0:11435`（可配置）；首次启用时随机生成 token 存 Desktop `SecretStore`，所有接口要求 `Authorization: Bearer <token>`。
- 接口：
  - `GET /v1/models` → 返回本机 Ollama 模型列表（`data[].id` 保持 OpenAI 格式；可附加 `vision: true/false` 自定义字段，现有客户端忽略未知字段）。
  - `POST /v1/chat/completions` → 原样转发到 `http://127.0.0.1:11434/v1/chat/completions`，SSE 逐块透传（`text/event-stream`，`flush()` 每个 data 块）。这就是手机现有 `OpenAiCompatClient` 能直接跑的原因，**流式/重试/工具调用协议全部不变**。
  - `POST /ai/vision/analyze` → 请求体 `{ "imageBase64": "<JPEG base64>", "prompt": "可选" }`；电脑端用 `ImageIO` 兜底缩放到最长边 ≤1024（手机已缩过则跳过）；调用 Ollama 视觉接口（`/v1/chat/completions`，`messages[].content` 含 `text` + `image_url` data URL，model = 面板选定的 VLM）→ 返回 `{ "caption": "...", "labels": [...], "ocrText": "...", "model": "..." }`。
  - 文件问答不需要新接口：手机用本地抽取的文档正文，直接发 `/v1/chat/completions` 让 LLM 汇总/回答。
- 约束：请求体上限（如 8MB，超出 413）；VLM 非流式超时 300s、LLM 透传空闲超时 ≥120s；只接受合法模型名；错误统一中文 JSON（`{"error": "..."}`）。
- 生命周期：跟随 Desktop 进程；关闭或点「关闭 AI 能力服务」即停止监听；不自动改系统防火墙。

### 3.2 模型管理（沿用 `local-model-desktop-plan.md` 的 `LocalModelHost`）

- 复用上方案的检测 / 一键启动（`OLLAMA_HOST=0.0.0.0:11434`、`OLLAMA_CONTEXT_LENGTH=8192`）/ `ollama pull` 进度。
- 新增：**LLM 模型**与 **VLM 视觉模型**各选一个（`ollama list` 中区分，可用简单规则 + 面板手动指定）；未配置 VLM 时 `/ai/vision/analyze` 返回「电脑端未配置视觉模型」。
- 推荐 VLM（体积取自 ollama.com/library，2026-12-21）：`qwen3-vl:2b` 1.9GB、`moondream` 1.7GB、`qwen3-vl:4b` 3.3GB、`gemma3:4b` 3.4GB、`qwen3-vl:8b` 6.2GB（须以本机实测的效果/速度为准，能跑通 `analyze_image` 冒烟才进推荐列表）。
- LLM 推荐同前：`qwen2.5:3b` 1.9GB 等。

### 3.3 Desktop UI（扩展 LocalModelHostPanel）

- 「AI 能力服务」开关（开 = 启动 Hub + 显示状态：监听中 / 已停止 / 端口错误）。
- 显示并复制：手机用 `http://<局域网IP>:11435/v1`（baseUrl）与 `http://<局域网IP>:11435`（Hub 根地址）；token（脱敏 + 复制）。
- LLM / VLM 模型选择下拉、拉取按钮；没有 VLM 时提示。
- 安全提示：仅可信局域网开启；公共 Wi-Fi 关闭。

## 4. 手机端设计

### 4.1 配置与接入

- 沿用现有设置弹窗（`AgentScreen`）与 `AgentConfigStorage`：`baseUrl = http://<电脑IP>:11435/v1`、`model` = 电脑上的 LLM、`apiKey` = Hub token（Hub 未开鉴权可留空）。
  - `AgentConfig.isConfigured`：局域网地址本来就允许空 key；带 token 时 `OpenAiCompatClient` 会发 `Authorization: Bearer <token>`，Hub 校验 — 完全复用现有逻辑。
- 手机设置里增加一个「使用电脑 AI」入口（可手动填，也可从发现列表点选，见 P2）：验证走现有 `OpenAiModelValidator`（GET `{baseUrl}/models`）即可。
- 轻量直连路线（不走 Hub）：`baseUrl = http://<电脑IP>:11434/v1`、apiKey 留空；只解决 LLM 编排，VLM 若要直连需手机另配视觉 model 名并自行构造 OpenAI 视觉请求 — 不推荐，统一走 Hub 更简单。

### 4.2 新工具 `analyze_image`（P-A 按需理解，commonMain）

- 工具入参：`path`（本地图片路径；相册图先经现有 `list_device_photos` 机制导出到缓存），可选 `question`。
- 流程：`encodeImageForUpload(path, maxDim = 1024, quality = 80)`（新增 expect/actual：Android `Bitmap`+JPEG、iOS `UIImage`+`imageWithData`/JPEG、Desktop `ImageIO`；注意 HEIC 由手机端转成 JPEG 再上传，避免电脑端解不了 HEIC）→ 若当前配置是 AI Hub（baseUrl 去掉 `/v1` 即 Hub 根）→ `POST /ai/vision/analyze`（带 Bearer token）→ 返回 `caption/labels/ocrText` → 封装为工具结果回给 LLM 组织回答。
- 错误映射：电脑不可达 / 未配置 VLM / 超时 / 图片过大 → 中文可读提示（工具层返回错误文本给模型，不崩）。
- 文件问答：新增/复用 `extract_file_text` 工具（直接调 `createContentAnalyzer().extractDocText(path)`，三端已实现）→ 文本回给电脑 LLM 汇总；扫描件 PDF 在手机端已走 OCR 路径（Android PdfRenderer→OCR、iOS PDFKit）。

### 4.3 可选：「电脑增强识别」开关（默认关）

- 开启后，`ContentIndexer` 处理图片时在端侧 ML Kit/Vision 结果之外，再调电脑 VLM 补充 `caption`（关键词并入检索文本）。失败/超时自动回退端侧结果。
- 因逐张 VLM 很慢，仅在电脑性能足够或图片量小时建议开启；默认关闭 → 现有离线索引行为不变。

### 4.4 隔离与兼容

- Hub 客户端为 commonMain（Ktor 已有）；图片编码用 expect/actual（与 `PlatformIme` 同模式）；手机端 Tier1 与检索完全不变；Android/iOS 不出现任何电脑端管理 UI。
- 手机不配电脑也不配云端时：端侧识别/检索仍可用；智能模式提示未配置（现状不变）。

## 5. 无云端账号的完整流程示例

1. 「帮我找手机里海边的照片」：手机端 `build_content_index`（ML Kit / Vision 本地打标+OCR）→ `semantic_search` 本地命中 → 展示。**不需要电脑，也不需要账号。**
2. 「这张照片里是什么 / 拍的新图讲了啥」：`list_device_photos` 导出 → `analyze_image` → 局域网 → 电脑 VLM → 描述回传 → 电脑 LLM 回答。
3. 「把昨天的合同照片发到电脑」：电脑 LLM（经 Hub）规划 → 手机工具 `list_device_photos` / `send_files_to_peer`（确认门在手机）→ 既有 TCP 9527 传输到电脑。

## 6. 性能与可行性（当前电脑：MacBook Pro 16" 2019，i7-9750H / 16GB / 纯 CPU）

- 文本 LLM：项目文档已记录实测 3B Q4 约个位数 tok/s → 电脑端 Agent 编排会明显慢于云端（多轮工具调用体验受限）。
- VLM：本机只能 CPU 推理，一张 1024px 图片折算数百~上千视觉 token，**预估单张数十秒~分钟级（未实测，需拉一个 1.7~3.4GB 的 VLM 实测确认）**；适合偶尔点用，不适合批量「增强识别」。
- 建议：这套方案在换 Apple Silicon / 独显电脑后体验才实用；当前电脑可先用「轻量直连」演示零账号闭环。手机端保留云端配置作为回退，Hub 不可达给明确中文提示（"无法连接电脑 AI 服务，请确认同一 Wi-Fi 且电脑端已开启 AI 能力服务"）。

## 7. 风险与边界

| 风险 | 说明 / 缓解 |
|---|---|
| 当前电脑性能弱 | 见 §6；只做可选能力，云端仍是默认回退 |
| 端侧识别别退化 | 手机 Tier1 不打折；电脑增强默认关 |
| 网络安全 | 仅局域网 + Bearer token + 只转发到本机 Ollama + 请求体大小/超时限制；不做公网暴露；公共 Wi-Fi 关闭 |
| Token 泄露 | 不在 UDP 广播里明文带 token；发现只广播名称+地址，token 由电脑面板复制或扫码/配对码（P2） |
| 图片传输 | 手机端先缩到 ≤1024px JPEG（~100–400KB）；HEIC 手机端转码；上限 8MB |
| 电脑休眠 / 断连 | 手机端超时中文提示；不影响离线检索 |
| 工具安全边界 | 工具执行、确认门仍在手机；电脑只返回文本，不能直接操作手机/电脑文件 |
| 平台权限 | iOS 本地网络权限 `NSLocalNetworkUsageDescription` 已有；Android 明文 HTTP 已放行（`network_security_config`） |
| Ollama 视觉接口 | 官方文档确认 `/v1/chat/completions` 支持 `image_url`（VLM 模型）；实现前用目标版本实测 |

## 8. 分阶段实施

| 阶段 | 内容 | 粗估 |
|---|---|---|
| 阶段 1（零/少代码） | 电脑 Ollama（LLM）+ 手机 baseUrl 指电脑（`local-model-desktop-plan` P0）→ 无账号对话/工具调用 | 0.5 天（验证 + 文档） |
| 阶段 2（核心） | Desktop AI Hub 网关（`/v1` SSE 代理、`/ai/vision/analyze`、Bearer token、大小/超时限制）+ 面板扩展（开关/地址/token/LLM+VLM 选择）+ 手机 `analyze_image` 工具 + 图片压缩 expect/actual + 手机设置支持「使用电脑 AI」 | 1.5~2 天 |
| 阶段 3（可选） | 手机自动发现电脑 AI 服务（UDP 9528 追加消息 + 配对码换 token）、电脑增强识别索引、批量队列、二维码、多后端（LM Studio / llama.cpp） | 各 0.5~1 天 |

### 文件清单（阶段 2）

- 新增 `shared/src/desktopMain/.../aihub/AiHubServer.kt`（JDK HttpServer：鉴权、模型列表、SSE 代理、vision 分析）
- 新增 `shared/src/desktopMain/.../aihub/AiHubConfig.kt`（token、端口、LLM/VLM 模型选择，存 Desktop SecretStore）
- 修改 `shared/src/desktopMain/.../agent/localmodel/OllamaHost.kt`、`ui/LocalModelPanel.desktop.kt`（AI 能力服务开关/地址/token/VLM 选择）
- 新增 `shared/src/commonMain/.../agent/tools/PerceptionTools.kt` 附近：`analyze_image` 工具（`RemoteVisionClient`）
- 新增 `shared/src/commonMain/.../agent/ImageUploadEncoder.kt`（expect）+ 三端 actual（JPEG 缩放编码）
- 测试：`desktopTest`（AiHubServer：鉴权 401、模型列表、SSE 透传、vision 路由与 413/超时/未配置 VLM、只转发本机）；`commonTest`（analyze_image 参数校验/错误映射/非 Hub 端点提示）；回归 `desktopTest` / `iosX64Test` + 三端编译。

## 9. 验收

1. 手机**不配置任何云端 apiKey**、只配电脑 AI Hub 地址 + token → 设置验证通过 → 智能模式流式对话 + 工具调用（如 `list_peers`）正常。
2. 手机 `analyze_image` 对本地照片 → 电脑 VLM 返回描述 → 对话中显示；电脑端停服务后 → 中文错误提示，且手机端离线索引/检索仍正常。
3. 直连 Ollama（不经 Hub）的 LLM 编排路径同样可用。
4. 无 Hub/云端时，手机端识别索引与 `semantic_search` 行为与现在完全一致；Android/iOS 界面无电脑端管理入口。
5. 回归全绿：`desktopTest`、`iosX64Test`、`compileDebugKotlinAndroid`、`compileKotlinIosArm64`、`compileKotlinIosSimulatorArm64`、`desktopApp`、`androidApp`。

## 10. 待确认

1. 主要使用场景是否就是「家庭/办公室同一 Wi-Fi、电脑开着」？电脑若休眠/关机，手机接受回退云端或不使用智能模式？
2. 当前 Intel Mac 预计 VLM 很慢；是否计划换机/按现有机器先做演示？（也可先用「轻量直连 Ollama」验证无账号闭环）
3. 是否先只做阶段 1+2（不做自动发现/增强索引）？
