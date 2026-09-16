package io.github.rockbenben.kidsai.ai.provider

/**
 * 一个语音合成供应商。
 *
 * 结构 [LlmProviderSpec] / [AsrProviderSpec] 同源：只描述事实
 * （endpoint、默认模型、默认音色、去哪儿拿密钥），不掺传输细节。
 *
 * ## 每个字段都必须有消费者
 *
 * 加字段时请一并加**读它的地方和测试**：这个项目最反复出现的 bug 就是
 * 「字段声明了、赋值了、测试还断言了它的形状，唯独产品里没人用」——
 * 编译器不报警、运行时不报错，只是安静地什么都不做。
 */
data class TtsProviderSpec(
    val id: String,
    val label: String,
    /** 默认 endpoint。为 null 表示必须由用户自己填（自建 / 本地）。 */
    val endpoint: String?,
    val defaultModel: String,
    /** 常用模型。**只是便利，不是白名单** —— 用户永远可以自己填模型名。 */
    val models: List<ProviderOption> = emptyList(),
    /**
     * 默认音色。
     *
     * ⚠️ 填的是**裸名字**（`alex`），不是带模型前缀的完整形式
     * （`FunAudioLLM/CosyVoice2-0.5B:alex`）。前缀由 [voiceFor] 在请求时
     * 按当前模型补上 —— 这样用户换模型时不会留下一个过期的前缀。
     */
    val defaultVoice: String = "",
    /** 常用音色。值同样是**裸名字**。 */
    val voices: List<ProviderOption> = emptyList(),
    /** 去哪儿申请密钥。 */
    val apiKeyUrl: String = "",
    /** 该服务商的接口文档。设置页的「接口文档」按钮用它。 */
    val docs: String = "",
    /** 不需要密钥（自建服务）。 */
    val apiKeyOptional: Boolean = false,

    /**
     * 请求体里能不能带 `sample_rate`（SiliconFlow 可以，OpenAI 没有这个参数）。
     *
     * ## 为什么这个字段值钱
     *
     * 本项目的播放链路固定 16kHz。能指定采样率的话，**云端直接给 16kHz**，
     * 客户端一个采样都不用动；不能指定的话，拿到的音频采样率跟播放链路对不上，
     * 必须重采样 —— 否则声音会变调（快放）。
     *
     * 消费者：`DirectOpenAiTtsProvider` 的请求体构造。
     */
    val supportsSampleRate: Boolean = false,

    /**
     * 收到的 PCM 是**多少 Hz**。
     *
     * 支持 [supportsSampleRate] 时，这个值就是我们请求的那个采样率
     * （请求什么就收到什么）；不支持时，它是厂商固定的输出采样率
     * （OpenAI 的 `pcm` 固定 24kHz）。
     *
     * 两种情况都用它当**重采样的源采样率**，所以这一条没有分支：
     * ```text
     * 收到的字节 ÷ pcmSampleRateHz → 重采样 → 播放链路的 16kHz
     * ```
     * 请求 16kHz 的那条路，这一步是恒等变换（`PcmResampler` 原样返回）。
     *
     * 消费者：`DirectOpenAiTtsProvider` 的重采样。
     */
    val pcmSampleRateHz: Int = DEFAULT_PCM_RATE_HZ,

    /**
     * 音色值要不要带**模型名前缀**（SiliconFlow 的形式是 `模型名:音色名`）。
     *
     * 消费者：[voiceFor]。带前缀的那家，用户换模型时音色前缀要跟着换 ——
     * 否则请求会 400，而表现是「云端合成失败 → 悄悄降级成本机机械音」，
     * 用户完全看不出原因。
     */
    val voicePrefixedByModel: Boolean = false,
) {

    /**
     * 算出**这次请求实际要发的音色值**。
     *
     * @param model 当前实际使用的模型名（可能被用户覆盖过）
     * @param voice 用户填的音色，**裸名字**。空白表示用 [defaultVoice]。
     * @return 要发出去的音色；这家不需要音色时返回 null（请求体里就不带这个字段）。
     *
     * ## 三条规则
     *
     * ```text
     * 1. 用户没填        → 用 defaultVoice
     * 2. 不带模型前缀的  → 原样发（OpenAI 的 coral / alloy 就是这种）
     * 3. 带模型前缀的    → 补上当前模型的前缀，只保留音色名
     * ```
     *
     * 第 3 条有一个例外：**用户自己克隆的音色**是 `speech:...` 这种 URI，
     * 它不带模型前缀，加前缀反而会错。
     *
     * ## 为什么音色只存裸名字
     *
     * 存完整形式（`模型名:音色名`）的话，用户一换模型，存下来的前缀就过期了 ——
     * 而表现是请求 400 → 悄悄降级成本机机械音，用户完全看不出原因。
     * 裸名字还顺带解决了另一件事：设置页里「哪个音色被选中了」不受换模型影响。
     */
    fun voiceFor(model: String, voice: String): String? {
        val requested = voice.trim().ifEmpty { defaultVoice.trim() }
        if (requested.isEmpty()) return null

        if (!voicePrefixedByModel) return requested
        if (requested.startsWith(CUSTOM_VOICE_PREFIX)) return requested

        // 没有冒号时 substringAfterLast 返回整串，所以 `alex` 也能正确变成 `模型:alex`。
        val name = requested.substringAfterLast(':').trim()
        return if (name.isEmpty()) requested else "$model:$name"
    }

    companion object {
        /** OpenAI 的 `pcm` 输出采样率（官方文档：24kHz，16-bit 小端）。 */
        const val DEFAULT_PCM_RATE_HZ = 24_000

        /** 用户自己克隆的音色长这样（SiliconFlow 的 `speech:名称:...:...`）。 */
        const val CUSTOM_VOICE_PREFIX = "speech:"
    }
}

