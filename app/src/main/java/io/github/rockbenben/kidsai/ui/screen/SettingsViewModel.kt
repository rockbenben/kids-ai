package io.github.rockbenben.kidsai.ui.screen

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.rockbenben.kidsai.app.AppContainer
import io.github.rockbenben.kidsai.asr.device.DeviceModelState
import io.github.rockbenben.kidsai.data.settings.ApiKeyStore
import io.github.rockbenben.kidsai.data.settings.AppSettings
import io.github.rockbenben.kidsai.tts.TtsEngineMode
import io.github.rockbenben.kidsai.asr.toAsrProviderSelection
import io.github.rockbenben.kidsai.realtime.toRealtimeSelection
import io.github.rockbenben.kidsai.realtime.withRealtimeProvider
import io.github.rockbenben.kidsai.tts.toTtsProviderSelection
import io.github.rockbenben.kidsai.data.settings.ChildAgeGroup
import io.github.rockbenben.kidsai.data.settings.ResponseLength
import io.github.rockbenben.kidsai.data.settings.SettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * 设置页状态（方案 §51 / §70）。
 *
 * 所有读写都走 DataStore，UI 层不接触任何存储 API。
 *
 * 唯一的例外是 **API 密钥**：它在加密存储里（见 [ApiKeyStore]），
 * 所以这里单独暴露 [currentApiKey]。把两者混在一起的话，
 * 将来有人往设置里加字段时不会意识到自己在写一个加密容器。
 */
