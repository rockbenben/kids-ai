package io.github.rockbenben.kidsai.tts

import io.github.rockbenben.kidsai.ai.provider.TtsProviderCatalog
import io.github.rockbenben.kidsai.data.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语音合成选择：默认值、音色解析、配置校验。
 *
 * 这里最要紧的一条是**默认跟随对话供应商** —— 它决定了绝大多数用户
 * 能不能在「什么都不用重填」的情况下听到云端的声音。
 */
class TtsProviderSelectionTest {

    // -----------------------------------------------------------------------
    // 默认跟随对话供应商
    // -----------------------------------------------------------------------

    @Test
    fun `默认跟随对话供应商 —— 选了同一家时密钥不用重填`() {
        val settings = AppSettings(llmProviderId = "siliconflow")

        val selection = settings.toTtsProviderSelection()

        assertEquals("siliconflow", selection.providerId)
        assertEquals(
            "同一家时 spec.id 必须等于对话供应商 id，否则密钥查不到",
            "siliconflow",
            selection.spec.id,
        )
    }

    @Test
    fun `对话供应商不做语音合成时落到目录默认值`() {
        // DeepSeek 只做对话。不归一化的话会构造出 providerId = "deepseek"
        // 而 spec.id = "siliconflow" 的自相矛盾状态。
        val settings = AppSettings(llmProviderId = "deepseek")

        val selection = settings.toTtsProviderSelection()

        assertEquals(TtsProviderCatalog.default.id, selection.providerId)
        assertEquals(selection.providerId, selection.spec.id)
    }

    @Test
    fun `显式选过语音合成供应商时以它为准`() {
        val settings = AppSettings(
            llmProviderId = "deepseek",
            ttsProviderId = "openai",
        )

        assertEquals("openai", settings.toTtsProviderSelection().providerId)
    }

    @Test
    fun `音色取自设置里的 voiceId`() {
        // voiceId 是这个 App 本来就有的「音色」设置，一路流到 TtsConfig.voiceId。
        // 之前的问题只是没有任何界面能改它。
        val settings = AppSettings(
            llmProviderId = "openai",
            voiceId = "coral",
        )

        assertEquals("coral", settings.toTtsProviderSelection().voice)
    }

    @Test
    fun `没设过音色时用目录里的默认音色`() {
        val settings = AppSettings(llmProviderId = "openai", voiceId = null)

        assertEquals(TtsProviderCatalog.byId("openai").defaultVoice, settings.toTtsProviderSelection().voice)
    }

    @Test
    fun `音色存的是裸名字 —— 前缀留给 Provider 按当前模型补`() {
        // 这里刻意**不**在 selection 里补前缀：补了的话，用户一换模型，
        // 设置里存的值就带着一个过期的模型名，而设置页里
        // 「哪个音色被选中」也会跟着模型一起跳走。
        val settings = AppSettings(llmProviderId = "siliconflow", voiceId = "alex")

        assertEquals("alex", settings.toTtsProviderSelection().voice)
    }

    @Test
    fun `用户填了完整形式（带前缀）时原样透传 —— 那是他自己的输入`() {
        val settings = AppSettings(
            llmProviderId = "siliconflow",
            voiceId = "FunAudioLLM/CosyVoice2-0.5B:alex",
        )

        assertEquals("FunAudioLLM/CosyVoice2-0.5B:alex", settings.toTtsProviderSelection().voice)
    }

    // -----------------------------------------------------------------------
    // 覆盖项
    // -----------------------------------------------------------------------

    @Test
    fun `空白覆盖项当作没覆盖 —— 而不是「用空白地址」`() {
        // 后者会让 usable 为 false，而用户看到的现象是
        // 「我明明选了供应商却不可用」。
        val selection = TtsProviderSelection(
            providerId = "openai",
            endpointOverride = "   ",
            modelOverride = "",
        )

        assertEquals(TtsProviderCatalog.byId("openai").endpoint, selection.endpoint)
        assertEquals("gpt-4o-mini-tts", selection.model)
        assertFalse("空白覆盖项不算自定义", selection.customized)
    }

    @Test
    fun `覆盖项非空时以它为准，并标记为已自定义`() {
        val selection = TtsProviderSelection(
            providerId = "openai",
            endpointOverride = "https://example.test/v1/audio/speech",
            modelOverride = "tts-1",
        )

        assertEquals("https://example.test/v1/audio/speech", selection.endpoint)
        assertEquals("tts-1", selection.model)
        assertTrue(selection.customized)
    }

