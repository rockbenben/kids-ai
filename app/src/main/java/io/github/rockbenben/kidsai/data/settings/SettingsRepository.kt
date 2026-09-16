package io.github.rockbenben.kidsai.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.rockbenben.kidsai.tts.TtsEngineMode
import io.github.rockbenben.kidsai.util.Logger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

/** 设置读写（方案 §70）。 */
interface SettingsRepository {

    val settings: Flow<AppSettings>

    suspend fun update(transform: (AppSettings) -> AppSettings)

    /** 恢复默认（家长「清除全部数据」时会用到，方案 §55）。 */
    suspend fun reset()
}

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "kids_ai_settings",
)

/**
 * 没存过任何设置时的值。
 *
 * ## ⚠️ 为什么必须有这一个常量，而不是在每个 `?:` 后面各写一份
 *
 * 这里原来每读一个键就顺手写一个默认值（`?: 1_800L`、`?: 1.0f`…），
 * 于是**同一个默认值有两份定义**：一份在 [AppSettings] 的数据类默认参数里，
 * 一份在这里。而生效的是**这一份**。
 *
 * 2026-09-18 就踩了：把 `AppSettings.waitTimeoutMs` 从 1800 改成 800
 * （为了「像豆包一样快」），而这里还写着 `?: 1_800L` ——
 * **改了个寂寞**，真机上仍然是 1800。而任何测试都不会红：
 * 数据类测试读的是 `AppSettings()`，而仓库这一层**当时根本没有测试**。
 *
 * 现在只有一份来源：[AppSettings] 的默认参数，
 * 并且 `SettingsRepositoryMappingTest` 钉住「空 store 读出来必须等于 `AppSettings()`」。
 */
internal val DEFAULT_SETTINGS = AppSettings()

/**
 * 把 DataStore 里的键值映射成 [AppSettings]。
 *
 * ## 为什么是**顶层纯函数**而不是类里的私有方法
 *
 * `DataStoreSettingsRepository` 需要 Android 的 `Context`，在 JVM 测试里造不出来 ——
 * 所以那一层**一直没有任何测试**，而上面那个默认值 bug 就是这么漏过去的。
 * 抽成纯函数之后，测试可以直接喂一个 `emptyPreferences()`。
 */
internal fun toAppSettings(prefs: Preferences): AppSettings = AppSettings(
    childAgeGroup = prefs[SettingsKeys.KEY_CHILD_AGE_GROUP]
        ?.let { name -> ChildAgeGroup.entries.firstOrNull { it.name == name } }
        ?: DEFAULT_SETTINGS.childAgeGroup,
    speechRate = prefs[SettingsKeys.KEY_SPEECH_RATE] ?: DEFAULT_SETTINGS.speechRate,
    waitTimeoutMs = prefs[SettingsKeys.KEY_WAIT_TIMEOUT_MS] ?: DEFAULT_SETTINGS.waitTimeoutMs,
    responseLength = prefs[SettingsKeys.KEY_RESPONSE_LENGTH]
        ?.let { name -> ResponseLength.entries.firstOrNull { it.name == name } }
        ?: DEFAULT_SETTINGS.responseLength,
    saveHistory = prefs[SettingsKeys.KEY_SAVE_HISTORY] ?: DEFAULT_SETTINGS.saveHistory,
    ttsEngineMode = prefs[SettingsKeys.KEY_TTS_ENGINE_MODE]
        ?.let { name -> TtsEngineMode.entries.firstOrNull { it.name == name } }
        ?: DEFAULT_SETTINGS.ttsEngineMode,
    voiceId = prefs[SettingsKeys.KEY_VOICE_ID],
    serverUrl = prefs[SettingsKeys.KEY_SERVER_URL],
    llmProviderId = prefs[SettingsKeys.KEY_LLM_PROVIDER_ID] ?: DEFAULT_SETTINGS.llmProviderId,
    llmEndpoint = prefs[SettingsKeys.KEY_LLM_ENDPOINT],
    llmModel = prefs[SettingsKeys.KEY_LLM_MODEL],
    asrProviderId = prefs[SettingsKeys.KEY_ASR_PROVIDER_ID] ?: DEFAULT_SETTINGS.asrProviderId,
    asrEndpoint = prefs[SettingsKeys.KEY_ASR_ENDPOINT],
    asrModel = prefs[SettingsKeys.KEY_ASR_MODEL],
    // 刻意**不给默认值**：null 有含义（跟随对话供应商），
    // 在这里填 `TtsProviderCatalog.default.id` 会让那个含义消失。
    ttsProviderId = prefs[SettingsKeys.KEY_TTS_PROVIDER_ID],
    ttsEndpoint = prefs[SettingsKeys.KEY_TTS_ENDPOINT],
    ttsModel = prefs[SettingsKeys.KEY_TTS_MODEL],
    showDebugPanel = prefs[SettingsKeys.KEY_SHOW_DEBUG_PANEL] ?: DEFAULT_SETTINGS.showDebugPanel,
    realtimeEnabled = prefs[SettingsKeys.KEY_REALTIME_ENABLED] ?: DEFAULT_SETTINGS.realtimeEnabled,
    realtimeProviderId = prefs[SettingsKeys.KEY_REALTIME_PROVIDER_ID]
        ?: DEFAULT_SETTINGS.realtimeProviderId,
    realtimeModel = prefs[SettingsKeys.KEY_REALTIME_MODEL],
    realtimeEndpoint = prefs[SettingsKeys.KEY_REALTIME_ENDPOINT],
    realtimeVoice = prefs[SettingsKeys.KEY_REALTIME_VOICE],
)

