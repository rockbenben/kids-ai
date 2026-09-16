package io.github.rockbenben.kidsai.realtime

import io.github.rockbenben.kidsai.ai.provider.ProviderOption

/**
 * 实时语音供应商目录。
 *
 * ## ⚠️ 这份目录里的每一条都**必须**有出处
 *
 * 这里的 URL、模型名、字段风格都会直接进请求。写错的表现是
 * 「连上了但一句话都不回」或者「握手 404」—— 没有任何有用的报错。
 * 所以每条都标了**核对日期与文档地址**，改之前先去把文档再看一遍。
 *
 * ## 与另外三份目录（对话 / 识别 / 合成）的关系
 *
 * 实时模式**取代**那三条路，而不是并列：一条 WebSocket 同时干识别、对话、合成。
 * 所以它有自己的目录，而不是往 `LlmProviderCatalog` 里塞。
 */
data class RealtimeProviderSpec(
    val id: String,
    val label: String,
    /**
     * 完整的 WebSocket 地址模板（含 `?model=`）。`null` 表示**必须由用户填**。
     *
     * 模板里的 `{model}` 会被替换成实际模型名。
     */
    val urlTemplate: String?,
    val defaultModel: String,
    /** 常用模型。**只是便利，不是白名单** —— 用户永远可以自己填。 */
    val models: List<ProviderOption> = emptyList(),
    /** 默认音色。空串表示「不发这个字段，用服务端的默认音色」。 */
    val defaultVoice: String = "",
    /** 常用音色。同上，只是便利。 */
    val voices: List<ProviderOption> = emptyList(),
    /** `session.update` 的字段风格。见 [RealtimeProtocol.Flavor]。 */
    val flavor: RealtimeProtocol.Flavor = RealtimeProtocol.Flavor.OPENAI,
    val apiKeyUrl: String = "",
    val docs: String = "",
) {
    /** 把模板拼成实际地址。 */
    fun urlFor(model: String): String? =
        urlTemplate?.replace("{model}", model)

    /** 需不需要用户自己填地址。 */
    val needsCustomUrl: Boolean get() = urlTemplate == null
}

object RealtimeProviderCatalog {

    /**
     * OpenAI Realtime。
     *
     * 核对日期 2026-09-18，出处：
     * `https://developers.openai.com/api/docs/guides/voice-websockets?api=realtime`
     * ```text
     * URL      wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1
     * 请求头    Authorization: Bearer <key>
     * 音色      文档示例用 marin
     * ```
     */
    val openAi = RealtimeProviderSpec(
        id = "openai",
        label = "OpenAI Realtime",
        urlTemplate = "wss://api.openai.com/v1/realtime?model={model}",
        defaultModel = "gpt-realtime-2.1",
        // 只列文档里出现过的那一个。**不要凭印象加模型名** ——
        // 选到一个不存在的模型，报错是握手失败，看不出是名字的问题。
        models = listOf(ProviderOption("GPT Realtime 2.1", "gpt-realtime-2.1")),
        defaultVoice = "marin",
        voices = listOf(ProviderOption("Marin", "marin")),
        flavor = RealtimeProtocol.Flavor.OPENAI,
        apiKeyUrl = "https://platform.openai.com/api-keys",
        docs = "https://platform.openai.com/docs/guides/realtime-conversations",
    )

    /**
     * 阿里云百炼 Qwen-Omni Realtime。
     *
     * 核对日期 2026-09-18，出处：`https://help.aliyun.com/zh/model-studio/realtime`
     * ```text
     * URL      wss://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=...
     * 请求头    Authorization: Bearer <DASHSCOPE_API_KEY>
     * 字段风格  与 OpenAI 不同（pcm / sample_rate，见 Flavor.DASHSCOPE）
     * ```
     *
     * ## ⚠️ 地址必须由用户填
     *
     * 它的主机名里带**业务空间 ID**（`{WorkspaceId}`），而那是每个账号一个的，
     * 没法写成常量。所以这里 `urlTemplate = null`，设置页会给出一个输入框。
     *
     * ## ⚠️ 这一条**没有在真机上验证过**
     *
     * 我没有百炼的账号。字段风格那一支是照着文档写的 ——
     * 用之前先看日志里有没有 `error` 事件。
     */
    val qwenOmni = RealtimeProviderSpec(
        // ⚠️ id 用 "qwen"（与对话/识别/合成目录里那家**同名**）——
        // 密钥是按 id 存在同一份加密存储里的，同名就意味着**填一次三处共用**。
        // 用 "qwen-omni" 的话，用户在对话那栏填过百炼的 key，
        // 到了实时这栏还要再填一遍 —— 而那是同一个 key。
        id = "qwen",
        label = "阿里云 Qwen-Omni 实时",
        urlTemplate = null,
        defaultModel = "qwen3.5-omni-plus-realtime",
        models = listOf(
            ProviderOption("Qwen3.5 Omni Plus 实时", "qwen3.5-omni-plus-realtime"),
            ProviderOption("Qwen3.5 Omni Flash 实时（便宜）", "qwen3.5-omni-flash-realtime"),
            ProviderOption("Qwen3 Omni Flash 实时（上一代）", "qwen3-omni-flash-realtime"),
        ),
        // 文档里没有给出音色名清单 —— 留空，让服务端用它自己的默认音色。
        // 凭印象填一个名字的话，用户会收到「参数不合法」而看不出是音色。
        defaultVoice = "",
        voices = emptyList(),
        flavor = RealtimeProtocol.Flavor.DASHSCOPE,
        apiKeyUrl = "https://bailian.console.aliyun.com/",
        docs = "https://help.aliyun.com/zh/model-studio/realtime",
    )

    val all: List<RealtimeProviderSpec> = listOf(openAi, qwenOmni)

    val default: RealtimeProviderSpec get() = byId(DEFAULT_ID)

    fun byId(id: String?): RealtimeProviderSpec =
        all.firstOrNull { it.id == id } ?: all.first { it.id == DEFAULT_ID }

    /**
     * 默认选哪家。
     *
     * 选 OpenAI 而不是 Qwen-Omni：它的地址是常量，选完填个密钥就能用；
     * 而 Qwen-Omni 还要用户去抄自己的业务空间 ID 拼地址。
     * 默认值应当让「什么都不懂的人」也能走通第一步。
     */
    private const val DEFAULT_ID = "openai"
}
