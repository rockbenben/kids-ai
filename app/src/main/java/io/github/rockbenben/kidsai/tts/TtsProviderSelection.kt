package io.github.rockbenben.kidsai.tts

import io.github.rockbenben.kidsai.ai.provider.TtsProviderCatalog
import io.github.rockbenben.kidsai.ai.provider.TtsProviderSpec
import io.github.rockbenben.kidsai.data.settings.AppSettings

/**
 * 用户在设置里做的**语音合成**选择 —— 只有选择，没有密钥。
 *
 * 密钥与 LLM / ASR **共用同一个存储**（按供应商 id 存）。
 * SiliconFlow 与 OpenAI 同时提供对话、转写和语音合成，所以只要填一次。
 *
 * ## 为什么音色走 [AppSettings.voiceId] 而不是新开一个字段
 *
 * `voiceId` 本来就是这个 App 的「音色」设置：它一路流到
 * `TtsConfig.voiceId`，再由 `DefaultTtsEngine` 交给当前生效的 Provider。
 * 之前的问题只是**没有任何界面能改它** —— 声明了、存下来了、
 * 也真的被用上了，唯独用户看不见。
 *
 * 再开一个 `ttsVoice` 会让同一件事有两份表述，而两份表述迟早会打架
 * （改了一个、另一个还是旧值，然后没人知道哪个算数）。
 */
data class TtsProviderSelection(
    val providerId: String,
    /** 用户覆盖的接口地址。null / 空白表示用目录里的默认值。 */
    val endpointOverride: String? = null,
    /** 用户覆盖的模型名。null / 空白表示用目录里的默认值。 */
    val modelOverride: String? = null,
    /** 用户覆盖的音色。null / 空白表示用目录里的默认音色。 */
    val voiceOverride: String? = null,
) {

    val spec: TtsProviderSpec get() = TtsProviderCatalog.byId(providerId)

    /** 实际请求的地址。覆盖优先 —— 但覆盖项是空白时要当作「没覆盖」。 */
    val endpoint: String
        get() = endpointOverride?.takeIf { it.isNotBlank() } ?: spec.endpoint.orEmpty()

    /** 实际请求的模型名。同样是覆盖优先。 */
    val model: String
        get() = modelOverride?.takeIf { it.isNotBlank() } ?: spec.defaultModel

    /**
     * 用户实际选中的音色，**裸名字**（没有模型前缀）。
     *
     * 消费者是设置页：判断哪个音色 chip 该显示为选中。
     * 用户没选过时给的是目录里的默认音色 —— 否则默认音色那一颗 chip
     * 会是「一颗都没选中」的样子。
     *
     * ## 为什么这里是裸名字
     *
     * 前缀依赖**当前模型**，而模型是用户可覆盖的。在这里补前缀的话，
     * 用户一换模型，「哪个音色被选中」就会跟着跳走 —— 他明明没动过音色。
     *
     * 补前缀的地方是 [DirectOpenAiTtsProvider]（它调
     * [TtsProviderSpec.voiceFor]），因为只有它知道自己那家要不要前缀。
     *
     * ## 它**不是** `TtsConfig.voiceId` 的来源
     *
     * 那个走的是 `AppSettings.voiceId` 原值（可能为 null）。
     * 用这里的值会让自建后端收到一个它不认识的音色名 ——
     * 见 `ConversationSettingsApplier.applyToTtsConfig` 里的说明。
     */
    val voice: String?
        get() = voiceOverride?.takeIf { it.isNotBlank() }
            ?: spec.defaultVoice.takeIf { it.isNotBlank() }

    val endpointCustomized: Boolean get() = endpoint != spec.endpoint.orEmpty()
    val modelCustomized: Boolean get() = model != spec.defaultModel

    /** 地址或模型名任一被改过。 */
    val customized: Boolean get() = endpointCustomized || modelCustomized

    fun runtimeConfig(apiKey: String?): TtsRuntimeConfig = TtsRuntimeConfig(
        providerId = spec.id,
        endpoint = endpoint,
        model = model,
        apiKey = apiKey.orEmpty().trim(),
        supportsSampleRate = spec.supportsSampleRate,
        pcmSampleRateHz = spec.pcmSampleRateHz,
    )

    /**
     * 这一套配置有没有问题？null 表示没问题。
     *
     * **设置页与运行期共用同一份判断** —— 两边各写一份的话，
     * 一定会有一边先过期，然后用户会看到「设置页说没问题，但就是不能用」。
     */
    fun problem(apiKey: String?): String? {
        val key = apiKey.orEmpty().trim()

        if (endpoint.isBlank()) {
            return "还没有填语音合成接口地址。${spec.label} 的地址可以从官方文档里找到。"
        }
        if (!endpoint.startsWith("https://") && !endpoint.startsWith("http://")) {
            return "语音合成接口地址要以 https:// 或 http:// 开头"
        }
        // 与 LLM / ASR 侧同一条：云端用 http 会把密钥明文发出去。
        if (endpoint.startsWith("http://") && !isLocalEndpoint(endpoint)) {
            return "云端供应商必须用 https:// —— 用 http 会让密钥在网络上明文传输"
        }
        if (model.isBlank()) return "还没有填语音合成模型名"

        if (key.isEmpty()) {
            if (spec.apiKeyOptional) return null
            return "还没有填 API Key。${spec.label} 的密钥可以在 ${spec.apiKeyUrl} 申请。"
        }

        // 复用 LLM 侧那套密钥校验：非 ASCII 字符会让 OkHttp 直接拒绝请求头，
        // 而报错信息指向的是「地址不合法」，方向完全错。
        io.github.rockbenben.kidsai.ai.provider.DirectOpenAiLlmProvider.apiKeyProblem(key)?.let { return it }

        return null
    }

    /** 这套配置能不能真的用。 */
    fun usable(apiKey: String?): Boolean = problem(apiKey) == null

    private fun isLocalEndpoint(url: String): Boolean {
        val host = url.removePrefix("http://").substringBefore('/').substringBefore(':')
        return host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2" ||
            host.startsWith("192.168.") || host.startsWith("10.") || host.endsWith(".local")
    }
}

/**
 * 从设置里取出语音合成选择。
 *
 * ## `ttsProviderId` 为 null 表示「跟随对话供应商」
 *
 * 这是默认行为，而且它**省掉一次重复配置**：用户在「AI 供应商」里选了
 * SiliconFlow 并填了密钥，语音合成自动就是同一家 —— 不需要在第二处
 * 再选一次、密钥也不用再填（密钥按供应商 id 共用）。
 *
 * 但对话供应商可能根本不做语音合成（DeepSeek、Kimi、智谱…），
 * 所以这里过一道 [TtsProviderCatalog.resolveId] 归一化，
 * 落到本目录的默认值上。
 */
fun AppSettings.toTtsProviderSelection(): TtsProviderSelection = TtsProviderSelection(
    providerId = TtsProviderCatalog.resolveId(ttsProviderId ?: llmProviderId),
    endpointOverride = ttsEndpoint,
    modelOverride = ttsModel,
    voiceOverride = voiceId,
)