    // -----------------------------------------------------------------------
    // 运行期配置
    // -----------------------------------------------------------------------

    @Test
    fun `运行期配置带上采样率信息 —— 否则收到的音频会按错的采样率解释`() {
        val openai = TtsProviderSelection(providerId = "openai").runtimeConfig("k")
        assertFalse(openai.supportsSampleRate)
        assertEquals(24_000, openai.pcmSampleRateHz)

        val siliconflow = TtsProviderSelection(providerId = "siliconflow").runtimeConfig("k")
        assertTrue(siliconflow.supportsSampleRate)
        assertEquals(16_000, siliconflow.pcmSampleRateHz)
    }

    @Test
    fun `密钥首尾空格会被去掉 —— 那个空格会让服务端 401`() {
        val config = TtsProviderSelection(providerId = "openai").runtimeConfig("  sk-test  ")
        assertEquals("sk-test", config.apiKey)
    }

    @Test
    fun `usable 要求地址、模型、密钥都齐`() {
        assertTrue(TtsProviderSelection(providerId = "openai").usable("k"))
        assertFalse(TtsProviderSelection(providerId = "openai").usable(null))
        assertFalse(TtsProviderSelection(providerId = "openai").usable(""))
        // 自建那一条不需要密钥。
        val custom = TtsProviderSelection(
            providerId = "custom",
            endpointOverride = "http://192.168.1.10:8080/v1/audio/speech",
        )
        assertTrue(custom.usable(null))
    }

    // -----------------------------------------------------------------------
    // problem()：设置页与运行期共用同一份判断
    // -----------------------------------------------------------------------

    @Test
    fun `没填地址时报的是「缺地址」`() {
        val problem = TtsProviderSelection(providerId = "custom").problem(apiKey = null)

        assertNotNull("自建那一条没有默认地址，必须报出来", problem)
        assertTrue("提示里应当说清是「缺接口地址」，实际是：$problem", problem!!.contains("接口地址"))
    }

    @Test
    fun `地址不是 http(s) 时报出来`() {
        val problem = TtsProviderSelection(
            providerId = "custom",
            endpointOverride = "192.168.1.10:8080",
        ).problem(null)

        assertTrue("实际是：$problem", problem!!.contains("https://"))
    }

    @Test
    fun `云端用 http 会被拦下 —— 密钥会明文传输`() {
        val problem = TtsProviderSelection(
            providerId = "custom",
            endpointOverride = "http://api.example.com/v1/audio/speech",
        ).problem(null)

        assertTrue("实际是：$problem", problem!!.contains("明文"))
    }

    @Test
    fun `本地地址允许 http`() {
        val selection = TtsProviderSelection(
            providerId = "custom",
            endpointOverride = "http://192.168.1.10:8080/v1/audio/speech",
        )

        assertNull(selection.problem(null))
    }

    @Test
    fun `要密钥的那家没填密钥时报出来，并给出申请入口`() {
        val problem = TtsProviderSelection(providerId = "openai").problem(null)

        assertNotNull(problem)
        assertTrue("实际是：$problem", problem!!.contains("API Key"))
        assertTrue(
            "提示里要给出去哪儿申请，实际是：$problem",
            problem.contains("platform.openai.com"),
        )
    }

    @Test
    fun `密钥里有非 ASCII 字符时报出来 —— 否则 OkHttp 会直接拒绝请求头`() {
        // 报错信息会指向「地址不合法」，方向完全错。
        val problem = TtsProviderSelection(providerId = "openai").problem("密钥")

        assertNotNull(problem)
        assertFalse(
            "不该报成地址问题，实际是：$problem",
            problem!!.contains("接口地址"),
        )
    }

    @Test
    fun `空白的模型覆盖项不会让模型变成空串`() {
        // 空白覆盖会被当作「没覆盖」而退回目录默认值。
        // 不这样处理的话，用户点一次「保存」清空输入框就会让这一路不可用，
        // 而他只会看到「还没有填语音合成模型名」—— 但他明明没有清过。
        val selection = TtsProviderSelection(providerId = "openai", modelOverride = "  ")

        assertEquals("gpt-4o-mini-tts", selection.model)
        assertNull(selection.problem("k"))
    }
}