/**
 * 客户端自带的语音合成供应商目录。
 *
 * ## 为什么现在才有
 *
 * 在它之前，云端语音**只有「自建 Backend」这一条路**（`RemoteTtsProvider`）：
 * 用户填了自己的 API Key，对话走云端、语音识别走云端，
 * 唯独**说话还是本机那台机械音** —— 而且没有任何地方解释为什么。
 *
 * 这一份目录补的就是那条缺掉的路：用**用户自己的密钥**直连厂商的
 * `POST /v1/audio/speech`（OpenAI 兼容，两家协议一致）。
 *
 * ## 与「密钥不进客户端」的关系
 *
 * 方案 §45 的红线是**密钥不能被打进 APK 里发出去**（APK 可以被反编译）。
 * 使用者自己填、存在本机，红线是守住的 —— 而且密钥只影响他自己。
 * 这里的 endpoint 是厂商的公开地址，不是密钥。
 *
 * ## 为什么 id 与 [LlmProviderCatalog] / [AsrProviderCatalog] 刻意重合
 *
 * 密钥按**供应商 id** 存在 [io.github.rockbenben.kidsai.data.settings.ApiKeyStore] 里。
 * SiliconFlow 与 OpenAI 同时提供对话、转写和语音合成，所以同一家只要填一次。
 * 重合的 id 是有意的，不是巧合。改这里时要一起改那边。
 *
 * ## 为什么没有 Groq
 *
 * Groq 确实有 `/openai/v1/audio/speech`，而且有免费额度 —— 但它的两个模型
 * （`canopylabs/orpheus-v1-english` / `-arabic-saudi`）**只支持英语和阿拉伯语**
 * （2026-09 核实的官方文档）。这个 App 面向说中文的孩子，
 * 放进去只会让用户选完发现「AI 说不了中文」。
 *
 * ## 免费吗
 *
 * 诚实地说：**这两家都不是免费接口**，按合成文本的字节数计费。
 * 但它们都比本机 TTS 快得多，而这正是用户要的。
 * 真正免费的语音方案目前只有「本机系统 TTS」（`TtsEngineMode.LOCAL_ONLY`），
 * 代价是机械音 —— 这一点在设置页里写清楚了。
 */
object TtsProviderCatalog {

