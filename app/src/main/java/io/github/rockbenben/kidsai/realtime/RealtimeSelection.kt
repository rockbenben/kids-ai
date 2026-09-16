package io.github.rockbenben.kidsai.realtime

import io.github.rockbenben.kidsai.data.settings.AppSettings

/**
 * 「当前选的是哪家实时语音、怎么连」—— 把散在 [AppSettings] 里的几个字段
 * 归一成一份，供引擎与设置页共用。
 *
 * 与 `AsrProviderSelection` / `TtsProviderSelection` 同一个套路：
 * **归一化只做一次**，否则「地址到底用哪个」「模型空着算不算配好」
 * 这类判断会散到好几个地方，而它们迟早会不一致。
 */
data class RealtimeSelection(
    val spec: RealtimeProviderSpec,
    val model: String,
    /** 用户覆盖的地址（可能为 null）。 */
    val endpointOverride: String?,
    /** 实际生效的音色（可能为空串 = 用服务端的默认音色）。 */
    val voice: String,
) {

    /**
     * 实际要连的地址。null 表示**还连不了**。
     *
     * 优先级：用户填的 > 目录模板。
     * Qwen-Omni 的模板是 null（地址里带用户的业务空间 ID），
     * 所以它**必须**由用户填 —— 这时返回 null 就是在说「还没填」。
     */
    fun url(): String? {
        val override = endpointOverride?.trim().orEmpty()
        if (override.isNotEmpty()) return override
        return spec.urlFor(model)
    }

    /** 地址和模型都齐了才算配好。 */
    val isConfigured: Boolean
        get() = url() != null && model.isNotBlank()

    /**
     * 拼出连接配置。**没配好时返回 null** —— 调用方据此给出可行动的提示，
     * 而不是发一个注定失败的连接。
     */
    fun connectionConfig(
        apiKey: String?,
        instructions: String,
    ): RealtimeConnectionConfig? {
        val url = url() ?: return null
        if (model.isBlank()) return null
        return RealtimeConnectionConfig(
            url = url,
            apiKey = apiKey.orEmpty().trim(),
            session = RealtimeProtocol.SessionConfig(
                model = model,
                instructions = instructions,
                voice = voice,
                flavor = spec.flavor,
            ),
        )
    }
}

/**
 * 换一家实时供应商，并**把上一家的覆盖项清掉**。
 *
 * ## 为什么必须清
 *
 * 模型名、地址、音色都是**跟着那一家**的。留着的话：
 * ```text
 * 从 OpenAI 换到 Qwen → 地址还指着 wss://api.openai.com/v1/realtime
 *                     → 拿 OpenAI 的模型名去连它 → 握手失败 / 模型不存在
 * ```
 * 而失败信息（404 / 模型不存在）指不到「你换过供应商」这件事上。
 *
 * 抽成纯函数是为了**能直接测** —— 界面上的下拉菜单在
 * Robolectric 里点不到（popup 组合不出来），而这条逻辑不该因此没人守。
 */
internal fun AppSettings.withRealtimeProvider(providerId: String): AppSettings = copy(
    realtimeProviderId = providerId,
    realtimeModel = null,
    realtimeEndpoint = null,
    realtimeVoice = null,
)

/**
 * 把设置归一成一份 [RealtimeSelection]。
 *
 * 模型与音色的优先级都是「用户覆盖 > 目录默认」——
 * 与另外三条路（对话 / 识别 / 合成）保持同一个约定。
 */
fun AppSettings.toRealtimeSelection(): RealtimeSelection {
    val spec = RealtimeProviderCatalog.byId(realtimeProviderId)
    return RealtimeSelection(
        spec = spec,
        model = realtimeModel?.takeIf { it.isNotBlank() } ?: spec.defaultModel,
        endpointOverride = realtimeEndpoint,
        voice = realtimeVoice?.takeIf { it.isNotBlank() } ?: spec.defaultVoice,
    )
}