/** 基于 DataStore Preferences 的实现。 */
class DataStoreSettingsRepository(
    context: Context,
) : SettingsRepository {

    private val dataStore = context.applicationContext.settingsDataStore

    override val settings: Flow<AppSettings> = dataStore.data
        .catch { throwable ->
            // 方案 §84：设置读不出来也不能让 App 崩，退回默认值。
            Logger.e(TAG, throwable) { "failed to read settings, falling back to defaults" }
            if (throwable is IOException) emit(androidx.datastore.preferences.core.emptyPreferences())
            else throw throwable
        }
        .map { toAppSettings(it) }

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        dataStore.edit { preferences ->
            val next = transform(toAppSettings(preferences))
            preferences[SettingsKeys.KEY_CHILD_AGE_GROUP] = next.childAgeGroup.name
            preferences[SettingsKeys.KEY_SPEECH_RATE] = next.speechRate
            preferences[SettingsKeys.KEY_WAIT_TIMEOUT_MS] = next.waitTimeoutMs
            preferences[SettingsKeys.KEY_RESPONSE_LENGTH] = next.responseLength.name
            preferences[SettingsKeys.KEY_SAVE_HISTORY] = next.saveHistory
            preferences[SettingsKeys.KEY_SHOW_DEBUG_PANEL] = next.showDebugPanel
            preferences[SettingsKeys.KEY_TTS_ENGINE_MODE] = next.ttsEngineMode.name

            val voiceId = next.voiceId
            if (voiceId == null) preferences.remove(SettingsKeys.KEY_VOICE_ID) else preferences[SettingsKeys.KEY_VOICE_ID] = voiceId

            val serverUrl = next.serverUrl
            if (serverUrl == null) preferences.remove(SettingsKeys.KEY_SERVER_URL) else preferences[SettingsKeys.KEY_SERVER_URL] = serverUrl

            preferences[SettingsKeys.KEY_LLM_PROVIDER_ID] = next.llmProviderId
            // 覆盖项为 null 时**删掉键**而不是写空串：
            // 写空串的话「没覆盖」和「覆盖成空」就分不出来了，
            // 而前者要用目录默认值、后者是用户填错了。
            val llmEndpoint = next.llmEndpoint
            if (llmEndpoint == null) preferences.remove(SettingsKeys.KEY_LLM_ENDPOINT) else preferences[SettingsKeys.KEY_LLM_ENDPOINT] = llmEndpoint
            val llmModel = next.llmModel
            if (llmModel == null) preferences.remove(SettingsKeys.KEY_LLM_MODEL) else preferences[SettingsKeys.KEY_LLM_MODEL] = llmModel

            preferences[SettingsKeys.KEY_ASR_PROVIDER_ID] = next.asrProviderId
            val asrEndpoint = next.asrEndpoint
            if (asrEndpoint == null) preferences.remove(SettingsKeys.KEY_ASR_ENDPOINT) else preferences[SettingsKeys.KEY_ASR_ENDPOINT] = asrEndpoint
            val asrModel = next.asrModel
            if (asrModel == null) preferences.remove(SettingsKeys.KEY_ASR_MODEL) else preferences[SettingsKeys.KEY_ASR_MODEL] = asrModel

            // 语音合成：供应商 id 为 null 表示「跟随对话供应商」，
            // 所以要**删掉键**而不是写空串 —— 写空串的话
            // 「没选过」和「选了个不存在的 id」就分不出来了。
            val ttsProviderId = next.ttsProviderId
            if (ttsProviderId == null) preferences.remove(SettingsKeys.KEY_TTS_PROVIDER_ID) else preferences[SettingsKeys.KEY_TTS_PROVIDER_ID] = ttsProviderId
            val ttsEndpoint = next.ttsEndpoint
            if (ttsEndpoint == null) preferences.remove(SettingsKeys.KEY_TTS_ENDPOINT) else preferences[SettingsKeys.KEY_TTS_ENDPOINT] = ttsEndpoint
            val ttsModel = next.ttsModel
            if (ttsModel == null) preferences.remove(SettingsKeys.KEY_TTS_MODEL) else preferences[SettingsKeys.KEY_TTS_MODEL] = ttsModel

            // 实时语音。三个可空字段同样「null 就删键」——
            // 见上面那条说明：写空串会让「没覆盖」和「覆盖成空」分不出来。
            preferences[SettingsKeys.KEY_REALTIME_ENABLED] = next.realtimeEnabled
            preferences[SettingsKeys.KEY_REALTIME_PROVIDER_ID] = next.realtimeProviderId
            val realtimeModel = next.realtimeModel
            if (realtimeModel == null) preferences.remove(SettingsKeys.KEY_REALTIME_MODEL) else preferences[SettingsKeys.KEY_REALTIME_MODEL] = realtimeModel
            val realtimeEndpoint = next.realtimeEndpoint
            if (realtimeEndpoint == null) preferences.remove(SettingsKeys.KEY_REALTIME_ENDPOINT) else preferences[SettingsKeys.KEY_REALTIME_ENDPOINT] = realtimeEndpoint
            val realtimeVoice = next.realtimeVoice
            if (realtimeVoice == null) preferences.remove(SettingsKeys.KEY_REALTIME_VOICE) else preferences[SettingsKeys.KEY_REALTIME_VOICE] = realtimeVoice
        }
    }

    override suspend fun reset() {
        dataStore.edit { it.clear() }
    }

    private companion object {
        const val TAG = "SettingsRepo"
    }
}

