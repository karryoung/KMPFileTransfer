package com.kmp.filetransfer.agent

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kmp.filetransfer.createSecretStore
import com.kmp.filetransfer.currentTimeMillis
import com.kmp.filetransfer.agent.tools.BuildContentIndexTool
import com.kmp.filetransfer.agent.tools.ListLocalFilesTool
import com.kmp.filetransfer.agent.tools.ListPeersTool
import com.kmp.filetransfer.agent.tools.ListReceivedFilesTool
import com.kmp.filetransfer.agent.tools.SendFilesToPeerTool
import com.kmp.filetransfer.agent.tools.SemanticSearchTool
import com.kmp.filetransfer.perception.Perception
import com.kmp.filetransfer.voice.SpeechToText
import com.kmp.filetransfer.voice.createSpeechToText
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlin.random.Random

/**
 * 智能模式 ViewModel。
 *
 * provider 配置（baseUrl/model/apiKey）经 [AgentConfigStorage] 持久化到平台安全存储
 * （Android Keystore / iOS Keychain / Desktop 0600 文件），启动时自动恢复。
 * 组装 LlmClient / ToolRegistry / AgentEngine，并把引擎的流式状态收敛为 [uiState]。
 * 写操作工具（发送文件/导入照片）执行前经 requestConfirmation 走人在环确认。
 *
 * @param dataSource 设备/文件数据来源（生产环境由 AppViewModel 适配，测试可注入 Fake）
 * @param configStorage 配置持久化层
 * @param speech 语音识别层（默认平台原生实现；测试注入 Fake）
 * @param perception 感知层（平台 Analyzer + 本地索引；测试注入 Fake/内存索引，避免触碰真实磁盘）
 * @param validator 保存前模型可用性验证器（默认基于内置 HttpClient；测试注入 Fake 避免触网）
 */