class SettingsViewModel(
    private val repository: SettingsRepository,
    private val apiKeyStore: ApiKeyStore,
    /**
     * 端侧识别模型的状态。
     *
     * 是**流**而不是布尔：模型在后台解压，用户随时可能正在看这一页，
     * 状态会从「正在准备」变成「已就绪」。快照成布尔的话，
     * 用户看到的就是他打开这一页那一刻的旧值。
     */
    val deviceModelState: StateFlow<DeviceModelState>,
) : ViewModel() {

    val settings: StateFlow<AppSettings> = repository.settings.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
        initialValue = AppSettings(),
    )

    /**
     * 这台设备上密钥**能不能存下来**（见 [ApiKeyStore.available]）。
     *
     * 不可用时用户看到的现象是「点了保存什么都没发生」—— 所以设置页
     * 必须把原因和出路说出来，否则那台设备上「客户端直连供应商」
     * 这条路是彻底用不了的，而用户完全不知道为什么。
     *
     * **是布尔而不是流**：这个能力在 [ApiKeyStore] 构造时就定下来了，
     * 一次运行里不会变。做成流会让界面去等一个永远不会到来的第二次发射。
     */
    val apiKeyStorageAvailable: Boolean = apiKeyStore.available

    /**
     * 当前选中供应商已保存的密钥。null 表示还没填过。
     *
     * 界面上只用来判断「显示已保存还是提示去填」，
     * **不回显到输入框里** —— 用户改供应商再切回来时，
     * 输入框是空的比突然出现一串密钥更安全，也更符合预期。
     */
    private val _currentApiKey = MutableStateFlow<String?>(null)
    val currentApiKey: StateFlow<String?> = _currentApiKey.asStateFlow()

    /**
     * 当前选中**语音合成**供应商已保存的密钥。null 表示还没填过。
     *
     * ⚠️ 与 [currentApiKey] **分开**是必须的：语音合成的供应商可以与对话
     * 不同（比如对话用 DeepSeek、语音用 SiliconFlow），而密钥是按供应商 id
     * 存的。共用一个值的话，设置页会在语音那一栏显示成「还没填」——
     * 而用户明明填过，于是他会跑去同一个网站再申请一个。
     */
    private val _currentTtsApiKey = MutableStateFlow<String?>(null)
    val currentTtsApiKey: StateFlow<String?> = _currentTtsApiKey.asStateFlow()

    /**
     * 当前选中**语音识别**供应商已保存的密钥。
     *
     * 理由同上。⚠️ 本机识别不需要密钥，这时它恒为 null —— 调用方
     * 要靠 `spec.apiKeyOptional` / `isOnDevice` 判断，不能把 null 当成「没配好」。
     */
    private val _currentAsrApiKey = MutableStateFlow<String?>(null)
    val currentAsrApiKey: StateFlow<String?> = _currentAsrApiKey.asStateFlow()

    /**
     * 当前选中**实时语音**那一家已保存的密钥。
     *
     * 理由同 [currentAsrApiKey]。⚠️ 实时目录里的 id 与对话/识别/合成**同名**
     * （`openai` / `qwen`）—— 那是刻意的：同一个厂商的 key 本来就是同一个，
     * 同名意味着**填一次三处共用**。
     */
    private val _currentRealtimeApiKey = MutableStateFlow<String?>(null)
    val currentRealtimeApiKey: StateFlow<String?> = _currentRealtimeApiKey.asStateFlow()

    init {
        viewModelScope.launch {
            settings.collect { refreshApiKeys(it) }
        }
    }

    private fun refreshApiKeys(current: AppSettings) {
        _currentApiKey.value = apiKeyStore.get(current.llmProviderId)
        _currentAsrApiKey.value = apiKeyStore.get(current.toAsrProviderSelection().spec.id)
        _currentRealtimeApiKey.value = apiKeyStore.get(current.toRealtimeSelection().spec.id)
        // 归一化在 toTtsProviderSelection 里 —— 语音合成的供应商
        // 默认跟随对话供应商，而对话那家可能根本不做语音合成。
        _currentTtsApiKey.value =
            apiKeyStore.get(current.toTtsProviderSelection().spec.id)
    }

    fun setChildAgeGroup(value: ChildAgeGroup) = update { it.copy(childAgeGroup = value) }

    fun setResponseLength(value: ResponseLength) = update { it.copy(responseLength = value) }

    fun setSpeechRate(value: Float) = update { it.copy(speechRate = value) }

    fun setWaitTimeout(timeoutMs: Long) = update { it.copy(waitTimeoutMs = timeoutMs) }

    fun setSaveHistory(value: Boolean) = update { it.copy(saveHistory = value) }

    fun setShowDebugPanel(value: Boolean) = update { it.copy(showDebugPanel = value) }

    /**
     * 设置自建 Backend 的地址。
     *
     * 空白表示「不配置」—— 清掉之后所有远端能力都会停用，
     * 但**本机 TTS 仍然可用**，而且对话页会明确告诉你为什么没反应。
     */
    fun setServerUrl(value: String) =
        update { it.copy(serverUrl = value.trim().takeIf { url -> url.isNotEmpty() }) }

    /** 选择用哪种 TTS 引擎（方案 §71）。 */
    fun setTtsEngineMode(value: TtsEngineMode) = update { it.copy(ttsEngineMode = value) }

    // -----------------------------------------------------------------------
    // AI 供应商
    // -----------------------------------------------------------------------

    /**
     * 换供应商。
     *
     * 刻意**不动密钥**：每家一个密钥分别存着，切回来还在
     * （见 [ApiKeyStore] 的说明）。
     */
    fun setLlmProvider(providerId: String) = update { it.copy(llmProviderId = providerId) }

    /** 覆盖接口地址。空白表示恢复目录里的默认值。 */
    fun setLlmEndpoint(value: String) =
        update { it.copy(llmEndpoint = value.trim().takeIf { url -> url.isNotEmpty() }) }

    /** 覆盖模型名。空白表示恢复目录里的默认值。 */
    fun setLlmModel(value: String) =
        update { it.copy(llmModel = value.trim().takeIf { name -> name.isNotEmpty() }) }

    // --- 语音识别 ---

    /** 换语音识别供应商。密钥按供应商 id 共用，切回来还在。 */
    fun setAsrProvider(providerId: String) = update { it.copy(asrProviderId = providerId) }

    fun setAsrEndpoint(value: String) =
        update { it.copy(asrEndpoint = value.trim().takeIf { url -> url.isNotEmpty() }) }

    fun setAsrModel(value: String) =
        update { it.copy(asrModel = value.trim().takeIf { name -> name.isNotEmpty() }) }

    // --- 语音合成 ---

    /**
     * 换语音合成供应商。密钥按供应商 id 共用，切回来还在。
     *
     * 刻意**不动音色**：音色是各厂商自己的名字空间，换供应商后旧名字
     * 多半不再适用。但把它一并清掉更糟 —— 用户切回来时会发现自己
     * 精心挑的音色没了，而且不知道是谁清的。
     * 设置页里那行「换供应商后要重新选一次」就是为此存在的。
     */
    fun setTtsProvider(providerId: String) = update { it.copy(ttsProviderId = providerId) }

    // -----------------------------------------------------------------------
    // 实时语音
    // -----------------------------------------------------------------------

    /**
     * 开 / 关实时模式。
     *
     * ⚠️ 它**不会**打断正在进行的会话：路由是在会话开始时锁定的
     * （见 `SwitchingConversationEngine`），下一次「开始对话」才生效。
     * 设置页的文案必须说清这一点 —— 否则用户会以为「开了但没反应」。
     */
    fun setRealtimeEnabled(enabled: Boolean) = update { it.copy(realtimeEnabled = enabled) }

    // 「换家时把上一家的模型/地址/音色覆盖一起清掉」在
    // `AppSettings.withRealtimeProvider` 里 —— 抽出去是为了能直接测
    // （下拉菜单在 Robolectric 里点不到）。
    fun setRealtimeProvider(providerId: String) = update { it.withRealtimeProvider(providerId) }

    fun setRealtimeModel(model: String) = update {
        it.copy(realtimeModel = model.trim().takeIf { m -> m.isNotEmpty() })
    }

    fun setRealtimeEndpoint(endpoint: String) = update {
        it.copy(realtimeEndpoint = endpoint.trim().takeIf { e -> e.isNotEmpty() })
    }

    fun setRealtimeVoice(voice: String) = update {
        it.copy(realtimeVoice = voice.trim().takeIf { v -> v.isNotEmpty() })
    }

    fun setTtsEndpoint(value: String) =
        update { it.copy(ttsEndpoint = value.trim().takeIf { url -> url.isNotEmpty() }) }

    fun setTtsModel(value: String) =
        update { it.copy(ttsModel = value.trim().takeIf { name -> name.isNotEmpty() }) }

    /** 选音色。空白表示恢复该供应商的默认音色。 */
    fun setTtsVoice(value: String) =
        update { it.copy(voiceId = value.trim().takeIf { name -> name.isNotEmpty() }) }

    /**
     * 保存密钥。
     *
     * 空白等同于删除 —— 用户清空输入框就是「不想用了」，
     * 留一个空串在存储里会变成另一种状态（存在但为空）。
     */
    fun saveApiKey(apiKey: String) {
        viewModelScope.launch {
            val providerId = settings.value.llmProviderId
            apiKeyStore.put(providerId, apiKey.trim())
            _currentApiKey.value = apiKeyStore.get(providerId)
        }
    }

    /** 删除当前供应商的密钥。 */
    fun clearApiKey() {
        viewModelScope.launch {
            val providerId = settings.value.llmProviderId
            apiKeyStore.remove(providerId)
            _currentApiKey.value = null
        }
    }

    /**
     * 给**指定**供应商存密钥。
     *
     * ## 为什么需要它（而不是只靠 [saveApiKey]）
     *
     * [saveApiKey] 只会写「对话供应商」那一个 id。而语音识别与语音合成的供应商
     * 可以和对话不同 —— 那时用户在**自己那一栏里根本找不到填密钥的地方**，
     * 只能回上去改对话供应商，而那样又会把对话也一起改掉。
     *
     * 真机反馈原话：「语音识别和语音合成没有看到可以填 key 的地方」。
     *
     * 存完立刻把三条流都刷一遍：密钥按 id 共用，改一条可能同时影响三栏
     * （比如语音识别与对话选了同一家）。
     */
    fun saveApiKeyFor(providerId: String, apiKey: String) {
        viewModelScope.launch {
            apiKeyStore.put(providerId, apiKey.trim())
            refreshApiKeys(settings.value)
        }
    }

    /** 删掉**指定**供应商的密钥。理由同 [saveApiKeyFor]。 */
    fun clearApiKeyFor(providerId: String) {
        viewModelScope.launch {
            apiKeyStore.remove(providerId)
            refreshApiKeys(settings.value)
        }
    }

    /** 删掉全部供应商的密钥（设置页的隐私入口）。 */
    fun clearAllApiKeys() {
        viewModelScope.launch {
            apiKeyStore.clearAll()
            refreshApiKeys(settings.value)
        }
    }

    private fun update(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch { repository.update(transform) }
    }

    companion object {
        private const val SUBSCRIPTION_TIMEOUT_MS = 5_000L

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SettingsViewModel(
                    repository = container.settingsRepository,
                    apiKeyStore = container.apiKeyStore,
                    deviceModelState = container.onDeviceModelState,
                )
            }
        }
    }
}
