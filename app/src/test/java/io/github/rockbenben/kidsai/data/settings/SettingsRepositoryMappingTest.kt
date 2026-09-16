package io.github.rockbenben.kidsai.data.settings

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 设置映射（DataStore 键值 ⇄ [AppSettings]）。
 *
 * ## 这一层为什么一直没测，以及漏掉了什么
 *
 * `DataStoreSettingsRepository` 需要 Android 的 `Context`，JVM 测试里造不出来 ——
 * 所以这一层**一直没有测试**。于是 2026-09-18 踩了这个：
 *
 * ```text
 * 把 AppSettings.waitTimeoutMs 从 1800 改成 800（为了「像豆包一样快」）
 * 而 SettingsRepository 里还写着   ?: 1_800L
 *   ↑ 生效的是**这一份**
 * ⇒ 改了个寂寞，真机上仍然是 1800
 * ```
 *
 * 而且**任何测试都不会红**：`AppSettings` 的测试读的是 `AppSettings()`，
 * 而仓库这一层根本没测过。用户那边看到的是「说好的变快，怎么还是一样」。
 *
 * 现在映射被抽成了顶层纯函数（[toAppSettings]），可以直接喂
 * `emptyPreferences()` —— 第一条用例就是那个 bug 的守卫。
 */
class SettingsRepositoryMappingTest {

    @Test
    fun `空 store 读出来的必须等于 AppSettings 的默认值`() {
        // ★ 这条是那个 bug 的守卫。
        //
        // 判据不能写成「仓库里有个 DEFAULTS 常量等于 AppSettings()」——
        // 那是同义反复。要断言的是**真实的映射结果**：
        // 一个键都没有的 store，读出来必须与数据类的默认值逐字段相同。
        assertEquals(
            "空的 DataStore 读出来必须就是 AppSettings() —— " +
                "有偏差就说明某个字段的默认值被写了两份，而生效的是仓库那一份",
            AppSettings(),
            toAppSettings(emptyPreferences()),
        )
    }

    @Test
    fun `存过的值会被读出来`() {
        val prefs = mutablePreferencesOf(
            SettingsKeys.KEY_CHILD_AGE_GROUP to "AGE_3_5",
            SettingsKeys.KEY_SPEECH_RATE to 1.25f,
            SettingsKeys.KEY_WAIT_TIMEOUT_MS to 1_500L,
            SettingsKeys.KEY_RESPONSE_LENGTH to "LONG",
            SettingsKeys.KEY_SAVE_HISTORY to false,
            SettingsKeys.KEY_SHOW_DEBUG_PANEL to true,
            SettingsKeys.KEY_LLM_PROVIDER_ID to "deepseek",
            SettingsKeys.KEY_LLM_MODEL to "deepseek-flash",
            SettingsKeys.KEY_SERVER_URL to "wss://example.test/ws",
        )

        val settings = toAppSettings(prefs)

        assertEquals(ChildAgeGroup.AGE_3_5, settings.childAgeGroup)
        assertEquals(1.25f, settings.speechRate, 0.0001f)
        assertEquals(1_500L, settings.waitTimeoutMs)
        assertEquals(ResponseLength.LONG, settings.responseLength)
        assertEquals(false, settings.saveHistory)
        assertEquals(true, settings.showDebugPanel)
        assertEquals("deepseek", settings.llmProviderId)
        assertEquals("deepseek-flash", settings.llmModel)
        assertEquals("wss://example.test/ws", settings.serverUrl)
    }

    @Test
    fun `枚举名认不出来时退回默认，而不是崩`() {
        // 用户在旧版本里存过一个现在被删掉的枚举值，或者 DataStore 被改坏了 ——
        // 这时 `valueOf` 会抛，而设置读不出来会让整个 App 起不来。
        val prefs = mutablePreferencesOf(
            SettingsKeys.KEY_CHILD_AGE_GROUP to "这个枚举不存在",
            SettingsKeys.KEY_RESPONSE_LENGTH to "也不存在",
        )

        val settings = toAppSettings(prefs)

        assertEquals(DEFAULT_SETTINGS.childAgeGroup, settings.childAgeGroup)
        assertEquals(DEFAULT_SETTINGS.responseLength, settings.responseLength)
    }

    @Test
    fun `语音合成的供应商没存过时是 null，而不是某个默认 id`() {
        // ⚠️ `null` 在这里**有含义**：「跟随对话供应商」。
        // 给它填一个默认 id 的话，那个含义就消失了 ——
        // 用户换了对话供应商，语音合成却还停在旧的那家。
        assertNull(toAppSettings(emptyPreferences()).ttsProviderId)
    }

    @Test
    fun `没存过的可选字段都是 null，不是空串`() {
        // 空串与 null 的区别是**有含义的**：null = 没覆盖（用目录默认值），
        // 空串 = 用户清空了（那是填错了）。
        val settings = toAppSettings(emptyPreferences())

        assertNull(settings.llmEndpoint)
        assertNull(settings.llmModel)
        assertNull(settings.asrEndpoint)
        assertNull(settings.asrModel)
        assertNull(settings.ttsEndpoint)
        assertNull(settings.ttsModel)
        assertNull(settings.voiceId)
        assertNull(settings.serverUrl)
    }

    @Test
    fun `键名不能撞车`() {
        // 两个键用同一个字符串的话，写一个会覆盖另一个 ——
        // 而表现是「改了这个设置，那个也跟着变」，很难查。
        val names = listOf(
            SettingsKeys.KEY_CHILD_AGE_GROUP,
            SettingsKeys.KEY_SPEECH_RATE,
            SettingsKeys.KEY_WAIT_TIMEOUT_MS,
            SettingsKeys.KEY_RESPONSE_LENGTH,
            SettingsKeys.KEY_SAVE_HISTORY,
            SettingsKeys.KEY_TTS_ENGINE_MODE,
            SettingsKeys.KEY_VOICE_ID,
            SettingsKeys.KEY_SERVER_URL,
            SettingsKeys.KEY_LLM_PROVIDER_ID,
            SettingsKeys.KEY_LLM_ENDPOINT,
            SettingsKeys.KEY_LLM_MODEL,
            SettingsKeys.KEY_ASR_PROVIDER_ID,
            SettingsKeys.KEY_ASR_ENDPOINT,
            SettingsKeys.KEY_ASR_MODEL,
            SettingsKeys.KEY_TTS_PROVIDER_ID,
            SettingsKeys.KEY_TTS_ENDPOINT,
            SettingsKeys.KEY_TTS_MODEL,
            SettingsKeys.KEY_SHOW_DEBUG_PANEL,
        ).map { it.name }

        assertEquals("键名有重复：$names", names.size, names.toSet().size)
    }

    @Test
    fun `未知的键不会被当成设置读出来`() {
        val prefs = mutablePreferencesOf(
            stringPreferencesKey("这是别的模块写的键") to "x",
        )
        assertEquals(AppSettings(), toAppSettings(prefs))
    }
}
