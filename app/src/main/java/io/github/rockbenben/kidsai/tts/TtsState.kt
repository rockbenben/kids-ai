package io.github.rockbenben.kidsai.tts

/**
 * TTS 的运行状态。
 *
 * 分成 [Synthesizing] 与 [Speaking] 是有意为之：
 * 「等首块音频」和「正在出声」在延迟统计上是两个完全不同的阶段
 * （方案 §57 要求 TTS first audio < 700ms），分开才能定位到底卡在哪一段。
 */
sealed interface TtsState {

    data object Idle : TtsState

    /** 已经发出请求，还在等第一块音频。 */
    data object Synthesizing : TtsState

    /** 第一块音频已经进入播放缓冲。 */
    data object Speaking : TtsState

    /** 没有可用的 TTS（既连不上远端，本地引擎也不可用）。 */
    data object Unavailable : TtsState

    /** 合成或播放失败。**可恢复**：会话继续，回到监听（方案 §67 / §100 要求 8）。 */
    data class Failed(val message: String) : TtsState
}

/**
 * 一次播放的生命周期事件。
 *
 * ConversationEngine 靠它驱动状态机：
 * ```text
 * Started  → Speaking（AI 开始说话，同时提高 VAD 阈值防止自触发）
 * Finished → 回到 Listening
 * Stopped  → 被孩子打断（方案 §34 / §35）
 * Failed   → 回到 Listening，绝不让会话崩（方案 §67）
 * ```
 */
sealed interface TtsPlaybackEvent {

    /**
     * 第一个音频块开始播放。
     *
     * ## 为什么要把「谁在说」和「前面谁失败了」一起带上
     *
     * 这条事件原来是个 `data object` —— 引擎只知道「AI 开始说话了」，
     * 不知道**是谁在说**。于是下面这件事在界面上完全不可见：
     *
     * ```text
     * 用户填了语音合成的密钥（抄错了一位）
     *   → 直连那家 401
     *   → DefaultTtsEngine 悄悄切到本机系统 TTS
     *   → 孩子听到的是机械音，而用户以为自己在用云端的声音
     * ```
     *
     * 这是这个项目反复出现的那一类：**行为是对的，但一声不响**。
     * 带上这两样之后，引擎就能在降级横幅里把原因说出来。
     *
     * @param providerName 真正合成并播放的那一家（如 `direct:openai · gpt-4o-mini-tts`）
     * @param fallbackReason 前面有候选**试过但失败了**时的原因；null 表示用的就是
     *   第一个可用的候选。
     *
     *   ⚠️ 只记**失败**，不记「本来就不可用」—— 后者是没配云端时的正常状态，
     *   记进去会让每一个没配云端语音的用户每次都看到一条横幅。
     */
    data class Started(
        val providerName: String,
        val fallbackReason: String? = null,
    ) : TtsPlaybackEvent

    /** 自然播完。 */
    data object Finished : TtsPlaybackEvent

    /** 被 [TtsEngine.stop] 打断。 */
    data object Stopped : TtsPlaybackEvent

    /** 合成或播放失败。 */
    data class Failed(val message: String) : TtsPlaybackEvent
}
