package io.github.rockbenben.kidsai.tts

import kotlinx.coroutines.flow.Flow

/**
 * Provider 的类型。引擎靠它按用户设置筛选（方案 §71）。
 *
 * 用类型而不是「名字里有没有 remote」来判断 ——
 * 后者一旦有人改了 provider 的名字就会静默失效。
 *
 * ## 三个成员的区别是「音频从哪来」
 *
 * ```text
 * REMOTE  自建 Backend 合成 → WebSocket 传回来    密钥在用户自己的后端上
 * DIRECT  客户端直接连厂商的 /v1/audio/speech     密钥是用户自己填的
 * LOCAL   设备上的系统 TTS                        不出设备
 * ```
 *
 * [REMOTE] 与 [DIRECT] 都算「云端」，但对用户是两件事：
 * 前者要求他先搭一个后端，后者只要填个密钥。**这个区别必须留在类型里** ——
 * 压成一个 `REMOTE` 的话，设置页就没法表达「只用云端」到底指哪一种。
 */
enum class TtsProviderKind {
    /** 走自建 Backend。 */
    REMOTE,

    /** 客户端直连厂商（用户自己的密钥）。 */
    DIRECT,

    /** 设备上的系统 TTS。 */
    LOCAL,
}

/**
 * TTS 供应商抽象（方案 §33 / §43 / §82）。
 *
 * 两个关键设计：
 *
 * 1. **返回 PCM 流而不是「播放完的音频」**。
 *    播放控制权留在 AudioPlayer，才能在 300ms 内完成打断（方案 §63）。
 *    如果 Provider 自己负责播放，孩子插话时就没有统一的入口去 flush 缓冲。
 *
 * 2. **[isAvailable] 是一等公民**。
 *    远端连不上、本地引擎初始化失败都属于**正常状态**，
 *    DefaultTtsEngine 靠它决定要不要降级（方案 §67），
 *    而不是等到合成时才抛异常。
 */
interface TtsProvider {

    val name: String

    /** 默认按远端算；实现应该显式声明。 */
    val kind: TtsProviderKind get() = TtsProviderKind.REMOTE

    /** 现在能不能用它合成。 */
    val isAvailable: Boolean

    /**
     * 把文字合成为 PCM 流。
     *
     * 输出的采样率必须是**装配时传进来的那个 format**
     * （`DefaultTtsEngine` 按它启动 AudioPlayer）。对不上的话由实现自己
     * 重采样 —— 例如 [DirectOpenAiTtsProvider] 要处理 OpenAI 固定的 24kHz。
     *
     * 失败时抛 [io.github.rockbenben.kidsai.util.EngineException]（可恢复），
     * 由 [DefaultTtsEngine] 决定是否切换到别的 Provider。
     */
    fun synthesize(
        text: String,
        voiceId: String?,
        speechRate: Float,
    ): Flow<ByteArray>

    /**
     * 绑定当前会话 ID（方案 §41）。
     *
     * 后端需要它把同一轮的 ASR / LLM / TTS 调用串起来做日志与限流。
     * 本地 Provider 用不到，默认什么都不做。
     */
    fun setSessionId(sessionId: String?) = Unit
}
