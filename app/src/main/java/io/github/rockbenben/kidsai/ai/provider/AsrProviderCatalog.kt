package io.github.rockbenben.kidsai.ai.provider

/**
 * 一个可选的语音识别服务商。
 *
 * 结构 [LlmProviderSpec] 同源：只描述事实（endpoint、默认模型、去哪儿拿密钥）。
 *
 * ## 每个字段都必须有消费者
 *
 * 这里曾经有一个 `requiresEndpoint`，值与 `endpoint == null` **完全等价** ——
 * 同一件事的两份表述，而且没人读它（校验走的是 `endpoint.isBlank()`）。
 * 已删掉。
 *
 * 加字段时请一并加**读它的地方和测试**：这个项目最反复出现的 bug 就是
 * 「字段声明了、赋值了、测试还断言了它的形状，唯独产品里没人用」——
 * 编译器不报警、运行时不报错，只是安静地什么都不做。
 */
data class AsrProviderSpec(
    val id: String,
    val label: String,
    /** 默认 endpoint。为 null 表示没有默认值，必须由用户自己填。 */
    val endpoint: String?,
    val defaultModel: String,
    /** 常用模型。**只是便利，不是白名单** —— 用户永远可以自己填模型名。 */
    val models: List<ProviderOption> = emptyList(),
    /** 去哪儿申请密钥。给用户一个能直接点开的入口。 */
    val apiKeyUrl: String = "",
    /** 该服务商的接口文档。设置页的「接口文档」按钮用它。 */
    val docs: String = "",
    /** 不需要密钥（本机识别、自建服务）。 */
    val apiKeyOptional: Boolean = false,

    /**
     * 请求里能不能带 `language`（ISO-639-1）。
     *
     * ## 为什么要按供应商分
     *
     * 2026-09-18 核对官方文档时发现的差异：
     * ```text
     * OpenAI  whisper-1 / gpt-4o-transcribe   文档里有 language
     * Groq    whisper-large-v3(-turbo)        文档里有（Optional，能改善准确率与延迟）
     * SiliconFlow  SenseVoiceSmall / TeleSpeechASR
     *                                         **只文档化了 file 与 model**
     * ```
     * 给一个没声明这个参数的接口发它，最坏情况是 400 —— 而表现是
     * **每一次识别都失败**（`DirectOpenAiAsrProvider` 失败时返回 null），
     * 用户看到的是「孩子说了话，一个字都没识别出来」，与「麦克风坏了」
     * 「模型名不对」长得一模一样。
     *
     * 所以规则是：**只发文档里写了的字段**。没写就不发 ——
     * 少一个参数顶多准确率差一点，发错字段是整条路不通。
     *
     * 消费者：`DirectOpenAiAsrProvider.buildMultipart`。
     */
    val supportsLanguageParam: Boolean = true,
)

/**
 * 客户端自带的语音识别供应商目录。
 *
 * ## 为什么 id 与 [LlmProviderCatalog] 刻意重合
 *
 * 密钥按**供应商 id** 存在 [io.github.rockbenben.kidsai.data.settings.ApiKeyStore] 里。
 * 如果用户 LLM 和 ASR 选的是同一家（OpenAI / SiliconFlow / Groq 都同时提供
 * 对话与转写），那**一个密钥就够了** —— 不需要重复粘贴。
 *
 * 所以重合的 id 是有意的，不是巧合。改这里时要一起改那边的 id。
 *
 * ## 它们都是 OpenAI 兼容的转写接口
 *
 * 都提供 `POST {base}/audio/transcriptions`（multipart 上传音频文件），
 * 所以一种实现覆盖全部。
 */
object AsrProviderCatalog {

    /** 本机识别的 id。它与任何云端供应商都不重合 —— 它不走网络。 */
    const val ON_DEVICE_ID = "device"

