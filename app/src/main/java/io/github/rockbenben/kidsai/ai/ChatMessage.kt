package io.github.rockbenben.kidsai.ai

/**
 * 对话角色（方案 §31）。
 *
 * 刻意只有两个：这是儿童与 AI 的一对一聊天，不存在第三人。
 */
enum class Role {
    CHILD,
    AI,
}

/**
 * 一条对话消息（方案 §31）。
 */
data class ChatMessage(
    val role: Role,
    val text: String,
    val timestamp: Long,
)
