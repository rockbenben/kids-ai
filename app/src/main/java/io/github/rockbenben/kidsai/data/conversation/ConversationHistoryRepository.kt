package io.github.rockbenben.kidsai.data.conversation

import io.github.rockbenben.kidsai.ai.ChatMessage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 对话历史读写（方案 §32 / §55 / §75）。
 *
 * 红线：
 * - 默认只在**本地**保存聊天记录，不上传云端音频历史（方案 §3 / §55）；
 * - 必须提供「删除全部聊天记录」；
 * - 上下文只取最近 10~20 轮，超出部分走摘要（方案 §32）。
 */
interface ConversationHistoryRepository {

    suspend fun append(message: ChatMessage)

    /** 取最近 [limit] 条，按时间正序返回。 */
    suspend fun recent(limit: Int): List<ChatMessage>

    /** 家长「删除全部聊天记录」（方案 §55）。 */
    suspend fun clear()
}

/**
 * 内存实现。进程结束即消失——这是**故意的**，符合「默认不长期保存」的原则。
 * ⚠️ 这一行原来写着「Phase 5 接入 LLM 后再按 `AppSettings.saveHistory` 决定是否落盘」——
 * Phase 5 早做完了，而**落盘这件事没有发生**：第一版刻意只放内存。
 *
 * 现在两者的分工是：
 * ```text
 * saveHistory    决定「记不记」—— 关掉之后连内存都不写（ConversationMemory）
 * 本接口的实现    决定「放哪」—— 目前只有内存实现，进程结束即消失
 * ```
 * 所以「删除全部聊天记录」这个开关**不是**在删磁盘上的东西 ——
 * 它清的是会话内的历史。见 `ConversationMemory` 的类注释里 §32 那一段。
 */
class InMemoryConversationHistoryRepository(
    private val maxMessages: Int = 200,
) : ConversationHistoryRepository {

    private val mutex = Mutex()
    private val messages = ArrayDeque<ChatMessage>()

    override suspend fun append(message: ChatMessage) = mutex.withLock {
        messages.addLast(message)
        while (messages.size > maxMessages) {
            messages.removeFirst()
        }
    }

    override suspend fun recent(limit: Int): List<ChatMessage> = mutex.withLock {
        if (limit <= 0) return@withLock emptyList()
        val from = maxOf(0, messages.size - limit)
        messages.drop(from)
    }

    override suspend fun clear() = mutex.withLock {
        messages.clear()
    }
}
