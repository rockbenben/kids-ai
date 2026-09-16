package io.github.rockbenben.kidsai.data.settings

import io.github.rockbenben.kidsai.ai.provider.AsrProviderCatalog
import io.github.rockbenben.kidsai.ai.provider.LlmProviderCatalog
import io.github.rockbenben.kidsai.realtime.RealtimeProviderCatalog
import io.github.rockbenben.kidsai.tts.TtsEngineMode

/**
 * 应用设置（方案 §71 / §70）。
 *
 * 一律通过 DataStore 保存，**不要**用 SharedPreferences 存复杂配置。
 */
data class AppSettings(
    val childAgeGroup: ChildAgeGroup = ChildAgeGroup.AGE_6_8,
    val speechRate: Float = 1.0f,
    /**
     * 「孩子说完之后等多久」。
     *
     * ## 1800 → 800（2026-09-18）
     *
     * 真机反馈：「不要总是等着，就等个 n 秒之后才弄……希望跟豆包对话一样快」。
     *
     * 1800 是「宁可多等也别抢话」那个取舍的产物，而它的代价是**每一轮**都慢 1.8 秒。
     * 现在改成 800 —— 豆包那一类实时语音对话的静音阈值大概就是这个量级。
     *
     * ⚠️ 防抢话的职责随之**转移**了：不再靠「等得久」，而是靠
     * [io.github.rockbenben.kidsai.turn.DefaultTurnDetector] 里的语义判定
     * （明显没说完就继续等）与自适应等待（这个孩子爱停顿就自动延长）。
     * 这是更对的分工：**定时器不该承担语义判断的职责。**
     */
    val waitTimeoutMs: Long = 800,
    val responseLength: ResponseLength = ResponseLength.SHORT,
    val saveHistory: Boolean = true,

    /**
     * 音色。null 表示用当前语音合成供应商的默认音色。
     *
     * ⚠️ 它是**供应商各自的名字空间**：SiliconFlow 是
     * `FunAudioLLM/CosyVoice2-0.5B:alex` 这种「模型名:音色名」，
     * OpenAI 是 `marin` / `coral`。换供应商后这个值多半不再适用 ——
     * 所以设置页里它显示在语音合成那一段，和供应商选择挨在一起。
     *
     * 本机 TTS 拿到一个不属于它的名字时会退回系统默认音色
     * （见 `AndroidLocalTtsProvider.applyVoice`），不会因此不出声。
     */
    val voiceId: String? = null,

    /** 用哪种 TTS 引擎（方案 §71）。 */
    val ttsEngineMode: TtsEngineMode = TtsEngineMode.AUTO,

    /** 自建 Backend 地址。注意这里只有地址，没有任何密钥。 */
    val serverUrl: String? = null,

    // -----------------------------------------------------------------------
    // AI 供应商（用户自己填密钥的那条路）
    //
    // ⚠️ 这里**只有选择，没有密钥**。密钥存在 [ApiKeyStore]（加密存储），
    // 不进 DataStore —— 它落盘是明文 XML，root 或 debug 的 run-as 都能读出来。
    // -----------------------------------------------------------------------

    /** 选中的供应商 id，见 `LlmProviderCatalog`。 */
    val llmProviderId: String = LlmProviderCatalog.default.id,

    /** 用户覆盖的接口地址。null 表示用目录里的默认值。 */
    val llmEndpoint: String? = null,

    /** 用户覆盖的模型名。null 表示用目录里的默认值。 */
    val llmModel: String? = null,

    /**
     * 选中的语音识别供应商 id，见 `AsrProviderCatalog`。
     *
     * 默认与 LLM 同一家（SiliconFlow 同时提供对话与转写），
     * 那样**一个密钥就够了** —— 密钥按供应商 id 存，两边共用。
     */
    val asrProviderId: String = AsrProviderCatalog.default.id,

    /** 覆盖的转写接口地址。null 表示用目录里的默认值。 */
    val asrEndpoint: String? = null,

    /** 覆盖的转写模型名。null 表示用目录里的默认值。 */
    val asrModel: String? = null,

    // -----------------------------------------------------------------------
    // 语音合成供应商（同样是自带密钥直连的那条路）
    // -----------------------------------------------------------------------

    /**
     * 选中的语音合成供应商 id，见 `TtsProviderCatalog`。
     *
     * **null 表示「跟随对话供应商」** —— 这是默认值，而且它省掉一次
     * 重复配置：用户在「AI 供应商」里选了 SiliconFlow 并填了密钥，
     * 语音合成自动就是同一家，密钥也不用再填（密钥按供应商 id 共用）。
     *
     * 对话供应商不做语音合成时（DeepSeek、Kimi…）会落到目录默认值上，
     * 归一化在 `TtsProviderCatalog.resolveId` 里。
     */
    val ttsProviderId: String? = null,

    /** 覆盖的语音合成接口地址。null 表示用目录里的默认值。 */
    val ttsEndpoint: String? = null,

    /** 覆盖的语音合成模型名。null 表示用目录里的默认值。 */
    val ttsModel: String? = null,

    /** 是否展示调试面板（方案 §86）。正式版本可以隐藏。 */
    val showDebugPanel: Boolean = false,

    // -----------------------------------------------------------------------
    // 实时语音（全双工那条路）
    // -----------------------------------------------------------------------

    /**
     * 用实时语音模式，而不是「识别 → 对话 → 合成」三段拼起来。
     *
     * 默认**关**：实时要联网、按音频计费、语音持续上传 ——
     * 这三件事都得用户自己知情并同意（设置页里写明了）。
     */
    val realtimeEnabled: Boolean = false,

    val realtimeProviderId: String = RealtimeProviderCatalog.default.id,

    /** 覆盖目录里的默认模型。null = 用目录的。 */
    val realtimeModel: String? = null,

    /**
     * 覆盖目录里的地址。
     *
     * **Qwen-Omni 必须填**：它的主机名里带用户自己的业务空间 ID，
     * 没法写成常量（见 `RealtimeProviderCatalog.qwenOmni`）。
     */
    val realtimeEndpoint: String? = null,

    /** 覆盖默认音色。null = 用目录的（Qwen 那边是空串 = 用服务端默认音色）。 */
    val realtimeVoice: String? = null,
)
