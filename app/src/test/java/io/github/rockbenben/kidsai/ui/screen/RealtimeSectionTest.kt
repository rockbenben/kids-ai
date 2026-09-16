package io.github.rockbenben.kidsai.ui.screen

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.rockbenben.kidsai.R
import io.github.rockbenben.kidsai.data.settings.AppSettings
import io.github.rockbenben.kidsai.realtime.RealtimeProviderCatalog
import io.github.rockbenben.kidsai.realtime.RealtimeSelection
import io.github.rockbenben.kidsai.realtime.RealtimeProtocol
import io.github.rockbenben.kidsai.realtime.toRealtimeSelection
import io.github.rockbenben.kidsai.realtime.withRealtimeProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 实时语音那一栏。
 *
 * ## ⚠️ 这组用例是被**扫描器逼出来写的**
 *
 * 第一版写完（8 个 testTag、零测试）跑 `scan-unwired.py --check`，
 * 它报了 8 处「testTag 常量没人引用」—— 而那正是那个工具设计要抓的：
 *
 * > `*_TAG` 的唯一用途就是被测试找到。生产代码里挂着
 * > `Modifier.testTag(FOO_TAG)` 会让「有没有人用」的扫描判它活着，
 * > 所以它永远不出现在死代码报告里 —— **只有专门查 testTag 那一组才抓得到。**
 *
 * 结论是**补测试**，不是把它加进基线。
 */
@RunWith(AndroidJUnit4::class)
class RealtimeSectionTest {

    @get:Rule
    val compose = createComposeRule()

    private val enabledChanges = mutableListOf<Boolean>()
    private val providerChanges = mutableListOf<String>()
    private val savedKeys = mutableListOf<String>()

    private var lastModel: String? = null
    private var lastEndpoint: String? = null
    private var lastVoice: String? = null

    private fun render(
        settings: AppSettings,
        savedApiKey: String? = null,
    ) {
        compose.setContent {
            RealtimeSection(
                settings = settings,
                savedApiKey = savedApiKey,
                storageAvailable = true,
                onEnabledChange = { enabledChanges += it },
                onProviderChange = { providerChanges += it },
                onModelChange = { lastModel = it },
                onEndpointChange = { lastEndpoint = it },
                onVoiceChange = { lastVoice = it },
                onSaveApiKey = { savedKeys += it },
                onClearApiKey = {},
            )
        }
    }

    private fun byTag(tag: String) = compose.onNodeWithTag(tag)

    // -----------------------------------------------------------------------
    // 开关
    // -----------------------------------------------------------------------

    @Test
    fun `默认关着，而且关着时不显示任何输入框`() {
        // 关着还摆一屏输入框的话，用户会以为「已经开了」——
        // 而他其实还在走原来那条路。
        render(AppSettings(realtimeEnabled = false))

        byTag(REALTIME_TOGGLE_TAG).assertIsDisplayed()
        compose.onNodeWithTag(REALTIME_PROVIDER_PICKER_TAG).assertDoesNotExist()
        compose.onNodeWithTag(REALTIME_ENDPOINT_FIELD_TAG).assertDoesNotExist()
        compose.onNodeWithTag(REALTIME_MODEL_FIELD_TAG).assertDoesNotExist()
        compose.onNodeWithTag(REALTIME_VOICE_FIELD_TAG).assertDoesNotExist()
        compose.onNodeWithTag(REALTIME_KEY_FIELD_TAG).assertDoesNotExist()
    }

    @Test
    fun `打开之后输入框都出来了`() {
        render(AppSettings(realtimeEnabled = true, realtimeProviderId = "openai"))

        byTag(REALTIME_TOGGLE_TAG).assertIsDisplayed()
        byTag(REALTIME_PROVIDER_PICKER_TAG).assertIsDisplayed()
        byTag(REALTIME_ENDPOINT_FIELD_TAG).assertIsDisplayed()
        byTag(REALTIME_MODEL_FIELD_TAG).assertIsDisplayed()
        byTag(REALTIME_VOICE_FIELD_TAG).assertIsDisplayed()
        byTag(REALTIME_KEY_FIELD_TAG).assertIsDisplayed()
        byTag(REALTIME_SAVE_KEY_TAG).assertIsDisplayed()
        byTag(REALTIME_STATUS_TAG).assertIsDisplayed()
    }

    @Test
    fun `点开关会回调`() {
        render(AppSettings(realtimeEnabled = false))

        byTag(REALTIME_TOGGLE_TAG).performClick()

        assertEquals(listOf(true), enabledChanges)
    }

    // -----------------------------------------------------------------------
    // 输入
    // -----------------------------------------------------------------------

    @Test
    fun `地址、模型、音色都能改`() {
        render(AppSettings(realtimeEnabled = true, realtimeProviderId = "openai"))

        byTag(REALTIME_ENDPOINT_FIELD_TAG).performTextInput("wss://proxy.test/v1/realtime")
        byTag(REALTIME_MODEL_FIELD_TAG).performTextInput("gpt-realtime-2.1")
        byTag(REALTIME_VOICE_FIELD_TAG).performTextInput("marin")

        assertEquals("wss://proxy.test/v1/realtime", lastEndpoint)
        assertEquals("gpt-realtime-2.1", lastModel)
        assertEquals("marin", lastVoice)
    }