    val all: List<TtsProviderSpec> = listOf(
        /**
         * SiliconFlow（硅基流动）。
         *
         * 排第一是因为它对这个 App 最合适：中文音色自然、
         * **支持 `sample_rate: 16000`**（正好是本项目的播放采样率，不用重采样）、
         * 而且和对话/转写是同一家 —— 一个密钥三处共用。
         */
        TtsProviderSpec(
            id = "siliconflow",
            label = "SiliconFlow（硅基流动）",
            endpoint = "https://api.siliconflow.cn/v1/audio/speech",
            defaultModel = "FunAudioLLM/CosyVoice2-0.5B",
            models = listOf(
                ProviderOption("CosyVoice2 0.5B（中文自然）", "FunAudioLLM/CosyVoice2-0.5B"),
                ProviderOption("MOSS-TTSD v0.5（对话感）", "fnlp/MOSS-TTSD-v0.5"),
            ),
            defaultVoice = "alex",
            // 官方文档里的 8 个系统预置音色。值是**裸名字** ——
            // 带模型前缀的完整形式由 voiceFor 在请求时补上，
            // 所以两个模型（CosyVoice2 / MOSS-TTSD）可以共用同一份音色名。
            voices = listOf(
                ProviderOption("沉稳男声 alex", "alex"),
                ProviderOption("低沉男声 benjamin", "benjamin"),
                ProviderOption("磁性男声 charles", "charles"),
                ProviderOption("欢快男声 david", "david"),
                ProviderOption("沉稳女声 anna", "anna"),
                ProviderOption("激情女声 bella", "bella"),
                ProviderOption("温柔女声 claire", "claire"),
                ProviderOption("欢快女声 diana", "diana"),
            ),
            apiKeyUrl = "https://cloud.siliconflow.cn/me/account/ak",
            // 上游文档站结构换过一次，旧的音频那一支没有留重定向、直接 404
            // （见 AsrProviderCatalog 里同一条备注）。这里用规范地址。
            docs = "https://docs.siliconflow.cn/docs/api/audio-speech-post",
            supportsSampleRate = true,
            pcmSampleRateHz = 16_000,
            voicePrefixedByModel = true,
        ),
        TtsProviderSpec(
            id = "openai",
            label = "OpenAI",
            endpoint = "https://api.openai.com/v1/audio/speech",
            defaultModel = "gpt-4o-mini-tts",
            models = listOf(
                ProviderOption("GPT-4o mini TTS（最新）", "gpt-4o-mini-tts"),
                ProviderOption("TTS-1（低延迟）", "tts-1"),
                ProviderOption("TTS-1 HD（高音质）", "tts-1-hd"),
            ),
            // 官方推荐 marin / cedar。这两个是 13 个音色里最新的。
            defaultVoice = "marin",
            voices = listOf(
                ProviderOption("marin（官方推荐）", "marin"),
                ProviderOption("cedar（官方推荐）", "cedar"),
                ProviderOption("coral", "coral"),
                ProviderOption("alloy", "alloy"),
                ProviderOption("nova", "nova"),
                ProviderOption("shimmer", "shimmer"),
                ProviderOption("sage", "sage"),
                ProviderOption("echo", "echo"),
                ProviderOption("fable", "fable"),
                ProviderOption("onyx", "onyx"),
                ProviderOption("ash", "ash"),
                ProviderOption("ballad", "ballad"),
                ProviderOption("verse", "verse"),
            ),
            apiKeyUrl = "https://platform.openai.com/api-keys",
            docs = "https://platform.openai.com/docs/guides/text-to-speech",
            // ⚠️ OpenAI **没有** sample_rate 参数，pcm 固定 24kHz
            //    （官方文档：raw samples in 24kHz, 16-bit signed, low-endian）。
            //    所以这一条要靠重采样接到 16kHz 的播放链路上。
            supportsSampleRate = false,
            pcmSampleRateHz = 24_000,
        ),
        /**
         * 自建 / 本地语音合成（GPT-SoVITS、fish-speech、CosyVoice 自建服务等）。
         *
         * 不需要密钥，而且**文本不出局域网** —— 对儿童产品来说这是隐私上
         * 最干净的选项。代价是要自己把服务跑起来。
         *
         * ⚠️ 这一条**默认假定你的服务遵守 OpenAI 的约定**（`sample_rate` 生效、
         * `response_format: pcm` 是裸 PCM）。如果你的服务忽略 `sample_rate`
         * 并返回别的采样率，声音会变调 —— 那种情况下把模型名改成你的服务
         * 实际提供的、并对照它的文档确认采样率。
         */
        TtsProviderSpec(
            id = "custom",
            label = "自建 / 本地（GPT-SoVITS、fish-speech…）",
            endpoint = null,
            defaultModel = "tts-1",
            defaultVoice = "",
            apiKeyUrl = "",
            // 协议契约就是 OpenAI 的 createSpeech —— 自己实现兼容服务的人需要它。
            docs = "https://platform.openai.com/docs/api-reference/audio/createSpeech",
            apiKeyOptional = true,
            supportsSampleRate = true,
            pcmSampleRateHz = 16_000,
        ),
    )

    /** 默认选中的供应商。没配过任何东西时用它。 */
    val default: TtsProviderSpec get() = byId(DEFAULT_ID)

    fun byId(id: String?): TtsProviderSpec =
        all.firstOrNull { it.id == resolveId(id) } ?: all.first { it.id == DEFAULT_ID }

    /**
     * 把任意 id 归一到**本目录里真实存在的** id。
     *
     * 存在的理由：默认值是「跟随对话供应商」（见 `AppSettings.ttsProviderId`），
     * 而对话供应商可能根本不做语音合成（DeepSeek、Kimi…）。
     * 那种情况下要落到本目录的默认值，而不是构造出一个
     * `providerId = "deepseek"` 而 `spec.id == "siliconflow"` 的自相矛盾状态 ——
     * 后者会让设置页的下拉显示和实际用的东西对不上。
     */
    fun resolveId(id: String?): String =
        all.firstOrNull { it.id == id }?.id ?: DEFAULT_ID

    private const val DEFAULT_ID = "siliconflow"
}
