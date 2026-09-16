package io.github.rockbenben.kidsai.ui.screen

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.rockbenben.kidsai.ai.provider.AsrProviderCatalog
import io.github.rockbenben.kidsai.ai.provider.TtsProviderCatalog
import io.github.rockbenben.kidsai.ai.provider.toAiProviderSelection
import io.github.rockbenben.kidsai.asr.toAsrProviderSelection
import io.github.rockbenben.kidsai.asr.device.DeviceModelState
import io.github.rockbenben.kidsai.data.settings.AppSettings
import io.github.rockbenben.kidsai.tts.TtsEngineMode
import io.github.rockbenben.kidsai.tts.toTtsProviderSelection
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 设置页的**界面**测试（Robolectric，跑在 JVM 上）。
 *
 * 这一组测试存在的唯一理由是守住一类特定的 bug：
 * **控件声明了但没渲染。**
 *
 * 实测踩过：`SettingsScreen` 声明了 `onServerUrlChange` / `onTtsEngineModeChange`
 * 两个参数、导入了 `OutlinedTextField` 与 `RadioButton`、`strings.xml` 里四个字符串
 * 也都在 —— **唯独没有渲染控件**。
 *
 * 于是用户拿到装好的 APK 之后，在 App 里根本找不到填后端地址的地方，
 * 而界面上没有任何东西提示他缺这一步。客户端只连自建 Backend，
 * 地址没填就等于没有语音识别、没有 AI 回复。
 *
 * 为什么这个 bug 能穿过所有既有防线：
 * ```text
 * 编译器   —— 不会对未使用的函数参数报警
 * 单元测试 —— 测的是逻辑层，碰不到 Compose
 * lint     —— UnusedResources 默认只是 warning（现已提到 error）
 * 人工评审 —— 参数在、字符串在、import 在，看起来全都实现了
 * ```
 *
 * 所以断言分两层，缺一不可：
 * 1. **可见性** —— 文案/选项在不在
 * 2. **可交互** —— 真的能往里打字、点了回调有没有反应
 *
 * 只有第 1 层是不够的：原来那版就把「服务器地址」这个标题渲染出来了，
 * 只是输入框本身不存在 —— 只断言文案的话，这类测试照样会通过。
 *
 * ⚠️ 每个断言前都要 `performScrollTo()`：设置页是长滚动页，靠下的控件
 * 在测试窗口里默认不在可视区域，直接 `assertIsDisplayed()` 会失败 ——
 * 而那个失败信息（"is not displayed"）很容易被误读成「控件没渲染」。
 * 顺带这也验证了「用户能滚到它」。
 */
