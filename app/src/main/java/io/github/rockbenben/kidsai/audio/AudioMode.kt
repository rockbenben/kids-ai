package io.github.rockbenben.kidsai.audio

/**
 * 音频子系统当前的工作模式（方案 §37）。
 *
 * 这个枚举描述的是「麦克风与扬声器此刻在干什么」，属于底层事实；
 * 面向用户的 [io.github.rockbenben.kidsai.conversation.ConversationState] 是上层叙事。
 * 两者不要混用。
 */
enum class AudioMode {

    /** 只在听，没有检测到有效人声。 */
    LISTENING,

    /** 检测到孩子在说话。 */
    CHILD_SPEAKING,

    /** AI 正在播放 TTS。此时 VAD 灵敏度需要下调，避免自己的声音触发麦克风（方案 §36）。 */
    AI_SPEAKING,

    /** 孩子打断了 AI，正在执行「停 TTS + 清空播放缓冲」的过渡态（方案 §35）。 */
    INTERRUPTED,
}