class AgentViewModel(
    dataSource: AgentDataSource,
    private val configStorage: AgentConfigStorage = AgentConfigStorage(createSecretStore()),
    private val speech: SpeechToText = createSpeechToText(),
    perception: Perception = Perception(),
    validator: ModelValidator? = null,
) : ViewModel() {

    private val _config = MutableStateFlow(configStorage.load() ?: AgentConfig())
    val config: StateFlow<AgentConfig> = _config.asStateFlow()

    /** 已保存的多组模型参数（含当前生效配置），按最近使用时间倒序 */
    private val _savedProfiles = MutableStateFlow(configStorage.loadProfiles())
    val savedProfiles: StateFlow<List<ProviderProfile>> = _savedProfiles.asStateFlow()

    private val _uiState = MutableStateFlow<AgentUiState>(AgentUiState.Idle)
    val uiState: StateFlow<AgentUiState> = _uiState.asStateFlow()

    private val _messages = MutableStateFlow<List<UiChatMessage>>(emptyList())
    val messages: StateFlow<List<UiChatMessage>> = _messages.asStateFlow()

    /** 最近一轮失败的提示；非空时 UI 展示「重试」入口，下一次发送/重试/清空时复位 */
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    /** 当前平台是否支持原生语音识别（false 时 UI 隐藏麦克风按钮） */
    val speechSupported: Boolean = speech.isSupported

    /** 是否正在录音识别 */
    private val _listening = MutableStateFlow(false)
    val listening: StateFlow<Boolean> = _listening.asStateFlow()

    /** 识别完成待入框的一次性文本；UI 取走后调用 [consumeVoiceText] 复位 */
    private val _voiceText = MutableStateFlow<String?>(null)
    val voiceText: StateFlow<String?> = _voiceText.asStateFlow()

    private var voiceJob: Job? = null

    /** 识别会话号：停止/重新开始后，旧协程的回调不得覆盖新会话状态 */
    private var voiceSession = 0

    private val http = HttpClient {
        install(HttpTimeout) {
            connectTimeoutMillis = 20_000
            requestTimeoutMillis = 120_000
            socketTimeoutMillis = 120_000
        }
    }

    private val llm = OpenAiCompatClient(http, configProvider = { _config.value })

    private val modelValidator: ModelValidator = validator ?: OpenAiModelValidator(http)

    /** 当前等待用户确认的挂起点 */
    private var confirmDeferred: CompletableDeferred<Boolean>? = null

    /** 正在执行的工具名，用于把进度回调归位到正确的 UI 状态 */
    private var executingToolName: String? = null

    private val ctx = ToolContext(
        dataSource = dataSource,
        requestConfirmation = { toolName, args ->
            val deferred = CompletableDeferred<Boolean>()
            confirmDeferred = deferred
            _uiState.value = AgentUiState.AwaitingConfirm(toolName, args)
            deferred.await()
        },
        onProgress = { progress ->
            val name = executingToolName
            if (name != null) {
                _uiState.value = AgentUiState.ExecutingTool(name, progress.coerceIn(0f, 1f))
            }
        },
        perception = perception,
    )

    private val registry = ToolRegistry(
        listOf(
            ListPeersTool(),
            ListReceivedFilesTool(),
            ListLocalFilesTool(),
            SendFilesToPeerTool(),
            BuildContentIndexTool(),
            SemanticSearchTool(),
        ) + platformTools(ctx)
    )

    private val engine = AgentEngine(llm, registry, ctx)

    /** 保存前验证模型可用性；字段不完整时直接返回 Invalid，不发请求（本地/局域网服务 apiKey 可留空） */
    suspend fun validateConfig(baseUrl: String, model: String, apiKey: String): ModelValidationResult {
        val b = baseUrl.trim()
        val m = model.trim()
        val k = apiKey.trim()
        if (b.isEmpty() || m.isEmpty() || (!isLocalOrLanBaseUrl(b) && k.isEmpty())) {
            return ModelValidationResult.Invalid("请填写完整的 baseUrl / model / apiKey（本地 Ollama 等局域网地址 apiKey 可留空）")
        }
        return modelValidator.validate(b, m, k)
    }

    /**
     * 保存并生效配置，同时记入已保存参数列表（同分组同 apiKey 去重更新）。
     * @param validated 是否通过可用性验证（影响 lastValidatedAt；验证失败但用户坚持保存时传 false）
     */
    fun saveConfig(baseUrl: String, model: String, apiKey: String, validated: Boolean) {
        val cfg = AgentConfig(
            baseUrl = baseUrl.trim(),
            model = model.trim(),
            apiKey = apiKey.trim(),
        )
        _config.value = cfg
        val now = currentTimeMillis()
        val updated = upsertProfile(
            existing = _savedProfiles.value,
            baseUrl = cfg.baseUrl,
            model = cfg.model,
            apiKey = cfg.apiKey,
            validated = validated,
            now = now,
            newId = "p_${now}_${Random.nextInt(1000, 1_000_000)}",
        )
        _savedProfiles.value = updated
        val saved = configStorage.save(cfg) && configStorage.saveProfiles(updated)
        if (!saved) {
            appendSystem("⚠️ 配置已生效，但保存到本地失败，下次启动需重新填写。")
        }
    }

    /** 兼容旧调用：直接生效并保存（不经过验证，不更新 lastValidatedAt） */
    fun updateConfig(baseUrl: String, model: String, apiKey: String) {
        saveConfig(baseUrl, model, apiKey, validated = false)
    }

    fun send(text: String) {
        val input = text.trim()
        if (input.isEmpty()) return
        if (isBusy()) return
        if (!_config.value.isConfigured) {
            appendSystem("请先点击右上角「设置」填写 baseUrl / model / apiKey（本地 Ollama 等局域网地址 apiKey 可留空）。")
            return
        }
        _lastError.value = null
        _messages.value = _messages.value + UiChatMessage(ChatRole.USER, input)
        viewModelScope.launch {
            engine.run(input, ::handleState)
            executingToolName = null
            _uiState.value = AgentUiState.Idle
        }
    }

    /** 失败后重试上一轮（不重复追加用户消息） */
    fun retryLast() {
        if (_lastError.value == null) return
        if (isBusy()) return
        if (!_config.value.isConfigured) {
            appendSystem("请先点击右上角「设置」填写 baseUrl / model / apiKey（本地 Ollama 等局域网地址 apiKey 可留空）。")
            return
        }
        _lastError.value = null
        viewModelScope.launch {
            engine.retryLast(::handleState)
            executingToolName = null
            _uiState.value = AgentUiState.Idle
        }
    }

    private fun isBusy(): Boolean = when (_uiState.value) {
        is AgentUiState.Thinking, is AgentUiState.Streaming,
        is AgentUiState.ExecutingTool, is AgentUiState.AwaitingConfirm -> true
        else -> false
    }

    /** 引擎状态 → UI 状态/消息归档 */
    private fun handleState(state: AgentUiState) {
        _uiState.value = state
        when (state) {
            is AgentUiState.ExecutingTool -> executingToolName = state.name
            is AgentUiState.Done -> {
                executingToolName = null
                _messages.value = _messages.value + UiChatMessage(ChatRole.ASSISTANT, state.text, state.images)
            }
            is AgentUiState.Error -> {
                executingToolName = null
                _lastError.value = state.message
                _messages.value = _messages.value + UiChatMessage(ChatRole.ASSISTANT, "⚠️ ${state.message}")
            }
            else -> {}
        }
    }

    /** UI 确认弹窗点击「允许/取消」时调用 */
    fun resolveConfirmation(approved: Boolean) {
        confirmDeferred?.complete(approved)
        confirmDeferred = null
    }

    /** 点击麦克风：开始录音识别；识别中再次点击则停止并丢弃本次结果 */
    fun toggleVoiceInput() {
        val active = voiceJob
        if (active?.isActive == true) {
            voiceSession++
            voiceJob = null
            active.cancel()
            _listening.value = false
            return
        }
        if (!speech.isSupported) {
            appendSystem("当前平台不支持内置语音识别，请使用系统输入法听写。")
            return
        }
        val session = ++voiceSession
        voiceJob = viewModelScope.launch {
            _listening.value = true
            try {
                val text = speech.listenAndTranscribe()
                if (session == voiceSession && text.isNotBlank()) {
                    _voiceText.value = text
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (session == voiceSession) {
                    appendSystem("语音识别失败：${e.message}")
                }
            } finally {
                if (session == voiceSession) {
                    _listening.value = false
                    voiceJob = null
                }
            }
        }
    }

    /** UI 把 [voiceText] 填入输入框后调用，避免重组时重复追加 */
    fun consumeVoiceText() {
        _voiceText.value = null
    }

    fun resetConversation() {
        engine.reset()
        confirmDeferred = null
        _lastError.value = null
        voiceSession++
        voiceJob?.cancel()
        voiceJob = null
        _listening.value = false
        _voiceText.value = null
        _messages.value = emptyList()
        _uiState.value = AgentUiState.Idle
    }

    private fun appendSystem(text: String) {
        _messages.value = _messages.value + UiChatMessage(ChatRole.SYSTEM, text)
    }

    override fun onCleared() {
        super.onCleared()
        confirmDeferred?.cancel()
        http.close()
    }
}