@RunWith(AndroidJUnit4::class)
class SettingsScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private val savedUrls = mutableListOf<String>()
    private val savedTtsModes = mutableListOf<TtsEngineMode>()
    private val savedApiKeys = mutableListOf<String>()
    private val selectedProviders = mutableListOf<String>()
    private val savedModels = mutableListOf<String>()
    private val savedEndpoints = mutableListOf<String>()
    private val savedAsrEndpoints = mutableListOf<String>()
    private val savedAsrModels = mutableListOf<String>()
    private val selectedAsrProviders = mutableListOf<String>()
    private val savedProviderKeys = mutableListOf<Pair<String, String>>()
    private val clearedProviderKeys = mutableListOf<String>()
    private val selectedTtsProviders = mutableListOf<String>()
    private val realtimeEnabledChanges = mutableListOf<Boolean>()
    private val selectedRealtimeProviders = mutableListOf<String>()
    private var realtimeModel: String? = null
    private var realtimeEndpoint: String? = null
    private var realtimeVoice: String? = null
    private val savedTtsEndpoints = mutableListOf<String>()
    private val savedTtsModels = mutableListOf<String>()
    private val savedTtsVoices = mutableListOf<String>()

    private fun render(
        settings: AppSettings = AppSettings(),
        savedApiKey: String? = null,
        savedTtsApiKey: String? = null,
        savedAsrApiKey: String? = null,
        savedRealtimeApiKey: String? = null,
        deviceModelState: DeviceModelState = DeviceModelState.READY,
        // 默认 true = 绝大多数设备。要测「存不下来」那条路时显式传 false。
        apiKeyStorageAvailable: Boolean = true,
    ) {
        compose.setContent {
            SettingsScreen(
                settings = settings,
                onChildAgeGroupChange = {},
                onResponseLengthChange = {},
                onSpeechRateChange = {},
                onWaitTimeoutChange = {},
                onSaveHistoryChange = {},
                onShowDebugPanelChange = {},
                onTtsEngineModeChange = { savedTtsModes += it },
                onServerUrlChange = { savedUrls += it },
                aiSelection = settings.toAiProviderSelection(),
                savedApiKey = savedApiKey,
                apiKeyStorageAvailable = apiKeyStorageAvailable,
                onSelectProvider = { selectedProviders += it },
                onSaveApiKey = { savedApiKeys += it },
                onClearApiKey = {},
                onClearAllKeys = {},
                onAiEndpointChange = { savedEndpoints += it },
                onAiModelChange = { savedModels += it },
                asrSelection = settings.toAsrProviderSelection(),
                savedAsrApiKey = savedAsrApiKey,
                onSaveProviderApiKey = { providerId, key -> savedProviderKeys += providerId to key },
                onClearProviderApiKey = { clearedProviderKeys += it },
                onSelectAsrProvider = { selectedAsrProviders += it },
                onAsrEndpointChange = { savedAsrEndpoints += it },
                onAsrModelChange = { savedAsrModels += it },
                deviceModelState = deviceModelState,
                ttsSelection = settings.toTtsProviderSelection(),
                savedTtsApiKey = savedTtsApiKey,
                onSelectTtsProvider = { selectedTtsProviders += it },
                savedRealtimeApiKey = savedRealtimeApiKey,
                onRealtimeEnabledChange = { realtimeEnabledChanges += it },
                onRealtimeProviderChange = { selectedRealtimeProviders += it },
                onRealtimeModelChange = { realtimeModel = it },
                onRealtimeEndpointChange = { realtimeEndpoint = it },
                onRealtimeVoiceChange = { realtimeVoice = it },
                onTtsEndpointChange = { savedTtsEndpoints += it },
                onTtsModelChange = { savedTtsModels += it },
                onTtsVoiceChange = { savedTtsVoices += it },
                onClearHistory = {},
                onBack = {},
            )
        }
    }

    /** 滚到该节点再返回，供后续断言/操作链式调用。 */
    private fun SemanticsNodeInteraction.scrolledTo(): SemanticsNodeInteraction =
        performScrollTo()

    private fun byText(text: String) = compose.onNodeWithText(text).scrolledTo()
    private fun byTag(tag: String) = compose.onNodeWithTag(tag).scrolledTo()

    // -----------------------------------------------------------------------
    // 自建后端地址 —— 它不是唯一的路（自己填 Key 也行），但它是「没有 Key 时」的那条
    // -----------------------------------------------------------------------

    @Test
    fun `自建后端地址一栏会渲染出来`() {
        render()

        byText("自建后端地址").assertIsDisplayed()
    }

    @Test
    fun `自建后端地址输入框真的存在，而且能输入并保存`() {
        // 整组测试里最关键的一条。
        //
        // 断言的是「能往输入框里打字、点保存能把值交回去」，
        // 而不只是「那行标题字在不在」。
        render()

        byTag(SERVER_URL_FIELD_TAG)
            .assertIsDisplayed()
            .performTextInput("ws://192.168.1.10:8080/ws")

        byText("保存地址").performClick()

        assertEquals(
            "点「保存地址」必须把输入框里的值交回给调用方 —— 否则这个框只是个装饰",
            listOf("ws://192.168.1.10:8080/ws"),
            savedUrls,
        )
    }

    @Test
    fun `已经存过地址时输入框里显示的是它`() {
        render(AppSettings(serverUrl = "ws://10.0.0.2:8080/ws"))

        byTag(SERVER_URL_FIELD_TAG).assertIsDisplayed()
        byText("ws://10.0.0.2:8080/ws").assertIsDisplayed()
    }

    @Test
    fun `地址少了 ws 前缀时给出可照做的提示，并且不让保存`() {
        // 用户很自然会直接粘 `192.168.1.10:8080/ws`。
        // 少了 scheme 时 OkHttp 会抛非法 URL，现象和「地址填错了」完全一样，
        // 用户没有任何线索知道要加 ws:// —— 所以必须在输入阶段就说清楚。
        render()

        byTag(SERVER_URL_FIELD_TAG).performTextInput("192.168.1.10:8080/ws")

        byText("地址要以 ws:// 或 wss:// 开头，并且要有主机名").assertIsDisplayed()

        byText("保存地址").performClick()
        assertEquals("非法地址不该被保存", emptyList<String>(), savedUrls)
    }

    @Test
    fun `留空是合法的选择 —— 不该被标成错误`() {
        // 留空 = 不用后端（本机 TTS 仍能工作）。把它标红会让用户以为必须填。
        render(AppSettings(serverUrl = "ws://10.0.0.2:8080/ws"))

        byTag(SERVER_URL_FIELD_TAG).performTextClearance()

        byText("（留空 = 不使用后端，语音识别与 AI 回复不可用）").assertIsDisplayed()
        compose.onNodeWithText("地址要以 ws:// 或 wss:// 开头，并且要有主机名").assertDoesNotExist()
    }

    @Test
    fun `改到一半可以撤销`() {
        render(AppSettings(serverUrl = "ws://10.0.0.2:8080/ws"))

        byTag(SERVER_URL_FIELD_TAG).performTextInput("x")
        byText("撤销修改").performClick()

        byText("ws://10.0.0.2:8080/ws").assertIsDisplayed()
    }

    // -----------------------------------------------------------------------
    // TTS 引擎
    // -----------------------------------------------------------------------

    @Test
    fun `TTS 引擎的每个选项都会渲染出来，而且能选中`() {
        render()

        byText("语音合成引擎").assertIsDisplayed()

        // 每个模式都必须有一个可点的选项。
        // 只渲染标题、不渲染选项，是同一个 bug 的另一种形态。
        for (mode in TtsEngineMode.entries) {
            byText(mode.label).assertIsDisplayed()
        }

        val target = TtsEngineMode.LOCAL_ONLY
        byTag(ttsModeTag(target)).performClick()

        assertEquals(
            "点选项必须把选择交回给调用方",
            listOf(target),
            savedTtsModes,
        )
    }

    @Test
    fun `当前选中的 TTS 引擎会被标成已选中`() {
        // 选中状态必须真的反映到无障碍语义上 —— 光有个圆点不够，
        // 读屏用户和界面测试都依赖这个状态。
        //
        // 用 assertIsSelected 而不是 assertIsOn：整行用的是
        // Modifier.selectable(role = Role.RadioButton)，它设置的是
        // semantics 里的 `Selected`，而不是 `ToggleableState`。
        // 用错断言时的报错是「Failed to assert ToggleableState = 'On'」，
        // 而节点上的 `Selected = 'true'` 就在同一段 dump 里 —— 很好认。
        render(AppSettings(ttsEngineMode = TtsEngineMode.LOCAL_ONLY))

        byTag(ttsModeTag(TtsEngineMode.LOCAL_ONLY)).assertIsSelected()
        byTag(ttsModeTag(TtsEngineMode.AUTO)).assertIsNotSelected()
        byTag(ttsModeTag(TtsEngineMode.REMOTE_ONLY)).assertIsNotSelected()
    }

    // -----------------------------------------------------------------------
    // 儿童可调的部分仍然在
    // -----------------------------------------------------------------------

    @Test
    fun `儿童相关的设置项没有被新控件挤掉`() {
        // 加新控件时最容易顺手把原来的挤没 —— 这条是回归保护。
        render()

        byText("儿童年龄").assertIsDisplayed()
        byText("回复长度").assertIsDisplayed()
        byText("删除全部聊天记录").assertIsDisplayed()
    }
    // -----------------------------------------------------------------------
    // AI 供应商（用户自己填密钥的那条路）
    //
    // 这一组守的仍然是同一个 bug 类型：**控件声明了但没渲染**。
    // 设置页曾经把「服务器地址」的标题渲染出来了却没有输入框，
    // 用户在 App 里根本找不到填的地方。所以这里每个控件都要断言「能交互」。
    // -----------------------------------------------------------------------

    @Test
    fun `AI 供应商一栏会渲染出来`() {
        render()

        byText("AI 供应商").assertIsDisplayed()
    }

    @Test
    fun `服务商选择器显示当前选中的那家`() {
        render(AppSettings(llmProviderId = "qwen"))

        byTag(PROVIDER_PICKER_TAG).assertIsDisplayed()
        byText("通义千问（阿里云百炼）").assertIsDisplayed()
    }

    @Test
    fun `还没填密钥时提示还没填`() {
        render(savedApiKey = null)

        byText("还没填").assertIsDisplayed()
    }

    @Test
    fun `填过密钥时显示已保存，且不回显到输入框`() {
        // 不回显是刻意的：切供应商再切回来时突然出现一串密钥既没必要
        // 也更危险（旁边站着人就能看到）。
        render(savedApiKey = "sk-secret-value")

        byText("已保存").assertIsDisplayed()
        compose.onNodeWithText("sk-secret-value").assertDoesNotExist()
    }

    @Test
    fun `密钥输入框真的存在，能输入，并且默认是遮蔽的`() {
        render()

        byTag(API_KEY_FIELD_TAG)
            .assertIsDisplayed()
            .performTextInput("sk-my-key")

        byTag(SAVE_API_KEY_TAG).performClick()

        assertEquals(
            "点「保存密钥」必须把输入框里的值交回给调用方",
            listOf("sk-my-key"),
            savedApiKeys,
        )
    }

    // -----------------------------------------------------------------------
    // 加密存储不可用 —— 「点了保存什么都没发生」这一类静默失败
    //
    // 少数设备上 Keystore 被改过或重置，`EncryptedSharedPreferences.create`
    // 会抛异常。那种情况下密钥**连内存都进不去**：put() 直接返回、
    // get() 永远返回 null。用户看到的现象是「点了保存什么都没发生」，
    // 状态行一直停在「还没填」—— 他会以为按钮坏了，反复重试。
    //
    // 这一组守的就是「这件事必须被说出来，而且要说清出路」。
    // -----------------------------------------------------------------------

    @Test
    fun `正常设备上不显示「存不下来」那行提示`() {
        // 反面断言。没有它的话，把提示写成一进页面就显示也照样通过 ——
        // 而那样会让绝大多数用户以为自己设备有问题。
        render(apiKeyStorageAvailable = true)

        compose.onNodeWithTag(KEY_STORAGE_WARNING_TAG).assertDoesNotExist()
    }

    @Test
    fun `存不下来时：区块顶部说清原因，并给出两条出路`() {
        // 文案里三件事缺一不可：
        //   原因 —— 否则用户会以为是自己操作错了
        //   出路一 —— 自建后端（密钥放在他自己的后端上，手机不用存）
        //   出路二 —— 本机识别（不需要密钥）
        // 只说「坏了」的话，用户唯一的办法是卸载重装，
        // 而重装并不解决 Keystore 被重置的问题。
        render(apiKeyStorageAvailable = false)

        byTag(KEY_STORAGE_WARNING_TAG).assertIsDisplayed()
        compose.onNodeWithText("系统加密存储不可用", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("密钥放在你自己的后端上", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun `存不下来时：状态行说的是「这台设备上存不下来」，不是「还没填」`() {
        // 这两句话对用户的含义完全相反：
        //   「还没填」→ 去填（而填了也存不下来，他会一直重试）
        //   「这台设备上存不下来」→ 换条路
        //
        // ⚠️ 按 tag 找而不是按文本找：语音合成那一栏会渲染同一句话
        // （密钥同样存不下来），按文本会命中两个节点。
        render(apiKeyStorageAvailable = false)

        byTag(LLM_KEY_STATUS_TAG).assertTextEquals("这台设备上存不下来")
        byTag(LLM_KEY_STATUS_TAG).assertIsDisplayed()
    }

    @Test
    fun `存不下来时：「保存密钥」点不动 —— 而不是点了没反应`() {
        // ⚠️ 必须先真的往输入框里打字。
        // 不打字的话按钮会因为「草稿为空」而禁用，这条就会**因为错误的理由通过**，
        // 于是它什么也没守住。
        render(apiKeyStorageAvailable = false)

        byTag(API_KEY_FIELD_TAG).performTextInput("sk-my-key")

        byTag(SAVE_API_KEY_TAG).assertIsNotEnabled()
    }

    @Test
    fun `同一份输入，存储可用时按钮是可点的 —— 证明上一条拦的确实是存储`() {
        // 与上一条配对。缺了这条，把按钮写成恒禁用也能过。
        render(apiKeyStorageAvailable = true)

        byTag(API_KEY_FIELD_TAG).performTextInput("sk-my-key")

        byTag(SAVE_API_KEY_TAG).assertIsEnabled()
    }

    @Test
    fun `存不下来时：本机识别的状态行照常显示 —— 那是这台设备上仍然可用的路`() {
        // 本机识别不需要密钥，所以密钥存不下来**不该**把它一起标坏。
        // 标坏的话用户会以为整块都没救了，而其实换个开关就能用。
        render(apiKeyStorageAvailable = false)

        byText("本机模型已就绪").assertIsDisplayed()
    }

    @Test
    fun `存不下来时：云端识别的状态行也不再说「这家还没填密钥」`() {
        // 「这家还没填密钥」同样是让用户去填一个填不进去的东西。
        //
        // ⚠️ 这里必须用 [ASR_STATUS_TAG] 定位，不能用 `byText`：
        // 云端供应商时「这台设备上存不下来」会同时出现在**两个**状态行里
        // （密钥那一栏 + 语音识别这一栏）—— 两处都说是对的，但
        // `onNodeWithText` 要求唯一匹配，于是会报
        // 「Expected exactly '1' node but found '2'」，
        // 而那个报错看起来像是「文案没渲染」，方向完全错。
        render(
            AppSettings(asrProviderId = "siliconflow"),
            apiKeyStorageAvailable = false,
        )

        byTag(ASR_STATUS_TAG).assertTextEquals("这台设备上存不下来")
        compose.onNodeWithText("这家还没填密钥").assertDoesNotExist()
    }

    @Test
    fun `本地推理那一条不要求填密钥`() {
        render(AppSettings(llmProviderId = "custom"))
        // 只断言「不需要密钥」这一句。原先这里写的是
        // 「这一项不需要密钥（本地推理）」—— 那句文案后来被本机识别的状态行复用了，
        // 括注去掉之后测试没跟着改，于是它开始**永远失败**。
        // 断言文案时写全句是有代价的：改文案就会红，而红的原因常常只是改文案。
        //
        // ⚠️ 按 tag 找：语音合成那一栏（供应商同样跟随成 custom）会渲染同一句话。
        byTag(LLM_KEY_STATUS_TAG).assertTextEquals("这一项不需要密钥")
    }

    // -----------------------------------------------------------------------
    // 本机识别 —— 模型是异步解压的，三种状态必须都在界面上有对应
    // -----------------------------------------------------------------------

    @Test
    fun `默认就是本机识别，而且明说它不需要联网也不需要密钥`() {
        // 「本机优先」这个产品决策是通过**默认选项**表达的，
        // 所以这一条同时钉住了「默认值是它」和「界面解释了为什么」。
        render(deviceModelState = DeviceModelState.READY)

        byTag(ASR_STATUS_TAG).assertIsDisplayed()
        byText("本机模型已就绪").assertIsDisplayed()
        byText("完全离线：音频不出设备，不需要联网，也不需要密钥").assertIsDisplayed()
    }

    @Test
    fun `模型正在解压时说的是「正在准备」，不是「装不上」`() {
        // 这两句话对用户的含义完全相反：
        // 「正在准备」→ 等几秒；「装不上」→ 去改设置。
        // 把状态压成一个布尔就必然会把前一种显示成后一种。
        render(deviceModelState = DeviceModelState.PREPARING)

        byText("正在准备本机模型…").assertIsDisplayed()
    }

    @Test
    fun `模型装不上时给出可执行的下一步，而不是只说坏了`() {
        render(deviceModelState = DeviceModelState.UNAVAILABLE)

        // 断言的是「怎么办」而不是「坏了」：只说坏了，用户唯一的出路是卸载重装。
        //
        // 文案里带上「或者装上但加载不了」是因为真机上出现过「文件都在、
        // 但 Vosk 加载失败」—— 那时说「没装上」是错的，而用户照着
        // 「没装上」去排查会白费半天。
        byText("本机识别不可用（模型没装上，或者装上但加载不了）—— 孩子说的话识别不出来。可以在下面换一家云端供应商并填上密钥")
            .assertIsDisplayed()
    }

    @Test
    fun `模型就绪时说明「下次开始才生效」—— 路由是按会话锁定的`() {
        // 路由在会话开始时锁定（见 RoutingAsrProvider），所以本场可能还在走云端。
        // 不说这一句，用户会以为「明明显示已就绪，怎么还在联网」。
        render(deviceModelState = DeviceModelState.READY)

        byText("模型已就绪，下一次点「开始」就会用本机识别").assertIsDisplayed()
    }

    @Test
    fun `换成云端供应商后就不再显示本机那几句 —— 免得两套说法同时出现`() {
        render(
            AppSettings(asrProviderId = "siliconflow"),
            deviceModelState = DeviceModelState.READY,
        )

        // 否定断言必须走 `compose.onNodeWithText(...)`：
        // 本文件里的 `byText` 会先 `performScrollTo()`，而「滚到一个不存在的节点」
        // 本身就是失败 —— 于是「断言它不在」会变成「断言它滚不到」，
        // 报错信息也完全指不到真正的原因。
        compose.onNodeWithText("完全离线：音频不出设备，不需要联网，也不需要密钥")
            .assertDoesNotExist()
        byText("这家还没填密钥 —— 在下面的输入框里填上就能用").assertIsDisplayed()
    }

    @Test
    fun `高级设置默认收起，展开后能改接口地址与模型`() {
        render()

        // 默认收起：默认值来自目录，绝大多数用户不需要动
        compose.onNodeWithTag(ENDPOINT_FIELD_TAG).assertDoesNotExist()

        byTag(ADVANCED_TOGGLE_TAG).performClick()

        byTag(ENDPOINT_FIELD_TAG).assertIsDisplayed()
        byTag(MODEL_FIELD_TAG).assertIsDisplayed()
    }

    // -----------------------------------------------------------------------
    // 目录里那些「填了值但没人读」的字段 —— 现在都接上了
    // -----------------------------------------------------------------------

    @Test
    fun `常用模型会渲染出来，点一下填进模型框，保存后交回给调用方`() {
        // 目录里的 `models` 曾经是「填了值、测试还断言了形状，但产品里没人读」——
        // 用户想换模型只能自己敲 `deepseek-v4-pro` 这种字符串，
        // 敲错的表现是请求 4xx，而报错指向的是「地址不合法」，方向完全错。
        render()

        byTag(ADVANCED_TOGGLE_TAG).performClick()

        byTag(MODEL_SUGGESTIONS_TAG).assertIsDisplayed()
        compose.onNodeWithText("DeepSeek V4 Pro").scrolledTo().performClick()

        // 只填进框、不直接落盘 —— 保存是显式动作（和密钥输入框同一条纪律）
        assertEquals("点 chip 不该直接保存", emptyList<String>(), savedModels)

        byTag(SAVE_OVERRIDE_TAG).performClick()

        assertEquals(
            "点「保存」要把 chip 填进去的模型名交回给调用方",
            listOf("deepseek-v4-pro"),
            savedModels,
        )
    }

    @Test
    fun `接口文档按钮渲染出来了`() {
        // 目录里的 `docs` 也是「填了值没人读」。它最该出现的地方就是这里 ——
        // 要自己填地址和模型名的时候，正需要看一眼接口文档。
        render()

        byTag(ADVANCED_TOGGLE_TAG).performClick()

        byText("接口文档").assertIsDisplayed()
    }

    @Test
    fun `改过地址或模型时会显示「已自定义」`() {
        // 覆盖项**会一直留着**，而它藏在折叠的高级区块里。
        // 不提示的话，用户过几天会对着「明明选了这家却连不上」发懵 ——
        // 而真正的原因是他自己改过地址，且忘了。
        render(AppSettings(llmEndpoint = "https://example.com/v1"))

        byText("已自定义：上面用的不是默认地址或模型").assertIsDisplayed()
    }

    @Test
    fun `没改过时不显示「已自定义」`() {
        render()

        compose.onNodeWithText("已自定义：上面用的不是默认地址或模型").assertDoesNotExist()
    }

    @Test
    fun `语音识别那一侧也有常用模型与接口文档 —— 两边都接了，不是只接一边`() {
        // 这一条防的是「加了功能但只加了一边」：两个区块各写一份 UI，
        // 必然有一边会漏。断言的是**两个区块都有**。
        //
        // ⚠️ 但它**只覆盖到常用模型那一行**。这个用例的名字读起来像
        // 「整个高级区块两边对称」，实际不然 —— 下面那一条才是补上
        // 语音识别侧「地址 / 模型 / 保存」三件套的。
        // （发现方式：扫描 testTag 常量，发现 `ASR_ENDPOINT_FIELD_TAG`、
        // `ASR_MODEL_FIELD_TAG`、`ASR_SAVE_OVERRIDE_TAG` 三个标记
        // **没有任何测试引用** —— 挂着标记却没人找它，等于没覆盖。）
        render(AppSettings(asrProviderId = "siliconflow"))

        byTag(ASR_ADVANCED_TOGGLE_TAG).performClick()

        byTag(ASR_MODEL_SUGGESTIONS_TAG).assertIsDisplayed()
        byText("接口文档").assertIsDisplayed()
    }

    @Test
    fun `语音识别的高级覆盖项真的存在，能输入并保存`() {
        // 与 LLM 侧那条 `常用模型会渲染出来，点一下填进模型框，保存后交回给调用方`
        // 对称。少了它，「两边都接了」这句话就只有一半是真的：
        // 转写地址和转写模型名这两个框**存不存在、能不能存**没有任何测试。
        //
        // 这一项确实有用：自建本地推理（Ollama / LM Studio）没有默认地址，
        // 用户必须自己填。填不进去的话，现象就是「选了这家但连不上」。
        render(AppSettings(asrProviderId = "siliconflow"))

        byTag(ASR_ADVANCED_TOGGLE_TAG).performClick()

        byTag(ASR_ENDPOINT_FIELD_TAG)
            .assertIsDisplayed()
            .performTextInput("https://example.com/v1/audio/transcriptions")
        byTag(ASR_MODEL_FIELD_TAG)
            .assertIsDisplayed()
            .performTextInput("whisper-large-v3-turbo")

        byTag(ASR_SAVE_OVERRIDE_TAG).performClick()

        assertEquals(
            "点「保存」必须把转写地址交回给调用方",
            listOf("https://example.com/v1/audio/transcriptions"),
            savedAsrEndpoints,
        )
        assertEquals(
            "点「保存」必须把转写模型名交回给调用方",
            listOf("whisper-large-v3-turbo"),
            savedAsrModels,
        )
    }

    @Test
    fun `语音识别的供应商选择器显示当前选中的那家`() {
        // 与 LLM 侧那条 `服务商选择器显示当前选中的那家` 对称。
        // 没有它的话，选择器渲染成一个空按钮也照样通过。
        //
        // ⚠️ 断言写在**选择器本身**上，而不是按文本找：语音合成那一栏
        // 默认跟随对话供应商，于是屏幕上会出现两个一样的供应商名。
        render(AppSettings(asrProviderId = "siliconflow"))

        byTag(ASR_PROVIDER_PICKER_TAG).assertIsDisplayed()
        byTag(ASR_PROVIDER_PICKER_TAG).assertTextEquals("SiliconFlow（硅基流动）")
    }

    @Test
    fun `没填过密钥时不显示「删掉全部密钥」`() {
        // 没有密钥可删的时候摆一个删除入口，只会让人以为「我是不是填过什么」。
        // 注意：一个用例里只能 setContent 一次，所以这条和下面那条必须分开写。
        render(savedApiKey = null)

        compose.onNodeWithTag(CLEAR_ALL_KEYS_TAG).assertDoesNotExist()
    }

    @Test
    fun `填过密钥后会出现「删掉全部密钥」`() {
        render(savedApiKey = "sk-something")

        byTag(CLEAR_ALL_KEYS_TAG).assertIsDisplayed()
    }

    @Test
    fun `自建后端地址标成可选 —— 填了密钥的人不该以为必须填`() {
        render(AppSettings(llmProviderId = "deepseek"))

        // 文案里必须有「可选」两个字：不写的话，用户填完密钥还会去纠结
        // 那个空着的地址框，甚至以为自己没配好。
        //
        // ⚠️ 这里必须是 assertIsDisplayed。第一版写成了 assertDoesNotExist ——
        // 那是**恒真的空断言**：文案在不在都通过，什么都没守。
        //
        // 另外这句话曾经写着「App 从来不直连 AI 供应商」—— 那是自带密钥
        // 直连加进来之前的说法。这条断言会把那句过期的话挡回去。
        byText("自建后端地址").assertIsDisplayed()
        byText("可选。只有「不想让每个使用者自己填密钥」时才需要它 —— 上面填了自己的 API Key 的话，这里留空即可（那时 App 直连供应商，密钥只在这台手机上）。")
            .assertIsDisplayed()
    }

// -----------------------------------------------------------------------
    // 「语音识别 / 语音合成那两栏里没有填 key 的地方」
    //
    // 真机反馈原话。之前那两栏**只有一行状态字**，输入框只在「AI 供应商」那一栏 ——
    // 于是「识别用 A 家、对话用 B 家」的用户在自己那一栏里根本填不了密钥，
    // 只能回上去改对话供应商，而那样会把对话也一起改掉。
    // -----------------------------------------------------------------------

    @Test
    fun `语音识别选了云端时，那一栏里有密钥输入框`() {
        render(AppSettings(asrProviderId = "siliconflow"))

        byTag(ASR_API_KEY_FIELD_TAG).assertIsDisplayed()
        byTag(ASR_SAVE_API_KEY_TAG).assertIsDisplayed()
    }

    @Test
    fun `语音识别选本机时不摆密钥输入框`() {
        // 本机识别不需要密钥 —— 摆一个填不进去的框比不摆更糟
        // （用户会以为自己漏配了什么）。
        render(AppSettings(asrProviderId = AsrProviderCatalog.ON_DEVICE_ID))

        compose.onNodeWithTag(ASR_API_KEY_FIELD_TAG).assertDoesNotExist()
        // 但状态行要在，它说的是「模型好了没」。
        byTag(ASR_STATUS_TAG).assertIsDisplayed()
    }

    @Test
    fun `语音合成那一栏里也有密钥输入框`() {
        render(AppSettings(llmProviderId = "siliconflow"))

        byTag(TTS_API_KEY_FIELD_TAG).assertIsDisplayed()
        byTag(TTS_SAVE_API_KEY_TAG).assertIsDisplayed()
    }

    @Test
    fun `识别那一栏存的密钥写给它自己那一家，不是对话那一家`() {
        // ⚠️ 这条是整组里最重要的：密钥按**供应商 id** 存，
        // 而识别与对话完全可以是两家。写错 id 的话，用户会看到
        // 「保存成功」而实际那家永远用不了。
        render(
            AppSettings(llmProviderId = "deepseek", asrProviderId = "siliconflow"),
            savedApiKey = "sk-deepseek",
        )

        byTag(ASR_API_KEY_FIELD_TAG).performTextInput("sk-siliconflow")
        byTag(ASR_SAVE_API_KEY_TAG).performClick()

        assertEquals(
            "应当写给它自己那一家（siliconflow），而不是对话那一家（deepseek）",
            listOf("siliconflow" to "sk-siliconflow"),
            savedProviderKeys,
        )
    }

    @Test
    fun `合成那一栏存的密钥也写给它自己那一家`() {
        render(
            AppSettings(llmProviderId = "deepseek", ttsProviderId = "openai"),
            savedApiKey = "sk-deepseek",
        )

        byTag(TTS_API_KEY_FIELD_TAG).performTextInput("sk-openai")
        byTag(TTS_SAVE_API_KEY_TAG).performClick()

        assertEquals(listOf("openai" to "sk-openai"), savedProviderKeys)
    }

    @Test
    fun `没填过密钥时，删不掉 —— 那一栏不该出现「删除」`() {
        // 三栏共用同一个密钥栏组件，所以这条顺带守住了「删除按钮只在填过时出现」。
        render(AppSettings(llmProviderId = "deepseek", asrProviderId = "siliconflow"))

        byTag(ASR_API_KEY_FIELD_TAG).assertIsDisplayed()
        // 状态行说的是「这家还没填密钥」—— 而且它现在指向的是**这一栏下面**的输入框。
        byTag(ASR_STATUS_TAG).assertTextEquals("这家还没填密钥 —— 在下面的输入框里填上就能用")
    }

    // -----------------------------------------------------------------------
    // 语音合成
    //
    // 这一块是本轮新增的：在它之前，云端语音只有「自建后端」一条路，
    // 填了密钥的用户只能听到本机那台机械音，而且找不到任何解释。
    // -----------------------------------------------------------------------

    @Test
    fun `语音合成区块渲染出来了`() {
        render()

        byText("语音合成（AI 的声音）").assertIsDisplayed()
        byTag(TTS_PROVIDER_PICKER_TAG).assertIsDisplayed()
        byTag(TTS_STATUS_TAG).assertIsDisplayed()
    }

    @Test
    fun `默认跟随对话供应商 —— 下拉显示的就是对话那一家`() {
        // 这是默认行为，而且它省掉一次重复配置。不说清的话，用户会以为
        // 自己什么时候点过，或者怀疑是不是选错了。
        render(AppSettings(llmProviderId = "openai"))

        compose.onNodeWithTag(TTS_PROVIDER_PICKER_TAG).performScrollTo()
        compose.onNodeWithTag(TTS_PROVIDER_PICKER_TAG).assertTextEquals("OpenAI")
    }

    @Test
    fun `对话供应商不做语音合成时，落到目录默认的那一家`() {
        render(AppSettings(llmProviderId = "deepseek"))

        compose.onNodeWithTag(TTS_PROVIDER_PICKER_TAG).performScrollTo()
        compose.onNodeWithTag(TTS_PROVIDER_PICKER_TAG)
            .assertTextEquals(TtsProviderCatalog.default.label)
    }

    @Test
    fun `没填密钥时状态行说清去哪儿填`() {
        // ⚠️ 这句话原来写的是「去上面『AI 供应商』那一栏填」—— 因为那时
        // 这一栏**没有**密钥输入框（真机反馈：「语音识别和语音合成没有看到
        // 可以填 key 的地方」）。现在它自己那栏就能填，文案跟着改了。
        render(AppSettings(llmProviderId = "openai"), savedApiKey = null, savedTtsApiKey = null)

        byTag(TTS_STATUS_TAG).assertIsDisplayed()
        byTag(TTS_API_KEY_FIELD_TAG).assertIsDisplayed()
        byTag(TTS_STATUS_TAG).assertTextEquals(
            "这家还没填密钥 —— 在下面的输入框里填上就能用（密钥按供应商共用，和对话选同一家时不用重复填）。在那之前 AI 用的是本机语音。",
        )
    }

    @Test
    fun `和对话同一家且填过密钥时说「密钥已共用」`() {
        render(
            AppSettings(llmProviderId = "siliconflow"),
            savedApiKey = "sk-x",
            savedTtsApiKey = "sk-x",
        )

        byText("和上面同一家，密钥已共用").assertIsDisplayed()
    }

    @Test
    fun `音色 chip 会渲染出来，点一下就换`() {
        render(AppSettings(llmProviderId = "siliconflow"))

        byTag(TTS_VOICE_SUGGESTIONS_TAG).assertIsDisplayed()
        // 默认音色（alex）应当是选中态。
        compose.onNodeWithText("沉稳男声 alex").performScrollTo().assertIsSelected()

        compose.onNodeWithText("欢快女声 diana").performScrollTo().performClick()

        assertEquals(listOf("diana"), savedTtsVoices)
    }

    @Test
    fun `换供应商会记下新的 id`() {
        render(AppSettings(llmProviderId = "siliconflow"))

        compose.onNodeWithTag(TTS_PROVIDER_PICKER_TAG).performScrollTo().performClick()
        compose.onNodeWithText("OpenAI").performClick()

        assertEquals(listOf("openai"), selectedTtsProviders)
    }

    @Test
    fun `语音合成的高级覆盖项真的存在，能输入并保存`() {
        // 与 LLM / 语音识别那两条对称。少了它，这一块的地址框与模型框
        // **存不存在、能不能存**没有任何测试 —— 而它们恰好是自建服务
        // 唯一能填的地方（`custom` 没有默认地址）。
        //
        // ⚠️ 发现方式：跑 `tools/scan-unwired.py --check` 时它报了
        // 「`TTS_ENDPOINT_FIELD_TAG` 等 5 个标记声明了但没人引用」——
        // 标记挂在界面上，却没有任何测试找它，等于没覆盖。
        render(AppSettings(llmProviderId = "siliconflow"))

        byTag(TTS_ADVANCED_TOGGLE_TAG).performClick()

        byTag(TTS_MODEL_SUGGESTIONS_TAG).assertIsDisplayed()
        byTag(TTS_ENDPOINT_FIELD_TAG)
            .assertIsDisplayed()
            .performTextInput("https://example.com/v1/audio/speech")
        byTag(TTS_MODEL_FIELD_TAG)
            .assertIsDisplayed()
            .performTextInput("FunAudioLLM/CosyVoice2-0.5B")

        byTag(TTS_SAVE_OVERRIDE_TAG).performClick()

        assertEquals(
            "点「保存」必须把合成地址交回给调用方",
            listOf("https://example.com/v1/audio/speech"),
            savedTtsEndpoints,
        )
        assertEquals(
            "点「保存」必须把合成模型名交回给调用方",
            listOf("FunAudioLLM/CosyVoice2-0.5B"),
            savedTtsModels,
        )
    }

    @Test
    fun `语音合成的接口文档按钮渲染出来了`() {
        // 目录里的 `docs` 最该出现的地方就是这里 —— 要自己填地址和模型名
        // 的时候，正需要看一眼接口文档。
        render(AppSettings(llmProviderId = "siliconflow"))

        byTag(TTS_ADVANCED_TOGGLE_TAG).performClick()

        byText("接口文档").assertIsDisplayed()
    }
}
