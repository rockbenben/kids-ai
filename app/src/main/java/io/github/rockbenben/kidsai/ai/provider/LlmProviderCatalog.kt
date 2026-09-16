package io.github.rockbenben.kidsai.ai.provider

/**
 * 一个可选项：一个**模型名**，或者一个**音色名**。
 *
 * 只是**便利**，不是白名单 —— 用户永远可以自己填。名字变得很快
 * （有的厂商按月轮换），把列表当白名单会让 App 在厂商改名后直接不可用。
 *
 * ## 为什么叫 `ProviderOption` 而不是 `LlmModelOption`
 *
 * 它原来叫 `LlmModelOption`，而**第一个用它装非 LLM 东西的地方是 ASR**
 * （`AsrProviderSpec.models` 装的是转写模型名）。现在 TTS 的音色也要用它 ——
 * 名字里的 `Llm` 已经错了两轮，再往上叠一层就没法读了。
 *
 * 它就是一对 (显示名, 实际值)，与具体是哪家供应商、哪个能力无关。
 */
data class ProviderOption(val label: String, val value: String)

/**
 * 一个 LLM 供应商。
 *
 * 结构照 `web-tools-by-ai` 的 provider registry：**只描述事实**
 * （endpoint、默认模型、可选模型、去哪儿拿密钥），不掺传输细节。
 * 这样换供应商只改这份数据，不改代码。
 *
 * 这里的 endpoint 都是 **OpenAI 兼容**的 chat completions ——
 * 覆盖了绝大多数国产与国际大模型，所以只需要一种协议实现。
 *
 * ## 每个字段都必须有消费者
 *
 * 这里曾经有一个 `requiresEndpoint`，值与 `endpoint == null` **完全等价** ——
 * 同一件事的两份表述，而且没人读它（校验走的是 `endpoint.isBlank()`）。已删掉。
 *
 * 加字段时请一并加**读它的地方和测试**：这个项目最反复出现的 bug 就是
 * 「字段声明了、赋值了、测试还断言了它的形状，唯独产品里没人用」——
 * 编译器不报警、运行时不报错，只是安静地什么都不做。
 */
data class LlmProviderSpec(
    val id: String,
    val label: String,
    /** 默认 endpoint。为 null 表示必须由用户自己填（自建 / 本地推理）。 */
    val endpoint: String?,
    val defaultModel: String,
    /** 常用模型。**只是便利，不是白名单** —— 用户永远可以自己填模型名。 */
    val models: List<ProviderOption> = emptyList(),
    /** 去哪儿申请密钥。给用户一个能直接点开的入口。 */
    val apiKeyUrl: String = "",
    /** 该服务商的接口文档。设置页的「接口文档」按钮用它。 */
    val docs: String = "",
    /** 不需要密钥（本地推理、自建服务）。 */
    val apiKeyOptional: Boolean = false,
)

/**
 * 客户端自带的 LLM 供应商目录。
 *
 * ## 为什么客户端需要这份目录
 *
 * 用户要自己选供应商、填自己的密钥。没有目录的话，他得自己去查
 * 「DeepSeek 的 endpoint 是什么」—— 那等于把配置成本丢给用户。
 *
 * ## 与「密钥不进客户端」的关系
 *
 * 方案 §45 的红线是**密钥不能被打进 APK 里发出去**（APK 可以被反编译）。
 * 使用者自己填、存在本机，红线是守住的 —— 而且密钥只影响他自己。
 *
 * ## endpoint 与模型名都可能过时
 *
 * 所以两者都**允许用户覆盖**。这份目录是起点，不是约束。
 * 数据取自 `web-tools-by-ai` 的 registry（用户指定的参考）。
 */
object LlmProviderCatalog {