    @Test
    fun `密钥栏能存 —— 而且是存给它自己那一家`() {
        render(
            AppSettings(realtimeEnabled = true, realtimeProviderId = "openai"),
            savedApiKey = null,
        )

        byTag(REALTIME_KEY_FIELD_TAG).performTextInput("sk-realtime")
        byTag(REALTIME_SAVE_KEY_TAG).performClick()

        assertEquals(listOf("sk-realtime"), savedKeys)
    }

    @Test
    fun `选择器显示的是当前那一家`() {
        render(AppSettings(realtimeEnabled = true, realtimeProviderId = "openai"))

        compose.onNodeWithText(RealtimeProviderCatalog.openAi.label).assertIsDisplayed()
    }

    @Test
    fun `换供应商会把上一家的模型、地址、音色一起清掉`() {
        // ⚠️ 这条**不走界面**：下拉菜单是个 popup，在这套 Robolectric 里
        // 点不到（实测「找不到那个节点」，而菜单根本没组合出来）。
        // 所以那条逻辑被抽成了纯函数 `AppSettings.withRealtimeProvider` ——
        // 不该因为「界面点不到」就没人守。
        //
        // 不清的后果：从 OpenAI 换到 Qwen 之后，地址还指着 OpenAI 那台，
        // 而模型名是 OpenAI 的 —— 握手失败，而报错指不到「你换过供应商」。
        val before = AppSettings(
            realtimeEnabled = true,
            realtimeProviderId = "openai",
            realtimeModel = "gpt-realtime-2.1",
            realtimeEndpoint = "wss://proxy.test/v1/realtime",
            realtimeVoice = "marin",
        )

        val after = before.withRealtimeProvider(RealtimeProviderCatalog.qwenOmni.id)

        assertEquals(RealtimeProviderCatalog.qwenOmni.id, after.realtimeProviderId)
        assertEquals(null, after.realtimeModel)
        assertEquals(null, after.realtimeEndpoint)
        assertEquals(null, after.realtimeVoice)
        // 开关状态不该被顺手改掉 —— 换一家不等于关掉实时。
        assertEquals(true, after.realtimeEnabled)
    }

    // -----------------------------------------------------------------------
    // 状态行（纯函数，直接测）
    // -----------------------------------------------------------------------

    @Test
    fun `地址还没填时说「还差地址」，而不是「还差密钥」`() {
        // ⚠️ 顺序很要紧。Qwen-Omni 那种要自己填地址的，填了密钥也连不上 ——
        // 而用户会以为是密钥的问题，反复重填。
        val selection = AppSettings(
            realtimeEnabled = true,
            realtimeProviderId = RealtimeProviderCatalog.qwenOmni.id,
        ).toRealtimeSelection()

        assertEquals(R.string.settings_realtime_need_url, realtimeStatusRes(selection, "sk-x"))
    }

    @Test
    fun `地址有了但没填密钥时说「还差密钥」`() {
        val selection = selectionFor("openai")

        assertEquals(R.string.settings_realtime_need_key, realtimeStatusRes(selection, null))
    }

    @Test
    fun `都齐了说「已就绪」`() {
        assertEquals(
            R.string.settings_realtime_ready,
            realtimeStatusRes(selectionFor("openai"), "sk-x"),
        )
    }

    @Test
    fun `填了地址之后 Qwen 也能就绪 —— 它的地址本来就要用户自己填`() {
        val base = AppSettings(
            realtimeEnabled = true,
            realtimeProviderId = RealtimeProviderCatalog.qwenOmni.id,
            realtimeEndpoint = "wss://ws-abc.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime",
        ).toRealtimeSelection()

        assertTrue("填了地址就该算配好：${base.url()}", base.isConfigured)
        assertEquals(R.string.settings_realtime_ready, realtimeStatusRes(base, "sk-x"))
    }

    @Test
    fun `OpenAI 那种带模板的，不填地址也算配好`() {
        val selection = selectionFor("openai")

        assertEquals(
            "wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1",
            selection.url(),
        )
        assertTrue(selection.isConfigured)
    }

    @Test
    fun `拼出来的连接配置带上这一家的字段风格`() {
        // ⚠️ 这条守的是「Qwen 用的是 pcm + sample_rate，OpenAI 是 audio/pcm + rate」。
        // 拿错风格的话，最坏情况是会话配置被拒 ——
        // 而表现是「连上了但一句话都不回」。
        val qwen = selectionFor(RealtimeProviderCatalog.qwenOmni.id, endpoint = "wss://x/y")
        val config = qwen.connectionConfig("sk-x", "你是小伙伴。")

        assertEquals(RealtimeProtocol.Flavor.DASHSCOPE, config!!.session.flavor)
        assertEquals(RealtimeProtocol.Flavor.OPENAI, selectionFor("openai").connectionConfig("sk-x", "x")!!.session.flavor)
    }

    @Test
    fun `没配好时不给连接配置 —— 别发一个注定失败的连接`() {
        val qwenNoUrl = selectionFor(RealtimeProviderCatalog.qwenOmni.id)
        assertEquals(null, qwenNoUrl.connectionConfig("sk-x", "x"))
    }

    private fun selectionFor(id: String, endpoint: String? = null): RealtimeSelection =
        AppSettings(
            realtimeEnabled = true,
            realtimeProviderId = id,
            realtimeEndpoint = endpoint,
        ).toRealtimeSelection()
}
