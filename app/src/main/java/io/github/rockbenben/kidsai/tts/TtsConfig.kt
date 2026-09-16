package io.github.rockbenben.kidsai.tts

/**
 * TTS 配置（方案 §57 / §67 / §71）。
 */
/**
 * TTS 引擎的选择（方案 §71）。
 *
 * 「云端」在这里指**两种**：自建 Backend，以及客户端直连厂商
 * （用户自己填的密钥）。它们对用户是两件事，但对「语音要不要出设备」
 * 这个问题是同一个答案 —— 所以 [REMOTE_ONLY] 把两者都放行。
 */
enum class TtsEngineMode(val label: String) {

    /** 云端优先，失败或不可用时降级到本机。 */
    AUTO("自动（云端优先，失败时用本机）"),

    /**
     * 只用云端（自建后端或自带密钥直连）。
     *
     * 连不上就不说话 —— 有些家长更在意音质。
     *
     * ⚠️ 它**不是**「只用自建后端」：只放行自建后端的话，
     * 没搭后端、只填了密钥的用户选了这一项会**完全不出声**，
     * 而他会以为是自己密钥填错了。
     */
    REMOTE_ONLY("只用云端（不用本机语音）"),

    /**
     * 只用本机系统 TTS。
     *
     * 这是**最强的隐私选项**：语音完全不出设备。
     * 代价是音色机械一些，而且本地合成要整段完成才出声，首字延迟更长。
     */
    LOCAL_ONLY("只用本机（语音不出设备）"),
}

data class TtsConfig(

    /** 音色 ID。null 表示用默认音色。 */
    val voiceId: String? = null,

    /** 语速（方案 §71 的 speechRate）。 */
    val speechRate: Float = 1.0f,

    /**
     * 首块音频的超时（方案 §57 要求 < 700ms，这里给到 2s 才放弃）。
     *
     * 超时不是「失败」而是「换一条路」—— 立刻切到本地 TTS（方案 §67），
     * 而不是让孩子对着静音等下去。
     */
    val firstAudioTimeoutMs: Long = 2_000,

    /** 整段合成的兜底上限，避免异常情况下永远卡住。 */
    val totalTimeoutMs: Long = 15_000,

    /** 是否允许降级到系统 Android TTS（方案 §33 / §67）。 */
    val localFallbackEnabled: Boolean = true,

    /**
     * 用哪种 TTS 引擎（方案 §71 的设置项）。
     *
     * 家长可以强制只用本机 TTS —— 那意味着语音完全不出设备，
     * 代价是音色不如云端自然。
     */
    val mode: TtsEngineMode = TtsEngineMode.AUTO,

    /** 送进播放器的分块大小，避免一次性写入过大的缓冲。 */
    val chunkBytes: Int = 3_200,
) {

    init {
        require(speechRate > 0f) { "speechRate must be positive" }
        require(firstAudioTimeoutMs > 0) { "firstAudioTimeoutMs must be positive" }
        require(totalTimeoutMs >= firstAudioTimeoutMs) {
            "totalTimeoutMs ($totalTimeoutMs) must be >= firstAudioTimeoutMs ($firstAudioTimeoutMs)"
        }
        require(chunkBytes > 0) { "chunkBytes must be positive" }
    }

    companion object {
        /** 语速的合法区间（方案 §71 的 speechRate）。 */
        const val MIN_SPEECH_RATE = 0.5f
        const val MAX_SPEECH_RATE = 1.5f
    }
}