    val all: List<AsrProviderSpec> = listOf(
        /**
         * 端侧识别（Vosk，完全离线）。**默认选项**。
         *
         * 为什么排在最前面：免费、离线、**音频完全不出设备**。
         * 对儿童产品来说最后一条最重要 —— 方案 §55 / §56 通篇在讲
         * 「不长期保存儿童音频」，而「根本不上传」比「上传后不保存」强得多。
         *
         * 代价是识别质量不如云端（尤其孩子音调高、吐字不清），
         * 所以云端那几条仍然保留，随时可以切过去。
         */
        AsrProviderSpec(
            id = ON_DEVICE_ID,
            label = "本机识别（离线，免费）",
            // 不走网络，所以没有 endpoint / model —— 用的是打进包里的那个模型。
            endpoint = null,
            defaultModel = "vosk-model-small-cn-0.22",
            apiKeyUrl = "",
            docs = "https://alphacephei.com/vosk/models",
            apiKeyOptional = true,
        ),
        AsrProviderSpec(
            id = "siliconflow",
            label = "SiliconFlow（硅基流动）",
            endpoint = "https://api.siliconflow.cn/v1/audio/transcriptions",
            defaultModel = "FunAudioLLM/SenseVoiceSmall",
            // ⚠️ 模型名**必须**是这家真的提供的。这里原来列着 `whisper-large-v3` ——
            // 而 SiliconFlow 的转写只提供 SenseVoiceSmall 与 TeleSpeechASR
            // （2026-09-18 核对官方文档）。选到那个名字的用户只会看到
            // 「一次都没识别出内容」，而看不出原因是模型名不存在。
            models = listOf(
                ProviderOption("SenseVoice Small（快，中文好）", "FunAudioLLM/SenseVoiceSmall"),
                ProviderOption("TeleSpeechASR（电信）", "TeleAI/TeleSpeechASR"),
            ),
            apiKeyUrl = "https://cloud.siliconflow.cn/me/account/ak",
            // 这家**没有**文档化 language 参数（只有 file 与 model）—— 见字段说明。
            supportsLanguageParam = false,
            // ⚠️ 这个地址换过一次（2026-09-18 实测）。
            //
            // 上游把文档站结构从 `/cn/api-reference/<组>/<名>` 换成了
            // `/cn/docs/api/<名>-post`，而**旧的音频那一支没有留重定向**：
            //
            //   旧 /cn/api-reference/audio/create-audio-transcriptions  404
            //   新 /cn/docs/api/audio-transcriptions-post               200
            //
            // （对话那一支旧地址会 302 跳到新结构，所以只有这一条真的坏掉 ——
            //  也就是说「文档链接」这类东西会**静默失效**，而没有任何测试会红。
            //  定期体检：`bash tools/check-doc-links.sh`。）
            docs = "https://docs.siliconflow.cn/cn/docs/api/audio-transcriptions-post",
        ),
        AsrProviderSpec(
            id = "groq",
            label = "Groq（快，有免费额度）",
            endpoint = "https://api.groq.com/openai/v1/audio/transcriptions",
            defaultModel = "whisper-large-v3-turbo",
            models = listOf(
                ProviderOption("Whisper Large v3 Turbo", "whisper-large-v3-turbo"),
                ProviderOption("Whisper Large v3", "whisper-large-v3"),
            ),
            apiKeyUrl = "https://console.groq.com/keys",
            // Groq 文档里 language 是「Optional，ISO-639-1」✓
            supportsLanguageParam = true,
            docs = "https://console.groq.com/docs/speech-to-text",
        ),
        AsrProviderSpec(
            id = "openai",
            label = "OpenAI Whisper",
            endpoint = "https://api.openai.com/v1/audio/transcriptions",
            defaultModel = "whisper-1",
            models = listOf(
                ProviderOption("Whisper 1", "whisper-1"),
                ProviderOption("GPT-4o Transcribe", "gpt-4o-transcribe"),
            ),
            apiKeyUrl = "https://platform.openai.com/api-keys",
            // OpenAI 的 Whisper 接口文档里有 language ✓
            supportsLanguageParam = true,
            docs = "https://platform.openai.com/docs/guides/speech-to-text",
        ),
        /**
         * 自建 / 本地 Whisper（faster-whisper-server、whisper.cpp server 等）。
         *
         * 不需要密钥，而且**音频不出局域网** —— 对儿童产品来说这是隐私上
         * 最干净的选项。代价是要自己把服务跑起来。
         */
        AsrProviderSpec(
            id = "custom",
            label = "自建 / 本地 Whisper",
            endpoint = null,
            defaultModel = "whisper-1",
            apiKeyUrl = "",
            docs = "https://github.com/fedirz/faster-whisper-server",
            apiKeyOptional = true,
        ),
    )

    val default: AsrProviderSpec get() = byId(DEFAULT_ID)

    fun byId(id: String?): AsrProviderSpec =
        all.firstOrNull { it.id == id } ?: all.first { it.id == DEFAULT_ID }

    private const val DEFAULT_ID = ON_DEVICE_ID
}