/**
 * DataStore 的键名。
 *
 * 抽成**顶层** object 而不是类里的 companion：顶层的 [toAppSettings]
 * 也要用它们，而顶层函数够不着类的 companion。
 */
internal object SettingsKeys {
    val KEY_CHILD_AGE_GROUP = stringPreferencesKey("child_age_group")
    val KEY_SPEECH_RATE = floatPreferencesKey("speech_rate")
    val KEY_WAIT_TIMEOUT_MS = longPreferencesKey("wait_timeout_ms")
    val KEY_RESPONSE_LENGTH = stringPreferencesKey("response_length")
    val KEY_SAVE_HISTORY = booleanPreferencesKey("save_history")
    val KEY_TTS_ENGINE_MODE = stringPreferencesKey("tts_engine_mode")
    val KEY_VOICE_ID = stringPreferencesKey("voice_id")
    val KEY_SERVER_URL = stringPreferencesKey("server_url")

    // AI 供应商选择（密钥不在这里，见 ApiKeyStore）
    val KEY_LLM_PROVIDER_ID = stringPreferencesKey("llm_provider_id")
    val KEY_LLM_ENDPOINT = stringPreferencesKey("llm_endpoint")
    val KEY_LLM_MODEL = stringPreferencesKey("llm_model")

    // 语音识别供应商选择（密钥同样不在 DataStore）
    val KEY_ASR_PROVIDER_ID = stringPreferencesKey("asr_provider_id")
    val KEY_ASR_ENDPOINT = stringPreferencesKey("asr_endpoint")
    val KEY_ASR_MODEL = stringPreferencesKey("asr_model")

    // 语音合成供应商选择（密钥同样不在 DataStore；音色复用 KEY_VOICE_ID）
    val KEY_TTS_PROVIDER_ID = stringPreferencesKey("tts_provider_id")
    val KEY_TTS_ENDPOINT = stringPreferencesKey("tts_endpoint")
    val KEY_TTS_MODEL = stringPreferencesKey("tts_model")
    val KEY_SHOW_DEBUG_PANEL = booleanPreferencesKey("show_debug_panel")

    // 实时语音（全双工那条路）。密钥同样不在 DataStore，见 ApiKeyStore。
    val KEY_REALTIME_ENABLED = booleanPreferencesKey("realtime_enabled")
    val KEY_REALTIME_PROVIDER_ID = stringPreferencesKey("realtime_provider_id")
    val KEY_REALTIME_MODEL = stringPreferencesKey("realtime_model")
    val KEY_REALTIME_ENDPOINT = stringPreferencesKey("realtime_endpoint")
    val KEY_REALTIME_VOICE = stringPreferencesKey("realtime_voice")
}
