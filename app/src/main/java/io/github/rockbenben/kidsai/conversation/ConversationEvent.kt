package io.github.rockbenben.kidsai.conversation

/**
 * 会话内部事件（方案 §9）。
 *
 * 所有状态变化都必须由一个事件驱动，并统一交给 [ConversationReducer] 处理。
 * 这样状态机是**纯函数**，可以直接单元测试，不依赖 Android。
 *
 * 外部事件：由 UI / ForegroundService 触发。
 * 上报事件：由 AudioRecorder / VAD / ASR / TurnDetector / ChatEngine / TtsEngine 触发。
 * 内部事件：由 ConversationEngine 自身在流程推进时发出。
 */
sealed interface ConversationEvent {

    // -----------------------------------------------------------------------
    // 外部事件
    // -----------------------------------------------------------------------

    data object Start : ConversationEvent

    data object Stop : ConversationEvent

    /** 孩子在 AI 说话期间插话（方案 §35 Barge-in）。 */
    data object UserInterrupted : ConversationEvent

    // -----------------------------------------------------------------------
    // 音频 / VAD / ASR 上报
    // -----------------------------------------------------------------------

    data object SpeechStarted : ConversationEvent

    data class PartialTranscript(val text: String) : ConversationEvent

    data class FinalTranscript(val text: String) : ConversationEvent

    /** 咳嗽 / 笑声 / 碰撞 / 电视声等（方案 §16）。 */
    data class NoiseDetected(val type: String) : ConversationEvent

    // -----------------------------------------------------------------------
    // Turn Detector 上报
    // -----------------------------------------------------------------------

    /** 静音达到阈值，进入「可能说完」。**不等于**说完。 */
    data object PossibleSpeechEnd : ConversationEvent

    /** TurnDetector 确认孩子说完了。 */
    data object ConfirmSpeechEnd : ConversationEvent

    // -----------------------------------------------------------------------
    // AI 侧上报
    // -----------------------------------------------------------------------

    /** 已决定回复内容（可能是 silent）。 */
    data object AiResponseStarted : ConversationEvent

    /** 本轮 AI 回应彻底结束（含「决定不回复」的情况）。 */
    data object AiResponseFinished : ConversationEvent

    // -----------------------------------------------------------------------
    // 错误
    // -----------------------------------------------------------------------

    data class Error(val throwable: Throwable) : ConversationEvent

    // -----------------------------------------------------------------------
    // 内部事件（由 ConversationEngine 自己发出，同样走 reducer）
    // -----------------------------------------------------------------------

    /** 音频链路已经就绪，可以开始监听了。 */
    data object EngineReady : ConversationEvent

    /** TTS 的第一个音频块已经可听见。 */
    data object AiSpeechStarted : ConversationEvent

    /** 等待时长更新，用于驱动 UI 上的等待进度。 */
    data class SilenceProgress(val elapsedMs: Long) : ConversationEvent
}
