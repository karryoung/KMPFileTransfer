package com.kmp.filetransfer.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.kmp.filetransfer.agent.AgentConfig
import com.kmp.filetransfer.agent.AgentUiState
import com.kmp.filetransfer.agent.AgentViewModel
import com.kmp.filetransfer.agent.ChatRole
import com.kmp.filetransfer.agent.ModelValidationResult
import com.kmp.filetransfer.agent.ProviderProfile
import com.kmp.filetransfer.agent.maskApiKey
import com.kmp.filetransfer.agent.profileDisplayNames
import com.kmp.filetransfer.agent.pickInitialProfile
import com.kmp.filetransfer.agent.profileGroupKey
import com.kmp.filetransfer.agent.isLocalOrLanBaseUrl
import com.kmp.filetransfer.agent.providerPresets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 智能模式页面：自然语言驱动 Agent。
 *
 * 结构：顶部栏（返回/清空/设置）+ 消息流 + 状态提示 + 输入栏；
 * 危险操作触发 [AgentUiState.AwaitingConfirm] 时弹出确认框。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentScreen(viewModel: AgentViewModel, onBack: () -> Unit) {
    val messages by viewModel.messages.collectAsState()
    val uiState by viewModel.uiState.collectAsState()
    val config by viewModel.config.collectAsState()
    val savedProfiles by viewModel.savedProfiles.collectAsState()
    val lastError by viewModel.lastError.collectAsState()
    val listening by viewModel.listening.collectAsState()
    val voiceText by viewModel.voiceText.collectAsState()
    var input by remember { mutableStateOf("") }
    var showSettings by remember { mutableStateOf(false) }
    var viewerImage by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()

    // 新消息追加或流式输出时滚动到底部，长对话中始终能看到最新回复
    LaunchedEffect(messages.size, uiState) {
        val itemCount = listState.layoutInfo.totalItemsCount
        if (itemCount > 0) listState.scrollToItem(itemCount - 1)
    }

    val busy = uiState is AgentUiState.Thinking ||
        uiState is AgentUiState.Streaming ||
        uiState is AgentUiState.ExecutingTool ||
        uiState is AgentUiState.AwaitingConfirm

    val viewing = viewerImage
    if (viewing != null) {
        ImageViewerPage(path = viewing, onBack = { viewerImage = null })
        return
    }

    // 语音识别结果取走即复位，避免重组重复处理：
    // 模型已配置且空闲时自动合并草稿并发送（说 → 文字 → Agent 执行）；
    // 否则（未配置模型 / 正忙）退化为追加到输入框，等待用户手动发送
    LaunchedEffect(voiceText) {
        val text = voiceText?.trim()?.takeIf { it.isNotEmpty() } ?: return@LaunchedEffect
        viewModel.consumeVoiceText()
        val combined = if (input.isBlank()) text else "${input.trim()} $text"
        if (!busy && config.isConfigured) {
            input = ""
            viewModel.send(combined)
        } else {
            input = combined
        }
    }

    // 听写（系统输入法）文本入框后：软键盘「发送」动作或 Desktop Cmd/Ctrl+Enter 直接提交
    val submitInput = {
        if (input.isNotBlank() && !busy) {
            viewModel.send(input)
            input = ""
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("智能模式") },
                navigationIcon = { TextButton(onClick = onBack) { Text("返回") } },
                actions = {
                    TextButton(onClick = { viewModel.resetConversation() }) { Text("清空") }
                    TextButton(onClick = { showSettings = true }) { Text("设置") }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                // 仅 iOS 生效：键盘弹出时在底部预留键盘高度（Android adjustResize / Desktop 为 no-op）
                .platformImePadding(padding),
        ) {
            if (!config.isConfigured) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "未配置模型，请点击右上角「设置」填写 baseUrl / model / apiKey",
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                contentPadding = PaddingValues(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (messages.isEmpty()) {
                    item {
                        Text(
                            text = "试试问我：\n· 局域网里有哪些设备？\n· 我收到过哪些文件？\n· （桌面端）检测到连接的 USB 设备了吗？",
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                items(messages) { m ->
                    MessageBubble(
                        role = m.role,
                        text = m.text,
                        images = m.images,
                        onOpenImage = { viewerImage = it },
                    )
                }
                item {
                    when (val s = uiState) {
                        AgentUiState.Thinking ->
                            Text("🤔 思考中…", style = MaterialTheme.typography.bodySmall)
                        is AgentUiState.Streaming ->
                            if (s.text.isNotEmpty()) MessageBubble(ChatRole.ASSISTANT, s.text + "▍")
                        is AgentUiState.ExecutingTool -> {
                            val pct = s.progress?.let { " ${(it * 100).toInt()}%" } ?: ""
                            Text("⚙️ 正在执行 ${s.name} …$pct", style = MaterialTheme.typography.bodySmall)
                        }
                        else -> {}
                    }
                }
            }

            if (lastError != null && !busy) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "⚠️ 上一轮未完成，可重试",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = { viewModel.retryLast() }) { Text("重试") }
                    }
                }
            }

            Surface(shadowElevation = 8.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier
                            .weight(1f)
                            .onPreviewKeyEvent { event ->
                                val submitShortcut = event.type == KeyEventType.KeyDown &&
                                    event.key == Key.Enter &&
                                    (event.isMetaPressed || event.isCtrlPressed)
                                if (submitShortcut) {
                                    submitInput()
                                    true
                                } else {
                                    false
                                }
                            },
                        placeholder = { Text(if (listening) "正在听，请说话…" else "用自然语言下达指令…") },
                        trailingIcon = if (listening) {
                            { VoiceWaveIndicator(modifier = Modifier.padding(end = 4.dp)) }
                        } else {
                            null
                        },
                        maxLines = 3,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { submitInput() }),
                    )
                    if (viewModel.speechSupported) {
                        Spacer(modifier = Modifier.width(8.dp))
                        TextButton(
                            onClick = { viewModel.toggleVoiceInput() },
                            enabled = !busy,
                        ) { Text(if (listening) "停止" else "语音") }
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = submitInput,
                        enabled = !busy,
                    ) { Text("发送") }
                }
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            config = config,
            savedProfiles = savedProfiles,
            onDismiss = { showSettings = false },
            onValidate = { b, m, k -> viewModel.validateConfig(b, m, k) },
            onSave = { b, m, k, validated ->
                viewModel.saveConfig(b, m, k, validated)
                showSettings = false
            },
        )
    }

    val confirm = uiState as? AgentUiState.AwaitingConfirm
    if (confirm != null) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("需要确认") },
            text = { Text("智能助手请求执行「${confirm.toolName}」。\n\n参数：\n${formatConfirmArgs(confirm.args)}") },
            confirmButton = {
                TextButton(onClick = { viewModel.resolveConfirmation(true) }) { Text("允许") }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.resolveConfirmation(false) }) { Text("取消") }
            },
        )
    }
}