    val all: List<LlmProviderSpec> = listOf(
        LlmProviderSpec(
            id = "deepseek",
            label = "DeepSeek",
            endpoint = "https://api.deepseek.com/chat/completions",
            defaultModel = "deepseek-flash",
            models = listOf(
                ProviderOption("DeepSeek Flash", "deepseek-flash"),
                ProviderOption("DeepSeek V4 Pro", "deepseek-v4-pro"),
            ),
            apiKeyUrl = "https://platform.deepseek.com/api_keys",
            docs = "https://api-docs.deepseek.com/",
        ),
        LlmProviderSpec(
            id = "qwen",
            label = "通义千问（阿里云百炼）",
            endpoint = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            defaultModel = "qwen3.8-flash",
            models = listOf(
                ProviderOption("Qwen3.8 Max", "qwen3.8-max"),
                ProviderOption("Qwen3.8 Flash", "qwen3.8-flash"),
                ProviderOption("Qwen3.7 Plus", "qwen3.7-plus"),
            ),
            apiKeyUrl = "https://bailian.console.aliyun.com/?tab=model#/api-key",
            docs = "https://help.aliyun.com/model-studio/qwen-api-via-openai-chat-completions",
        ),
        LlmProviderSpec(
            id = "zhipu",
            label = "智谱 GLM",
            endpoint = "https://open.bigmodel.cn/api/paas/v4/chat/completions",
            defaultModel = "glm-5.2",
            models = listOf(
                ProviderOption("GLM-5.3", "glm-5.3"),
                ProviderOption("GLM-5.3 Flash", "glm-5.3-flash"),
                ProviderOption("GLM-5.2", "glm-5.2"),
            ),
            apiKeyUrl = "https://bigmodel.cn/usercenter/proj-mgmt/apikeys",
            docs = "https://docs.bigmodel.cn/cn/guide/start/introduction",
        ),
        LlmProviderSpec(
            id = "moonshot",
            label = "Kimi（月之暗面）",
            endpoint = "https://api.moonshot.cn/v1/chat/completions",
            defaultModel = "kimi-k3",
            models = listOf(
                ProviderOption("Kimi K3", "kimi-k3"),
                ProviderOption("Kimi K2.6", "kimi-k2.6"),
            ),
            apiKeyUrl = "https://platform.kimi.com/console/api-keys",
            docs = "https://platform.kimi.com/docs/models",
        ),
        LlmProviderSpec(
            id = "minimax",
            label = "MiniMax",
            endpoint = "https://api.minimaxi.com/v1/chat/completions",
            defaultModel = "MiniMax-M3",
            models = listOf(
                ProviderOption("MiniMax M3", "MiniMax-M3"),
                ProviderOption("MiniMax M2.7", "MiniMax-M2.7"),
            ),
            apiKeyUrl = "https://platform.minimax.io/console/access",
            docs = "https://platform.minimax.io/docs/api-reference/text-chat-openai",
        ),
        LlmProviderSpec(
            id = "siliconflow",
            label = "SiliconFlow（硅基流动）",
            endpoint = "https://api.siliconflow.cn/v1/chat/completions",
            defaultModel = "deepseek-ai/DeepSeek-V4.1-Flash",
            models = listOf(
                ProviderOption("DeepSeek V4.1 Flash", "deepseek-ai/DeepSeek-V4.1-Flash"),
                ProviderOption("DeepSeek V4 Pro", "deepseek-ai/DeepSeek-V4-Pro"),
                ProviderOption("Kimi K2.6", "Pro/moonshotai/Kimi-K2.6"),
                ProviderOption("GLM-5.2", "zai-org/GLM-5.2"),
            ),
            apiKeyUrl = "https://cloud.siliconflow.cn/me/account/ak",
            // 换成规范地址（2026-09-18 实测）：旧地址
            // `/cn/api-reference/chat-completions/chat-completions` 会 302
            // 跳到这个新结构。**它当时还能用**，但同一次结构迁移里
            // 音频那一支（见 AsrProviderCatalog）已经**没有留重定向、直接 404** ——
            // 所以这里也一并换成规范地址，不吃重定向。
            docs = "https://docs.siliconflow.cn/cn/docs/api/chat-completions-post",
        ),
        LlmProviderSpec(
            id = "openai",
            label = "OpenAI",
            endpoint = "https://api.openai.com/v1/chat/completions",
            defaultModel = "gpt-5.6-luna",
            models = listOf(
                ProviderOption("GPT-6 Astra", "gpt-6-astra"),
                ProviderOption("GPT-5.6 Sol", "gpt-5.6-sol"),
                ProviderOption("GPT-5.6 Terra", "gpt-5.6-terra"),
                ProviderOption("GPT-5.6 Luna", "gpt-5.6-luna"),
            ),
            apiKeyUrl = "https://platform.openai.com/api-keys",
            docs = "https://developers.openai.com/api/docs/guides/text",
        ),
        LlmProviderSpec(
            id = "openrouter",
            label = "OpenRouter（聚合，含免费模型）",
            endpoint = "https://openrouter.ai/api/v1/chat/completions",
            defaultModel = "nvidia/nemotron-3-super-120b-a12b:free",
            models = listOf(
                ProviderOption("Nemotron 3 Super（免费）", "nvidia/nemotron-3-super-120b-a12b:free"),
                ProviderOption("DeepSeek V4.1 Flash", "deepseek/deepseek-v4.1-flash"),
                ProviderOption("Claude Sonnet 5", "anthropic/claude-sonnet-5"),
            ),
            apiKeyUrl = "https://openrouter.ai/settings/keys",
            docs = "https://openrouter.ai/models?q=free",
        ),
        LlmProviderSpec(
            id = "groq",
            label = "Groq（快，有免费额度）",
            endpoint = "https://api.groq.com/openai/v1/chat/completions",
            defaultModel = "openai/gpt-oss-20b",
            models = listOf(
                ProviderOption("GPT-OSS 20B", "openai/gpt-oss-20b"),
                ProviderOption("GPT-OSS 120B", "openai/gpt-oss-120b"),
            ),
            apiKeyUrl = "https://console.groq.com/keys",
            docs = "https://console.groq.com/docs/text-chat",
        ),
        LlmProviderSpec(
            id = "mistral",
            label = "Mistral",
            endpoint = "https://api.mistral.ai/v1/chat/completions",
            defaultModel = "mistral-small-latest",
            models = listOf(
                ProviderOption("Mistral Small", "mistral-small-latest"),
                ProviderOption("Mistral Medium 3.5", "mistral-medium-3-5"),
            ),
            apiKeyUrl = "https://console.mistral.ai/api-keys",
            docs = "https://docs.mistral.ai/api/",
        ),
        /**
         * 自建 / 本地推理（Ollama、LM Studio、vLLM、LiteLLM 等）。
         *
         * 这一类**不需要密钥**，是隐私上最干净的选项：数据完全不出局域网。
         * 代价是要自己把服务跑起来。
         */
        LlmProviderSpec(
            id = "custom",
            label = "自建 / 本地（Ollama、LM Studio…）",
            endpoint = null,
            defaultModel = "qwen3:8b",
            apiKeyUrl = "",
            docs = "https://docs.ollama.com/api/openai-compatibility",
            apiKeyOptional = true,
        ),
    )

    /** 默认选中的供应商。没配过任何东西时用它。 */
    val default: LlmProviderSpec get() = byId(DEFAULT_ID)

    fun byId(id: String?): LlmProviderSpec =
        all.firstOrNull { it.id == id } ?: all.first { it.id == DEFAULT_ID }

    private const val DEFAULT_ID = "deepseek"
}
