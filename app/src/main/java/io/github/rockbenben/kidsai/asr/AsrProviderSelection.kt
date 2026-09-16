package io.github.rockbenben.kidsai.asr

import io.github.rockbenben.kidsai.ai.provider.AsrProviderCatalog
import io.github.rockbenben.kidsai.data.settings.AppSettings

/**
 * 用户在设置里做的语音识别选择 —— **只有选择，没有密钥**。
 *
 * 密钥与 LLM **共用同一个存储**（按供应商 id 存）。
 * 如果两边选的是同一家（SiliconFlow / Groq / OpenAI 都同时提供对话与转写），
 * 用户只需要填一次。
 */
data class AsrProviderSelection(
    val providerId: String,
    val endpointOverride: String? = null,
    val modelOverride: String? = null,
) {

    val spec get() = AsrProviderCatalog.byId(providerId)

    /** 覆盖优先；覆盖项是空白时当作「没覆盖」，退回目录默认值。 */
    val endpoint: String
        get() = endpointOverride?.takeIf { it.isNotBlank() } ?: spec.endpoint.orEmpty()

    val model: String
        get() = modelOverride?.takeIf { it.isNotBlank() } ?: spec.defaultModel

    fun runtimeConfig(apiKey: String?): AsrRuntimeConfig = AsrRuntimeConfig(
        providerId = spec.id,
        endpoint = endpoint,
        model = model,
        apiKey = apiKey.orEmpty().trim(),
        supportsLanguageParam = spec.supportsLanguageParam,
    )

    /**
     * 这一套配置有没有问题？null 表示没问题。
     *
     * **设置页与运行期共用同一份判断** —— 两边各写一份的话，
     * 一定会有一边先过期，然后用户会看到「设置页说没问题，但就是不能用」。
     */
    /** 是不是「本机识别」这条路。它不走网络，所以校验规则完全不同。 */
    val isOnDevice: Boolean get() = spec.id == AsrProviderCatalog.ON_DEVICE_ID

    /**
     * 用户有没有改过默认值。
     *
     * 设置页据此显示「已自定义」—— 覆盖项**会一直留着**，而它藏在折叠的
     * 高级区块里。不提示的话，用户过几天会对着「明明选了这家却连不上」发懵，
     * 而真正的原因是他自己改过地址，且忘了。
     */
    val endpointCustomized: Boolean get() = endpoint != spec.endpoint.orEmpty()
    val modelCustomized: Boolean get() = model != spec.defaultModel

    /** 地址或模型名任一被改过。 */
    val customized: Boolean get() = endpointCustomized || modelCustomized

    fun problem(apiKey: String?): String? {
        val key = apiKey.orEmpty().trim()

        // 本机识别不需要 endpoint / 密钥 —— 它用的是打进包里的模型。
        // 唯一的「配置问题」是模型没装，而那**不是配置问题**：那由
        // VoskAsrProvider 在加载时发现，报的是 `AsrState.Failed`
        // （不是 `NotConfigured` —— 只有 `Failed` 会触发对话页的横幅）。
        //
        // ⚠️ 这里原来写的是 `NotConfigured`。同一件事在
        // `OnDeviceModelInstaller` 的复盘里也写错过一次。
        // **描述别处行为的注释会腐烂**：那边改了（从 NotConfigured 改成 Failed），
        // 这两处没跟着改，而没有任何东西会提醒你。
        if (isOnDevice) return null

        if (endpoint.isBlank()) {
            return "还没有填转写接口地址。${spec.label} 的地址可以从官方文档里找到。"
        }
        if (!endpoint.startsWith("https://") && !endpoint.startsWith("http://")) {
            return "转写接口地址要以 https:// 或 http:// 开头"
        }
        // 与 LLM 侧同一条：云端用 http 会把密钥明文发出去。
        // 本地 Whisper 默认就是 http://localhost，所以要放行本地地址。
        if (endpoint.startsWith("http://") && !isLocalEndpoint(endpoint)) {
            return "云端供应商必须用 https:// —— 用 http 会让密钥在网络上明文传输"
        }
        if (model.isBlank()) return "还没有填转写模型名"

        if (key.isEmpty()) {
            if (spec.apiKeyOptional) return null
            return "还没有填 API Key。${spec.label} 的密钥可以在 ${spec.apiKeyUrl} 申请。"
        }

        // 复用 LLM 侧那套密钥校验：非 ASCII 字符会让 OkHttp 直接拒绝请求头，
        // 而报错信息指向的是「地址不合法」，方向完全错。
        io.github.rockbenben.kidsai.ai.provider.DirectOpenAiLlmProvider.apiKeyProblem(key)?.let { return it }

        return null
    }

    fun usable(apiKey: String?): Boolean = problem(apiKey) == null

    private fun isLocalEndpoint(url: String): Boolean {
        val host = url.removePrefix("http://").substringBefore('/').substringBefore(':')
        return host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2" ||
            host.startsWith("192.168.") || host.startsWith("10.") || host.endsWith(".local")
    }
}

/** 从设置里取出语音识别选择。 */
fun AppSettings.toAsrProviderSelection(): AsrProviderSelection = AsrProviderSelection(
    providerId = asrProviderId,
    endpointOverride = asrEndpoint,
    modelOverride = asrModel,
)