/**
 * 语音输入动态指示：多根竖条按错峰节奏上下跳动，直观表明正在收音。
 * 仅作视觉反馈，识别状态与「停止」按钮由 [AgentScreen] 控制。
 */
@Composable
private fun VoiceWaveIndicator(
    modifier: Modifier = Modifier,
    barCount: Int = 4,
) {
    val transition = rememberInfiniteTransition(label = "voiceWave")
    Row(
        modifier = modifier
            .testTag("voiceWaveIndicator")
            .semantics { contentDescription = "正在输入语音" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        repeat(barCount) { index ->
            val scale by transition.animateFloat(
                initialValue = 0.35f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(
                        durationMillis = 360 + (index % 3) * 80,
                        easing = FastOutSlowInEasing,
                    ),
                    repeatMode = RepeatMode.Reverse,
                    initialStartOffset = StartOffset(index * 90),
                ),
                label = "voiceWaveBar$index",
            )
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(18.dp)
                    .graphicsLayer {
                        scaleY = scale
                        transformOrigin = TransformOrigin(0.5f, 0.5f)
                        alpha = 0.55f + 0.45f * scale
                    }
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
    }
}

/** 对话气泡内「查看全部图片」弹窗：排序按钮 + 两列网格展示大图缩略图 + 文件名；点击进入大图页 */
@Composable
private fun ImageListDialog(
    paths: List<String>,
    imageInfoProvider: (String) -> LocalImageInfo?,
    onDismiss: () -> Unit,
    onOpenImage: (String) -> Unit,
) {
    var sortOption by remember { mutableStateOf(ImageSortOption.TakenTime) }
    var descending by remember { mutableStateOf(true) }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var infos by remember(paths) { mutableStateOf<Map<String, LocalImageInfo?>>(emptyMap()) }

    LaunchedEffect(paths) {
        infos = withContext(Dispatchers.Default) {
            paths.associateWith { p -> runCatching { imageInfoProvider(p) }.getOrNull() }
        }
    }
    val sorted = remember(paths, infos, sortOption, descending) {
        sortImagePaths(paths, infos, sortOption, descending)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("图片列表（${paths.size} 张）") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box {
                        TextButton(
                            onClick = { sortMenuOpen = true },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                        ) {
                            Text("排序：${sortOption.label} ${if (descending) "↓" else "↑"}")
                        }
                        DropdownMenu(
                            expanded = sortMenuOpen,
                            onDismissRequest = { sortMenuOpen = false },
                        ) {
                            ImageSortOption.entries.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option.label) },
                                    onClick = {
                                        sortOption = option
                                        sortMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                    TextButton(
                        onClick = { descending = !descending },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) {
                        Text(if (descending) "降序" else "升序")
                    }
                }
                sorted.chunked(2).forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        row.forEach { p ->
                            val info = infos[p]
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onOpenImage(p) },
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                LocalImageThumb(
                                    path = p,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(130.dp)
                                        .clip(RoundedCornerShape(8.dp)),
                                    maxDim = 1024,
                                )
                                Text(
                                    text = info?.name ?: p.substringAfterLast('/'),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                )
                                val caption = listOfNotNull(
                                    info?.takenAt?.let { formatLocalDateTime(it) },
                                    info?.location?.displayText,
                                ).joinToString(" · ")
                                if (caption.isNotEmpty()) {
                                    Text(
                                        text = caption,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                        if (row.size == 1) Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

/** 把确认参数按已知键渲染成可读文本（设备 id / 真实路径 / 文件数） */
private fun formatConfirmArgs(args: JsonObject): String {
    val detail = buildList {
        (args["peerId"] as? JsonPrimitive)?.contentOrNull?.let { add("目标设备: $it") }
        (args["deviceId"] as? JsonPrimitive)?.contentOrNull?.let { add("设备: $it") }
        (args["dir"] as? JsonPrimitive)?.contentOrNull?.let { add("目录: $it") }
        (args["targetDir"] as? JsonPrimitive)?.contentOrNull?.let { add("目标目录: $it") }
        val paths = (args["filePaths"] as? JsonArray) ?: (args["photoPaths"] as? JsonArray)
        if (paths != null) {
            val items = paths.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            add("文件（${items.size} 个）:")
            items.forEach { add("  · $it") }
        }
    }
    return if (detail.isEmpty()) args.toString() else detail.joinToString("\n")
}

@Composable
internal fun MessageBubble(
    role: ChatRole,
    text: String,
    images: List<String> = emptyList(),
    onOpenImage: (String) -> Unit = {},
    imageInfoProvider: (String) -> LocalImageInfo? = { readLocalImageInfo(it) },
) {
    var previewImages by remember { mutableStateOf<List<String>?>(null) }
    val isUser = role == ChatRole.USER
    val background = when (role) {
        ChatRole.USER -> MaterialTheme.colorScheme.primaryContainer
        ChatRole.ASSISTANT -> MaterialTheme.colorScheme.surfaceVariant
        ChatRole.SYSTEM -> MaterialTheme.colorScheme.errorContainer
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Surface(
            color = background,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Column(modifier = Modifier.padding(10.dp)) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (images.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        images.forEach { path ->
                            LocalImageThumb(
                                path = path,
                                modifier = Modifier
                                    .size(88.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { previewImages = images },
                            )
                        }
                    }
                    TextButton(
                        onClick = { previewImages = images },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) { Text("查看全部 ${images.size} 张图片") }
                }
            }
        }
    }

    val preview = previewImages
    if (preview != null) {
        ImageListDialog(
            paths = preview,
            imageInfoProvider = imageInfoProvider,
            onDismiss = { previewImages = null },
            onOpenImage = { path ->
                previewImages = null
                onOpenImage(path)
            },
        )
    }
}

/** 「验证未通过但用户选择仍要保存」的待确认参数 */
private data class PendingForcedSave(
    val baseUrl: String,
    val model: String,
    val apiKey: String,
    val reason: String,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsDialog(
    config: AgentConfig,
    savedProfiles: List<ProviderProfile>,
    onDismiss: () -> Unit,
    onValidate: suspend (baseUrl: String, model: String, apiKey: String) -> ModelValidationResult,
    onSave: (baseUrl: String, model: String, apiKey: String, validated: Boolean) -> Unit,
) {
    // 优先回填「上次验证通过」的 profile；当前生效配置未通过验证时不会覆盖上次通过参数
    val initialProfile = remember(config, savedProfiles) { pickInitialProfile(config, savedProfiles) }
    val initialBaseUrl = initialProfile?.baseUrl ?: config.baseUrl
    val initialModel = initialProfile?.model ?: config.model
    val initialApiKey = initialProfile?.apiKey ?: config.apiKey
    val initialGroupKey = profileGroupKey(initialBaseUrl, initialModel)
    val initialGroup = remember(savedProfiles, initialGroupKey) {
        savedProfiles.filter { profileGroupKey(it.baseUrl, it.model) == initialGroupKey }
            .sortedByDescending { it.lastUsedAt }
    }
    var baseUrl by remember { mutableStateOf(initialBaseUrl) }
    var model by remember { mutableStateOf(initialModel) }
    var apiKey by remember { mutableStateOf(initialApiKey) }
    var apiKeyAutoFilled by remember { mutableStateOf(initialProfile != null || (config.apiKey.isBlank() && initialGroup.size == 1)) }
    var selectedProfileId by remember {
        mutableStateOf(
            initialProfile?.id ?: initialGroup.firstOrNull {
                it.apiKey == config.apiKey.ifBlank { initialGroup.singleOrNull()?.apiKey.orEmpty() }
            }?.id
        )
    }
    var lastGroupKey by remember { mutableStateOf(initialGroupKey) }
    val initialDiffersFromActive = initialProfile != null &&
        (initialBaseUrl != config.baseUrl || initialModel != config.model || initialApiKey != config.apiKey)
    var validating by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingSave by remember { mutableStateOf<PendingForcedSave?>(null) }
    val scope = rememberCoroutineScope()

    val groupKey = profileGroupKey(baseUrl, model)
    val groupProfiles = remember(savedProfiles, groupKey) {
        savedProfiles.filter { profileGroupKey(it.baseUrl, it.model) == groupKey }
            .sortedByDescending { it.lastUsedAt }
    }
    val displayNames = remember(groupProfiles) { profileDisplayNames(groupProfiles) }

    /** 切换模型（预设点击或手改 baseUrl/model 导致分组键变化）时：单条自动填入；多条清空等待用户选择；无记录清掉旧自动填充 */
    fun applyGroupChangeFor(newBase: String, newModel: String) {
        val key = profileGroupKey(newBase, newModel)
        if (key == lastGroupKey) return
        lastGroupKey = key
        val group = savedProfiles
            .filter { profileGroupKey(it.baseUrl, it.model) == key }
            .sortedByDescending { it.lastUsedAt }
        error = null
        when {
            group.size == 1 -> {
                apiKey = group[0].apiKey
                apiKeyAutoFilled = true
                selectedProfileId = group[0].id
            }
            group.size > 1 -> {
                apiKey = ""
                apiKeyAutoFilled = false
                selectedProfileId = null
            }
            else -> {
                if (apiKeyAutoFilled) {
                    apiKey = ""
                    apiKeyAutoFilled = false
                }
                selectedProfileId = null
            }
        }
    }

    val selectedPreset = providerPresets.firstOrNull {
        it.baseUrl == baseUrl.trim() && it.model == model.trim()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("模型设置") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("快速预设", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(providerPresets, key = { it.name }) { p ->
                        FilterChip(
                            selected = p == selectedPreset,
                            onClick = {
                                baseUrl = p.baseUrl
                                model = p.model
                                applyGroupChangeFor(p.baseUrl, p.model)
                            },
                            label = { Text(p.name) },
                        )
                    }
                }
                if (initialDiffersFromActive) {
                    Text(
                        text = "当前生效配置未通过验证，已自动填入上次验证通过的参数（${initialModel}）",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = {
                        baseUrl = it
                        applyGroupChangeFor(it, model)
                    },
                    label = { Text("baseUrl") },
                    singleLine = true,
                    modifier = Modifier.testTag("settingsBaseUrl"),
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = {
                        model = it
                        applyGroupChangeFor(baseUrl, it)
                    },
                    label = { Text("model") },
                    singleLine = true,
                    modifier = Modifier.testTag("settingsModel"),
                )
                if (groupProfiles.size > 1) {
                    Text("已保存参数（点击选择）", style = MaterialTheme.typography.labelMedium)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 140.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        groupProfiles.forEach { p ->
                            FilterChip(
                                selected = selectedProfileId == p.id,
                                onClick = {
                                    apiKey = p.apiKey
                                    apiKeyAutoFilled = true
                                    selectedProfileId = p.id
                                    error = null
                                },
                                label = { Text("${displayNames[p.id] ?: p.model} · ${maskApiKey(p.apiKey)}") },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                } else if (groupProfiles.size == 1 && apiKeyAutoFilled && apiKey == groupProfiles[0].apiKey) {
                    Text(
                        "已自动填入保存的参数（${displayNames[groupProfiles[0].id] ?: groupProfiles[0].model} · ${maskApiKey(groupProfiles[0].apiKey)}）",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = {
                        apiKey = it
                        apiKeyAutoFilled = false
                        selectedProfileId = groupProfiles.firstOrNull { p -> p.apiKey == it.trim() }?.id
                    },
                    label = { Text("apiKey") },
                    singleLine = true,
                    modifier = Modifier.testTag("settingsApiKey"),
                )
                if (error != null) {
                    Text(
                        text = error!!,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (isLocalOrLanBaseUrl(baseUrl)) {
                    Text(
                        text = "本地/局域网推理不产生 API 费用，apiKey 可留空。但必须保证服务真实可连且模型已拉取：① 电脑启动 Ollama（跨设备需 OLLAMA_HOST=0.0.0.0 ollama serve）；② 手机/平板里的 localhost 指向设备自身，请把 baseUrl 改为电脑局域网 IP，如 http://192.168.1.20:11434/v1；③ 先 ollama pull <model> 拉取对应模型。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    Text(
                        text = "预设仅填充 baseUrl 与 model，apiKey 需自行填写（本地 Ollama 可选预设后把地址改为本机/局域网并把 apiKey 留空）。保存前会先验证模型是否可用，验证通过后自动记录参数，下次切换模型自动填入。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !validating,
                onClick = {
                    val b = baseUrl.trim()
                    val m = model.trim()
                    val k = apiKey.trim()
                    if (b.isEmpty() || m.isEmpty() || (!isLocalOrLanBaseUrl(b) && k.isEmpty())) {
                        error = "请填写完整的 baseUrl / model / apiKey（本地 Ollama 等局域网地址 apiKey 可留空）"
                        return@TextButton
                    }
                    error = null
                    validating = true
                    scope.launch {
                        val result = onValidate(b, m, k)
                        validating = false
                        when (result) {
                            ModelValidationResult.Valid -> onSave(b, m, k, true)
                            is ModelValidationResult.Invalid -> {
                                error = result.reason
                                pendingSave = PendingForcedSave(b, m, k, result.reason)
                            }
                        }
                    }
                },
            ) { Text(if (validating) "验证中…" else "保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )

    val pending = pendingSave
    if (pending != null) {
        AlertDialog(
            onDismissRequest = { pendingSave = null },
            title = { Text("模型验证未通过") },
            text = {
                Text("验证失败：${pending.reason}\n\n是否仍要保存该配置？保存后会立即使用，但可能无法正常对话。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingSave = null
                        onSave(pending.baseUrl, pending.model, pending.apiKey, false)
                    },
                ) { Text("仍要保存") }
            },
            dismissButton = {
                TextButton(onClick = { pendingSave = null }) { Text("返回修改") }
            },
        )
    }
}
