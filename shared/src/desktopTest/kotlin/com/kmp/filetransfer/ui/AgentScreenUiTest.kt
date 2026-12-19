package com.kmp.filetransfer.ui

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.kmp.filetransfer.SecretStore
import com.kmp.filetransfer.agent.AgentConfig
import com.kmp.filetransfer.agent.AgentConfigStorage
import com.kmp.filetransfer.agent.AgentDataSource
import com.kmp.filetransfer.agent.AgentViewModel
import com.kmp.filetransfer.agent.ChatRole
import com.kmp.filetransfer.agent.ModelValidationResult
import com.kmp.filetransfer.agent.ModelValidator
import com.kmp.filetransfer.agent.ProviderProfile
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.kmp.filetransfer.model.DevicePeer
import com.kmp.filetransfer.model.TransferFile
import com.kmp.filetransfer.perception.InMemoryContentIndex
import com.kmp.filetransfer.perception.Perception
import com.kmp.filetransfer.perception.UnsupportedContentAnalyzer
import com.kmp.filetransfer.voice.SpeechToText
import com.kmp.filetransfer.voice.SpeechToTextException
import com.kmp.filetransfer.voice.createSpeechToText
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals

private class MemorySecretStore : SecretStore {
    private val map = mutableMapOf<String, String>()
    override fun read(key: String): String? = map[key]
    override fun write(key: String, value: String) {
        map[key] = value
    }

    override fun clear(key: String) {
        map.remove(key)
    }
}

private class EmptyDataSource : AgentDataSource {
    override val discoveredPeers: List<DevicePeer> = emptyList()
    override val receivedFiles: List<TransferFile> = emptyList()
    override val storageDirectory: String = "/tmp/storage"
    override fun fileInfo(path: String): TransferFile? = null

    override suspend fun listLocalFiles(
        dir: String,
        extensions: List<String>?,
        since: Long?,
        limit: Int,
    ): List<TransferFile> = emptyList()

    override suspend fun sendFiles(
        peerId: String,
        files: List<TransferFile>,
        onProgress: (Float) -> Unit,
    ): String = "ok"
}

/** 可控的语音识别 Fake：gate 非空时挂起，直到测试放行或取消 */
private class FakeSpeechToText(
    private val result: String = "你好",
    override val isSupported: Boolean = true,
    private val gate: CompletableDeferred<Unit>? = null,
    private val error: String? = null,
) : SpeechToText {
    override suspend fun listenAndTranscribe(lang: String): String {
        gate?.await()
        error?.let { throw SpeechToTextException(it) }
        return result
    }
}

/** 可控的模型验证 Fake：默认返回通过，可指定失败原因 */
private class FakeModelValidator(
    private val result: ModelValidationResult = ModelValidationResult.Valid,
) : ModelValidator {
    var calls = 0
        private set

    override suspend fun validate(baseUrl: String, model: String, apiKey: String): ModelValidationResult {
        calls++
        return result
    }
}

/** 构造使用内存配置存储的 ViewModel，避免触碰真实用户配置 */
private fun testViewModel(
    config: AgentConfig,
    speech: SpeechToText = createSpeechToText(),
    validator: ModelValidator = FakeModelValidator(),
    profiles: List<ProviderProfile> = emptyList(),
): AgentViewModel {
    val storage = AgentConfigStorage(MemorySecretStore())
    storage.save(config)
    if (profiles.isNotEmpty()) storage.saveProfiles(profiles)
    return AgentViewModel(
        EmptyDataSource(),
        storage,
        speech,
        Perception(UnsupportedContentAnalyzer(), InMemoryContentIndex()),
        validator,
    )
}

/**
 * AgentScreen 真实渲染测试：
 * 1) 设置弹窗展示 Provider 预设，点击 chip 一键填充 baseUrl/model；
 * 2) 请求失败后展示「重试」横幅，点击后重跑上一轮（消息不重复、仍失败则横幅再现）。
 */

/** 轮询等待文本出现（拉取真实时间，避免 Skiko waitUntil 虚拟时钟在条件暂不满足时长时间空转） */
@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.waitForText(
    text: String,
    substring: Boolean = true,
    timeoutMillis: Long = 5_000,
) {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (System.currentTimeMillis() < deadline) {
        waitForIdle()
        if (onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()) return
        Thread.sleep(20)
    }
    onNodeWithText(text, substring = substring).assertExists()
}

