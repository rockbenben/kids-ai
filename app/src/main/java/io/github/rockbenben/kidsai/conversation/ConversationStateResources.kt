package io.github.rockbenben.kidsai.conversation

import androidx.annotation.StringRes
import io.github.rockbenben.kidsai.R

/**
 * 状态 → 文案映射（方案 §50）。
 *
 * 原则：给用户看的只有自然语言，**不要显示大量技术状态**。
 * `VAD / ASR / TURN / LLM / TTS / latency` 这些只在 Debug 面板里出现（方案 §86）。
 */
@StringRes
fun ConversationState.statusTextRes(): Int = when (this) {
    ConversationState.Idle -> R.string.state_idle
    ConversationState.Starting -> R.string.state_starting
    ConversationState.Listening -> R.string.state_listening
    is ConversationState.ChildSpeaking -> R.string.state_child_speaking
    is ConversationState.WaitingForContinuation -> R.string.state_waiting_continuation
    is ConversationState.Thinking -> R.string.state_thinking
    is ConversationState.PreparingResponse -> R.string.state_preparing_response
    is ConversationState.Speaking -> R.string.state_speaking
    is ConversationState.Error -> R.string.state_error
}
