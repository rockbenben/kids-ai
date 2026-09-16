package io.github.rockbenben.kidsai.vad

/**
 * 把帧级 VAD 结果转换成「一段人声开始 / 结束」的滞回判定。
 *
 * 为什么需要滞回（hysteresis）：
 * 单纯看每一帧的 `speech` 布尔值会让状态疯狂抖动——
 * 孩子说话中间每个音节之间的 20ms 空隙都会被判成「静音」。
 * 所以必须：
 * - 连续 [VadConfig.minSpeechMs] 都是人声，才认为「开始说话」（滤掉咳嗽、碰撞这类瞬时爆音）；
 * - 连续 [VadConfig.minSilenceMs] 都是静音，才认为「这段人声结束」（避免音节间隙切断）。
 *
 * 纯 Kotlin，不依赖 Android，可直接单元测试。
 */
class VadSegmenter(
    private val config: VadConfig = VadConfig(),
) {

    private var speaking = false
    private var speechAccumMs = 0L
    private var silenceAccumMs = 0L
    private var currentSpeechMs = 0L

    /**
     * AI 是否正在说话。
     *
     * 为 true 时会使用更高的判定阈值（方案 §36），避免 AI 被自己的声音触发。
     */
    @Volatile
    var aiSpeaking: Boolean = false

    /** 当前是否处于「一段人声」之中（已通过滞回确认）。 */
    val isSpeaking: Boolean get() = speaking

    /** 当前这段人声已经持续了多久。 */
    val currentSpeechDurationMs: Long get() = if (speaking) currentSpeechMs else 0L

    /** 当前已经连续静音了多久。 */
    val currentSilenceMs: Long get() = if (speaking) silenceAccumMs else 0L

    fun accept(result: VadResult, frameMs: Long = config.frameMs): VadEvent {
        val threshold = config.effectiveThreshold(aiSpeaking)
        val isSpeech = result.speech && result.confidence >= threshold
        // ⚠️ 「最短连续人声」也要按 aiSpeaking 分档 —— 只提阈值是不够的：
        // 咳嗽/关门这类响动可能**置信度很高但很短**，靠阈值拦不住。
        // 见 VadConfig.aiSpeakingMinSpeechMs。
        val requiredSpeechMs = config.effectiveMinSpeechMs(aiSpeaking)

        return if (isSpeech) {
            speechAccumMs += frameMs
            silenceAccumMs = 0L

            if (speaking) {
                currentSpeechMs += frameMs
                VadEvent.None
            } else if (speechAccumMs >= requiredSpeechMs) {
                speaking = true
                currentSpeechMs = speechAccumMs
                // 带上「已经累积了多久」：调用方要据此回推**孩子真正开口**的时刻。
                // 不然确认窗口一变长，打断延迟的指标还是几毫秒 —— 一句假保证。
                VadEvent.SpeechStarted(result.confidence, speechAccumMs)
            } else {
                VadEvent.None
            }
        } else {
            silenceAccumMs += frameMs
            speechAccumMs = 0L

            if (!speaking) {
                VadEvent.None
            } else if (silenceAccumMs >= config.minSilenceMs) {
                // 注意：currentSpeechMs 只在人声帧里增长，
                // 所以这里报出去的是「纯人声时长」，不包含结尾的滞回静音。
                val duration = currentSpeechMs
                speaking = false
                currentSpeechMs = 0L
                silenceAccumMs = 0L
                VadEvent.SpeechEnded(duration)
            } else {
                VadEvent.None
            }
        }
    }

    fun reset() {
        speaking = false
        speechAccumMs = 0L
        silenceAccumMs = 0L
        currentSpeechMs = 0L
    }
}