@OptIn(ExperimentalTestApi::class)
class AgentScreenUiTest {

    @Test
    fun settingsDialog_showsPresetChips_andClickFillsBaseUrlAndModel() = runComposeUiTest {
        val vm = testViewModel(AgentConfig())
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("设置").performClick()
        onNodeWithText("快速预设").assertExists()
        onNodeWithText("DeepSeek").assertExists()

        onNodeWithText("通义千问").performClick()
        onNodeWithText("https://dashscope.aliyuncs.com/compatible-mode/v1").assertExists()
        onNodeWithText("qwen-plus").assertExists()
    }

    @Test
    fun sendFailure_showsRetryBanner_andRetryRunsAgainWithoutDuplicatingUserMessage() = runComposeUiTest {
        val vm = testViewModel(
            AgentConfig(baseUrl = "http://127.0.0.1:1/v1", model = "test", apiKey = "test")
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNode(hasSetTextAction()).performTextInput("你好")
        onNodeWithText("发送").performClick()

        waitUntil(timeoutMillis = 30_000) {
            onAllNodesWithText("⚠️ 上一轮未完成，可重试").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, vm.messages.value.count { it.role == ChatRole.USER })

        onNodeWithText("重试").performClick()
        waitUntil(timeoutMillis = 30_000) {
            vm.messages.value.count { it.role == ChatRole.ASSISTANT } >= 2
        }
        // 重试不追加 user 消息；仍失败则横幅再现
        assertEquals(1, vm.messages.value.count { it.role == ChatRole.USER })
        onNodeWithText("⚠️ 上一轮未完成，可重试").assertExists()
    }

    @Test
    fun imeSendAction_submitsMessageAndClearsInput() = runComposeUiTest {
        val vm = testViewModel(
            AgentConfig(baseUrl = "http://127.0.0.1:1/v1", model = "test", apiKey = "test")
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNode(hasSetTextAction()).performTextInput("局域网里有哪些设备")
        onNode(hasSetTextAction()).performImeAction()

        waitUntil(timeoutMillis = 30_000) {
            vm.messages.value.count { it.role == ChatRole.ASSISTANT } >= 1
        }
        assertEquals(1, vm.messages.value.count { it.role == ChatRole.USER })
        assertEquals("局域网里有哪些设备", vm.messages.value.first { it.role == ChatRole.USER }.text)
        // 提交后输入框清空，占位符重新出现
        onNodeWithText("用自然语言下达指令…").assertExists()
    }

    @Test
    fun micButton_showsListeningState_thenFillsInputOnResult() = runComposeUiTest {
        val gate = CompletableDeferred<Unit>()
        val vm = testViewModel(AgentConfig(), FakeSpeechToText("打开设置", gate = gate))
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("语音").performClick()
        onNodeWithText("停止").assertExists()
        onNodeWithText("正在听，请说话…").assertExists()
        // 收音期间显示跳动声波指示
        onNodeWithTag("voiceWaveIndicator", useUnmergedTree = true).assertExists()

        gate.complete(Unit)
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText("打开设置", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNode(hasSetTextAction()).assertTextContains("打开设置")
        // 识别结束后按钮复位、声波指示消失
        onNodeWithText("语音").assertExists()
        onNodeWithTag("voiceWaveIndicator", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun micButton_autoSendsRecognizedText_whenConfiguredAndIdle() = runComposeUiTest {
        val gate = CompletableDeferred<Unit>()
        val vm = testViewModel(
            AgentConfig(baseUrl = "http://127.0.0.1:1/v1", model = "test", apiKey = "test"),
            FakeSpeechToText("查找海边的照片", gate = gate),
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("语音").performClick()
        onNodeWithText("停止").assertExists()
        gate.complete(Unit)

        waitUntil(timeoutMillis = 5_000) {
            vm.messages.value.any { it.role == ChatRole.USER && it.text == "查找海边的照片" }
        }
        // 自动发送后输入框清空，按钮复位
        onNodeWithText("用自然语言下达指令…").assertExists()
        onNodeWithText("语音").assertExists()
    }

    @Test
    fun micButton_autoSendCombinesExistingDraft() = runComposeUiTest {
        val gate = CompletableDeferred<Unit>()
        val vm = testViewModel(
            AgentConfig(baseUrl = "http://127.0.0.1:1/v1", model = "test", apiKey = "test"),
            FakeSpeechToText("海边的照片", gate = gate),
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNode(hasSetTextAction()).performTextInput("帮我找")
        onNodeWithText("语音").performClick()
        gate.complete(Unit)

        waitUntil(timeoutMillis = 5_000) {
            vm.messages.value.any { it.role == ChatRole.USER && it.text == "帮我找 海边的照片" }
        }
        onNodeWithText("用自然语言下达指令…").assertExists()
    }

    @Test
    fun micButton_stop_cancelsAndDiscardsResult() = runComposeUiTest {
        val gate = CompletableDeferred<Unit>()
        val vm = testViewModel(AgentConfig(), FakeSpeechToText("不应出现的文本", gate = gate))
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("语音").performClick()
        onNodeWithTag("voiceWaveIndicator", useUnmergedTree = true).assertExists()
        onNodeWithText("停止").performClick()
        gate.complete(Unit)
        waitForIdle()

        onNodeWithText("不应出现的文本", substring = true).assertDoesNotExist()
        onNodeWithText("用自然语言下达指令…").assertExists()
        onNodeWithText("语音").assertExists()
        onNodeWithTag("voiceWaveIndicator", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun micFailure_showsSystemMessage() = runComposeUiTest {
        val vm = testViewModel(AgentConfig(), FakeSpeechToText(error = "缺少麦克风权限"))
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("语音").performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText("语音识别失败：缺少麦克风权限").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("语音识别失败：缺少麦克风权限").assertExists()
    }

    @Test
    fun desktopActual_hidesMicButton() = runComposeUiTest {
        // 默认注入 Desktop actual（createSpeechToText），isSupported = false
        val vm = testViewModel(AgentConfig())
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("语音").assertDoesNotExist()
        onNodeWithText("发送").assertExists()
    }

    @Test
    fun save_validModel_savesConfigAndProfile_andClosesDialog() = runComposeUiTest {
        val validator = FakeModelValidator(ModelValidationResult.Valid)
        val vm = testViewModel(
            AgentConfig(baseUrl = "https://old.test/v1", model = "old-model", apiKey = "old-key"),
            validator = validator,
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("设置").performClick()
        onNodeWithTag("settingsBaseUrl").performTextReplacement("https://api.deepseek.com/v1")
        onNodeWithTag("settingsModel").performTextReplacement("deepseek-chat")
        onNodeWithTag("settingsApiKey").performTextReplacement("sk-new-key-1234")
        onNodeWithText("保存").performClick()

        waitUntil(timeoutMillis = 5_000) {
            vm.config.value.apiKey == "sk-new-key-1234"
        }
        assertEquals(1, validator.calls)
        assertEquals("deepseek-chat", vm.config.value.model)
        val saved = vm.savedProfiles.value.single { it.model == "deepseek-chat" }
        assertEquals("sk-new-key-1234", saved.apiKey)
        assertTrue(saved.lastValidatedAt > 0L)
        onNodeWithText("模型设置").assertDoesNotExist()
    }

    @Test
    fun save_localOllama_blankApiKey_validatesAndSavesWithoutBlocking() = runComposeUiTest {
        val validator = FakeModelValidator(ModelValidationResult.Valid)
        val vm = testViewModel(
            AgentConfig(baseUrl = "https://old.test/v1", model = "old-model", apiKey = "old-key"),
            validator = validator,
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("设置").performClick()
        onNodeWithTag("settingsBaseUrl").performTextReplacement("http://localhost:11434/v1")
        onNodeWithTag("settingsModel").performTextReplacement("qwen2.5:7b")
        onNodeWithTag("settingsApiKey").performTextReplacement("")
        onNodeWithText("localhost 指向设备自身", substring = true).assertExists()
        onNodeWithText("保存").performClick()

        waitUntil(timeoutMillis = 5_000) {
            vm.config.value.baseUrl == "http://localhost:11434/v1"
        }
        assertEquals(1, validator.calls)
        assertEquals("qwen2.5:7b", vm.config.value.model)
        assertEquals("", vm.config.value.apiKey)
        onNodeWithText("模型设置").assertDoesNotExist()
    }

    @Test
    fun save_invalidModel_showsConfirm_andBackToEditKeepsOldConfigAndDoesNotSave() = runComposeUiTest {
        val vm = testViewModel(
            AgentConfig(baseUrl = "https://old.test/v1", model = "old-model", apiKey = "old-key"),
            validator = FakeModelValidator(ModelValidationResult.Invalid("API Key 无效或无访问权限（HTTP 401）")),
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("设置").performClick()
        onNodeWithTag("settingsBaseUrl").performTextReplacement("https://api.deepseek.com/v1")
        onNodeWithTag("settingsModel").performTextReplacement("deepseek-chat")
        onNodeWithTag("settingsApiKey").performTextReplacement("sk-bad-key")
        onNodeWithText("保存").performClick()

        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText("模型验证未通过").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(onAllNodesWithText("API Key 无效", substring = true).fetchSemanticsNodes().isNotEmpty())

        onNodeWithText("返回修改").performClick()
        // 回到设置弹窗，旧配置保持不变，未写入 profile
        onNodeWithText("模型验证未通过").assertDoesNotExist()
        onNodeWithText("模型设置").assertExists()
        assertEquals("old-key", vm.config.value.apiKey)
        assertFalse(vm.savedProfiles.value.any { it.apiKey == "sk-bad-key" })
    }

    @Test
    fun save_invalidModel_confirmStillSave_appliesAndPersistsProfile() = runComposeUiTest {
        val vm = testViewModel(
            AgentConfig(baseUrl = "https://old.test/v1", model = "old-model", apiKey = "old-key"),
            validator = FakeModelValidator(ModelValidationResult.Invalid("无法连接模型服务（connection refused）")),
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("设置").performClick()
        onNodeWithTag("settingsBaseUrl").performTextReplacement("http://localhost:11434/v1")
        onNodeWithTag("settingsModel").performTextReplacement("qwen2.5:7b")
        onNodeWithTag("settingsApiKey").performTextReplacement("ollama")
        onNodeWithText("保存").performClick()

        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText("仍要保存").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("仍要保存").performClick()

        waitUntil(timeoutMillis = 5_000) {
            vm.config.value.model == "qwen2.5:7b"
        }
        val saved = vm.savedProfiles.value.single { it.model == "qwen2.5:7b" }
        assertEquals("ollama", saved.apiKey)
        assertEquals(0L, saved.lastValidatedAt) // 未通过验证，不记录验证时间
        onNodeWithText("模型设置").assertDoesNotExist()
    }

    @Test
    fun reopenSettings_usesLastValidatedProfile_whenActiveConfigWasForcedSavedUnvalidated() = runComposeUiTest {
        val vm = testViewModel(
            AgentConfig(
                baseUrl = "http://localhost:11434/v1",
                model = "qwen2.5:7b",
                apiKey = "random-key",
            ),
            profiles = listOf(
                ProviderProfile(
                    id = "ollama-bad",
                    baseUrl = "http://localhost:11434/v1",
                    model = "qwen2.5:7b",
                    apiKey = "random-key",
                    lastValidatedAt = 0,
                    lastUsedAt = 500,
                ),
                ProviderProfile(
                    id = "good",
                    baseUrl = "https://model-router.test/v1",
                    model = "qwen/deepseek-v4-pro",
                    apiKey = "sk-good-9999",
                    lastValidatedAt = 300,
                    lastUsedAt = 200,
                ),
            ),
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("设置").performClick()
        onNodeWithText("当前生效配置未通过验证，已自动填入上次验证通过的参数", substring = true).assertExists()
        onNodeWithTag("settingsBaseUrl").assertTextContains("https://model-router.test/v1")
        onNodeWithTag("settingsModel").assertTextContains("qwen/deepseek-v4-pro")
        onNodeWithTag("settingsApiKey").assertTextContains("sk-good-9999")
    }

    @Test
    fun reopenSettings_afterValidatedSave_prefillsSavedFields() = runComposeUiTest {
        val validator = FakeModelValidator(ModelValidationResult.Valid)
        val vm = testViewModel(
            AgentConfig(baseUrl = "https://old.test/v1", model = "old-model", apiKey = "old-key"),
            validator = validator,
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("设置").performClick()
        onNodeWithTag("settingsBaseUrl").performTextReplacement("https://api.deepseek.com/v1")
        onNodeWithTag("settingsModel").performTextReplacement("deepseek-chat")
        onNodeWithTag("settingsApiKey").performTextReplacement("sk-saved-1234")
        onNodeWithText("保存").performClick()
        waitUntil(timeoutMillis = 5_000) { vm.config.value.apiKey == "sk-saved-1234" }

        onNodeWithText("设置").performClick()
        onNodeWithTag("settingsBaseUrl").assertTextContains("https://api.deepseek.com/v1")
        onNodeWithTag("settingsModel").assertTextContains("deepseek-chat")
        onNodeWithTag("settingsApiKey").assertTextContains("sk-saved-1234")
    }

    @Test
    fun presetChip_withSingleSavedProfile_autofillsApiKey() = runComposeUiTest {
        val vm = testViewModel(
            AgentConfig(),
            profiles = listOf(
                ProviderProfile(
                    id = "p1",
                    baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    model = "qwen-plus",
                    apiKey = "sk-qwen-1234",
                    lastUsedAt = 100,
                )
            ),
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("设置").performClick()
        onNodeWithText("通义千问").performClick()

        onNodeWithTag("settingsApiKey").assertTextContains("sk-qwen-1234")
        onNodeWithText("已自动填入保存的参数", substring = true).assertExists()
    }

    @Test
    fun presetChip_withMultipleSavedProfiles_showsIncrementedNames_andSelectionFillsApiKey() = runComposeUiTest {
        val vm = testViewModel(
            AgentConfig(),
            profiles = listOf(
                ProviderProfile(
                    id = "older",
                    baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    model = "qwen-plus",
                    apiKey = "sk-first-1111",
                    lastUsedAt = 100,
                ),
                ProviderProfile(
                    id = "newer",
                    baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    model = "qwen-plus",
                    apiKey = "sk-second-2222",
                    lastUsedAt = 200,
                ),
            ),
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("设置").performClick()
        onNodeWithText("通义千问").performClick()

        // 多条时展示列表：展示名为 model 内容，重复时递增编号 (2)
        onNodeWithText("已保存参数（点击选择）").assertExists()
        onNodeWithText("qwen-plus · ••••2222").assertExists()
        onNodeWithText("qwen-plus (2) · ••••1111").assertExists()
        // 未选择前不自动填入
        onNodeWithText("sk-second-2222").assertDoesNotExist()
        onNodeWithText("sk-first-1111").assertDoesNotExist()

        onNodeWithText("qwen-plus (2) · ••••1111").performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText("sk-first-1111").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("settingsApiKey").assertTextContains("sk-first-1111")
    }

    @Test
    fun switchModels_showsValidatedProfilesPerModel_andAllowsRepeatedSwitching() = runComposeUiTest {
        val deepSeekUrl = "https://api.deepseek.com/v1"
        val qwenUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1"
        val vm = testViewModel(
            AgentConfig(baseUrl = deepSeekUrl, model = "deepseek-chat", apiKey = "sk-ds-A"),
            profiles = listOf(
                ProviderProfile("dsA", deepSeekUrl, "deepseek-chat", "sk-ds-A", lastValidatedAt = 100, lastUsedAt = 300),
                ProviderProfile("dsB", deepSeekUrl, "deepseek-chat", "sk-ds-B", lastValidatedAt = 110, lastUsedAt = 200),
                ProviderProfile("qwA", qwenUrl, "qwen-plus", "sk-qw-A", lastValidatedAt = 120, lastUsedAt = 150),
                ProviderProfile("qwB", qwenUrl, "qwen-plus", "sk-qw-B", lastValidatedAt = 130, lastUsedAt = 100),
            ),
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("设置").performClick()
        // 当前模型（DeepSeek）下展示两组保存通过的参数，并选中当前生效的 A
        onNodeWithText("已保存参数（点击选择）").assertExists()
        onNodeWithText("deepseek-chat · ••••ds-A").assertExists()
        onNodeWithText("deepseek-chat (2) · ••••ds-B").assertExists()
        onNodeWithTag("settingsApiKey").assertTextContains("sk-ds-A")

        // 手动切换到同模型另一组参数
        onNodeWithText("deepseek-chat (2) · ••••ds-B").performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText("sk-ds-B").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("settingsApiKey").assertTextContains("sk-ds-B")

        // 切换模型到通义千问：展示该模型下保存的两组参数，等待手动选择
        onNodeWithText("通义千问").performClick()
        onNodeWithTag("settingsModel").assertTextContains("qwen-plus")
        onNodeWithText("qwen-plus · ••••qw-A").assertExists()
        onNodeWithText("qwen-plus (2) · ••••qw-B").assertExists()
        onNodeWithText("sk-ds-B").assertDoesNotExist()
        onNodeWithText("qwen-plus (2) · ••••qw-B").performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText("sk-qw-B").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("settingsApiKey").assertTextContains("sk-qw-B")

        // 再切回 DeepSeek：仍能重新看到列表并切回第一组参数
        onNodeWithText("DeepSeek").performClick()
        onNodeWithText("deepseek-chat · ••••ds-A").assertExists()
        onNodeWithText("deepseek-chat (2) · ••••ds-B").assertExists()
        onNodeWithText("deepseek-chat · ••••ds-A").performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText("sk-ds-A").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("settingsApiKey").assertTextContains("sk-ds-A")
    }

    @Test
    fun switchingToModelWithoutSavedProfiles_clearsAutoFilledApiKey() = runComposeUiTest {
        val vm = testViewModel(
            AgentConfig(),
            profiles = listOf(
                ProviderProfile(
                    id = "p1",
                    baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    model = "qwen-plus",
                    apiKey = "sk-qwen-1234",
                    lastUsedAt = 100,
                )
            ),
        )
        setContent { AgentScreen(vm, onBack = {}) }

        onNodeWithText("设置").performClick()
        onNodeWithText("通义千问").performClick()
        onNodeWithTag("settingsApiKey").assertTextContains("sk-qwen-1234")

        onNodeWithText("DeepSeek").performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText("sk-qwen-1234").fetchSemanticsNodes().isEmpty()
        }
        onNodeWithText("sk-qwen-1234").assertDoesNotExist()
        onNodeWithText("已自动填入保存的参数", substring = true).assertDoesNotExist()
    }

    @Test
    fun messageBubble_withImages_showsThumbnailsAndOpensImageListDialog() = runComposeUiTest {
        setContent {
            MessageBubble(
                role = ChatRole.ASSISTANT,
                text = "找到 2 张海边的图片",
                images = listOf("/tmp/perception_fixtures/beach.jpg", "/tmp/perception_fixtures/sea.png"),
            )
        }

        onNodeWithText("找到 2 张海边的图片").assertExists()
        onNodeWithText("查看全部 2 张图片").assertExists()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithContentDescription("图片 beach.jpg").fetchSemanticsNodes().size == 1
        }
        onNodeWithContentDescription("图片 sea.png").assertExists()

        // 点击缩略图（或按钮）打开图片列表弹窗
        onAllNodesWithContentDescription("图片 beach.jpg")[0].performClick()
        onNodeWithText("图片列表（2 张）").assertExists()
        onNodeWithText("beach.jpg").assertExists()
        onNodeWithText("sea.png").assertExists()
        onNodeWithText("关闭").performClick()
        onNodeWithText("图片列表（2 张）").assertDoesNotExist()
    }

    @Test
    fun imageListItemClick_invokesOnOpenImage() = runComposeUiTest {
        val infos = mapOf(
            "/tmp/beach.jpg" to LocalImageInfo(
                path = "/tmp/beach.jpg", name = "beach.jpg", sizeBytes = 204_800, modifiedAt = 1_700_000_000_000L,
                width = 1920, height = 1080, takenAt = 1_690_000_000_000L,
                location = ImageGeoPoint(31.2304, 121.4737),
            ),
            "/tmp/sea.png" to LocalImageInfo(
                path = "/tmp/sea.png", name = "sea.png", sizeBytes = 1024, modifiedAt = 1_700_000_100_000L,
                width = 800, height = 600,
            ),
        )
        var opened: String? = null
        setContent {
            MessageBubble(
                role = ChatRole.ASSISTANT,
                text = "找到 2 张海边的图片",
                images = infos.keys.toList(),
                onOpenImage = { opened = it },
                imageInfoProvider = { infos[it] },
            )
        }

        onNodeWithText("查看全部 2 张图片").performClick()
        onNodeWithText("图片列表（2 张）").assertExists()
        waitForText("31.2304°N, 121.4737°E")
        onNodeWithText("beach.jpg").performClick()
        assertEquals("/tmp/beach.jpg", opened)
    }

    @Test
    fun imageViewerPage_showsFullImageAndAllInfo_andBack() = runComposeUiTest {
        val info = LocalImageInfo(
            path = "/tmp/perception_fixtures/beach.jpg",
            name = "beach.jpg",
            sizeBytes = 204_800,
            modifiedAt = 1_700_000_000_000L,
            width = 1920,
            height = 1080,
            takenAt = 1_690_000_000_000L,
            location = ImageGeoPoint(31.2304, 121.4737),
        )
        var back = false
        setContent {
            ImageViewerPage(
                path = info.path,
                onBack = { back = true },
                imageInfoProvider = { info },
            )
        }

        onNodeWithText("图片详情").assertExists()
        onNodeWithContentDescription("大图 beach.jpg").assertExists()
        waitForText("1920 × 1080", substring = false)
        onNodeWithText("文件名").assertExists()
        onNodeWithText("beach.jpg").assertExists()
        onNodeWithText("JPG").assertExists()
        onNodeWithText("200 KB").assertExists()
        onNodeWithText(info.path).assertExists()
        onNodeWithText("31.2304°N, 121.4737°E").assertExists()
        onNodeWithText(formatLocalDateTime(1_690_000_000_000L)).assertExists()
        onNodeWithText(formatLocalDateTime(1_700_000_000_000L)).assertExists()

        onNodeWithText("返回").performClick()
        assertTrue(back)
    }

    @Test
    fun imageList_sortMenuAndDirectionToggle_reordersImages() = runComposeUiTest {
        val infos = mapOf(
            "/tmp/beach.jpg" to LocalImageInfo(
                path = "/tmp/beach.jpg", name = "beach.jpg", sizeBytes = 100, modifiedAt = 1_000L,
                width = 40, height = 30, takenAt = 2_000L,
            ),
            "/tmp/sea.png" to LocalImageInfo(
                path = "/tmp/sea.png", name = "sea.png", sizeBytes = 300, modifiedAt = 3_000L,
                width = 40, height = 30, takenAt = 1_000L,
                location = ImageGeoPoint(31.2304, 121.4737),
            ),
        )
        fun leftOf(text: String): Float =
            onAllNodesWithText(text).fetchSemanticsNodes().firstOrNull()?.boundsInRoot?.left ?: Float.MAX_VALUE

        setContent {
            MessageBubble(
                role = ChatRole.ASSISTANT,
                text = "找到 2 张海边的图片",
                images = infos.keys.toList(),
                imageInfoProvider = { infos[it] },
            )
        }

        onNodeWithText("查看全部 2 张图片").performClick()
        waitForText("31.2304°N, 121.4737°E")
        // 默认按拍照时间降序：beach(2000) 在 sea(1000) 之前
        waitForIdle()
        assertTrue(leftOf("beach.jpg") < leftOf("sea.png"))

        // 切换为按地点：有 GPS 的 sea 排在无地点的 beach 之前
        onNodeWithText("排序：拍照时间 ↓").performClick()
        onNodeWithText("地点").performClick()
        onNodeWithText("排序：地点 ↓").assertExists()
        waitForIdle()
        assertTrue(leftOf("sea.png") < leftOf("beach.jpg"))

        // 切换升序：按钮标签变为升序箭头
        onNodeWithText("降序").performClick()
        onNodeWithText("排序：地点 ↑").assertExists()
        onNodeWithText("升序").assertExists()
    }
}