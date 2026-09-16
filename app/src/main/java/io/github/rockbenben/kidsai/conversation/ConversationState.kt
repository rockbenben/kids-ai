package io.github.rockbenben.kidsai.conversation

/**
 * 会话状态机（方案 §8）。
 *
 * 这是 UI 唯一需要观察的东西。
 * UI **不允许**自己判断「是否在录音 / 是否该结束 / 是否该调用 LLM / 是否该播放 TTS」，
 * 这些全部由 ConversationEngine 决定（方案 §8 结尾）。
 */
sealed interface ConversationState {

    /** 尚未开始。 */
    data object Idle : ConversationState

    /** 正在申请 / 初始化麦克风。 */
    data object Starting : ConversationState

    /** 正在监听，没有检测到有效人声。 */
    data object Listening : ConversationState

    /** 孩子在说话。[partialText] 是 ASR 的中间结果，可能为 null。 */
    data class ChildSpeaking(
        val partialText: String? = null,
    ) : ConversationState

    /**
     * 检测到静音，但还不能确定孩子说完了（方案 §2.1 的核心）。
     * [elapsedMs] 是已经等待的时长，用于 UI 展示与调试。
     */
    data class WaitingForContinuation(
        val text: String,
        val elapsedMs: Long,
    ) : ConversationState

    /** Turn 已确认结束，正在决定「要不要回复 / 回复什么」。 */
    data class Thinking(
        val text: String,
    ) : ConversationState

    /** 已决定回复内容，正在合成 / 准备音频。 */
    data class PreparingResponse(
        val text: String,
    ) : ConversationState

    /** AI 正在说话。此时孩子可以随时打断（方案 §35）。 */
    data class Speaking(
        val text: String,
    ) : ConversationState

    /** 出错。必须是**可恢复**的：UI 应允许用户重试（方案 §84）。 */
    data class Error(
        val message: String,
    ) : ConversationState
}

/** 当前状态下已经识别出的文本（如果有）。 */
val ConversationState.currentText: String?
    get() = when (this) {
        is ConversationState.ChildSpeaking -> partialText
        is ConversationState.WaitingForContinuation -> text
        is ConversationState.Thinking -> text
        is ConversationState.PreparingResponse -> text
        is ConversationState.Speaking -> text
        else -> null
    }

/** 是否处于「正在占用麦克风」的状态。 */
val ConversationState.isActive: Boolean
    get() = this !is ConversationState.Idle && this !is ConversationState.Error
