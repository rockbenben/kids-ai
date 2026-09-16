package io.github.rockbenben.kidsai.ai.provider

import io.github.rockbenben.kidsai.data.settings.AppSettings

/**
 * 用户在设置里做的选择 —— **只有选择，没有密钥**。
 *
 * 密钥单独从 [io.github.rockbenben.kidsai.data.settings.ApiKeyStore] 取，
 * 因为它存在加密容器里而不是 DataStore 里。
 */
data class AiProviderSelection(
    val providerId: String,
    /** 用户覆盖的地址。null / 空白表示用目录里的默认值。 */
    val endpointOverride: String? = null,
    /** 用户覆盖的模型名。null / 空白表示用目录里的默认值。 */
    val modelOverride: String? = null,
) {

    val spec: LlmProviderSpec get() = LlmProviderCatalog.byId(providerId)

    /**
     * 实际请求的地址。
     *
     * 覆盖优先 —— 但覆盖项是空白时要当作「没覆盖」而不是「用空白地址」。
     * 后者会让 `usable` 为 false，而用户看到的现象是「我明明选了供应商却不可用」。
     */
    val endpoint: String
        get() = endpointOverride?.takeIf { it.isNotBlank() } ?: spec.endpoint.orEmpty()

    /** 实际请求的模型名。同样是覆盖优先。 */
    val model: String
        get() = modelOverride?.takeIf { it.isNotBlank() } ?: spec.defaultModel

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

    fun runtimeConfig(apiKey: String?): LlmRuntimeConfig = LlmRuntimeConfig(
        providerId = spec.id,
        endpoint = endpoint,
        model = model,
        apiKey = apiKey.orEmpty().trim(),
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
            return "还没有填接口地址。${spec.label} 的地址可以从官方文档里找到。"
        }
        if (!endpoint.startsWith("https://") && !endpoint.startsWith("http://")) {
            return "接口地址要以 https:// 或 http:// 开头"
        }
        // 本地推理允许 http（Ollama 默认就是 http://localhost:11434）。
        // 但云端供应商用 http 会把密钥明文发出去 —— 这条必须拦。
        if (endpoint.startsWith("http://") && !isLocalEndpoint(endpoint)) {
            return "云端供应商必须用 https:// —— 用 http 会让密钥在网络上明文传输"
        }
        if (model.isBlank()) return "还没有填模型名"

        if (key.isEmpty()) {
            if (spec.apiKeyOptional) return null
            return "还没有填 API Key。${spec.label} 的密钥可以在 ${spec.apiKeyUrl} 申请。"
        }

        DirectOpenAiLlmProvider.apiKeyProblem(key)?.let { return it }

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

/** 从设置里取出供应商选择。 */
fun AppSettings.toAiProviderSelection(): AiProviderSelection = AiProviderSelection(
    providerId = llmProviderId,
    endpointOverride = llmEndpoint,
    modelOverride = llmModel,
)
