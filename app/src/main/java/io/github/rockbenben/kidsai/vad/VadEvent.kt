package io.github.rockbenben.kidsai.vad

/**
 * VAD 的分段事件。
 *
 * **语义边界（方案 §2.1，整个项目最重要的一条）**：
 * - [SpeechStarted] 表示「检测到一段人声开始了」；
 * - [SpeechEnded] 表示「这一段人声活动结束了，音频层面进入静音」。
 *
 * [SpeechEnded] **绝不等于**「孩子说完了这一轮」。
 * 孩子说「爸爸今天给我买了一个……」然后停顿 1 秒，VAD 会正常地报 SpeechEnded，
 * 但 TurnDetector 必须继续等待，直到语义完整（方案 §21 / §22）。
 */
sealed interface VadEvent {

    /** 本帧没有产生状态迁移。 */
    data object None : VadEvent

    /**
     * 一段人声开始（已经满足「最短连续人声」，不是瞬时爆音）。
     *
     * @param confidence 触发这一段的最后一帧的置信度。
     * @param speechDurationMs **判定出这一段时，已经累积了多久的人声**。
     *
     *   调用方要拿它回推「孩子真正开口」的时刻：
     *   ```kotlin
     *   val childStartedAt = Time.monotonicMs() - event.speechDurationMs
     *   ```
     *
     *   ⚠️ 为什么必须带上它：AI 说话时的确认窗口比平时长得多
     *   （见 [VadConfig.aiSpeakingMinSpeechMs]），如果打断延迟从
     *   **收到事件那一刻**算起，指标会一直显示几毫秒 ——
     *   而用户感知到的延迟是「窗口 + 停止耗时」。那就是一句假保证。
     */
    data class SpeechStarted(
        val confidence: Float,
        val speechDurationMs: Long,
    ) : VadEvent

    /** 一段人声结束（已经满足 minSilenceMs 的滞回）。 */
    data class SpeechEnded(val speechDurationMs: Long) : VadEvent
}
